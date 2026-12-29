package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompoundAssignmentTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ConditionalExpressionTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.LineMap;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import javax.lang.model.element.Modifier;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 机器检查 M8：审计日志的动作、对象类型都有中英对照（PR #18 产品审查 🔴1：英文界面照样显示"重置 2FA / 驳回 / 释放"，对象显示 staff · 12）。
 * 后台审计页按 {@code web/admin/src/config/auditLabels.json} 把库里的动作原文、对象类型翻成当前语言；新加一种动作忘了登记，页面就退回原文 + 灰字"原始值"。
 *
 * <p>用 JDK 自带的 Java 解析器（javac 的语法树，{@code JavacTask.parse}，不做编译）读 crm-app/src/main/java 每一个文件，找每一处审计的
 * {@code new Entry(…)}（文件 import 了 {@code app.crm.common.audit.Audit.Entry} 或 {@code Audit.*}、写成 {@code Audit.Entry} / 全限定名，
 * 或者文件就在 {@code app.crm.common.audit} 包里），取第 5 个参数（动作）和第 3 个参数（对象类型），静态算出所有可能的值，每个都要在对照表里有非空的 zh、en；
 * 第 2 个参数（类别）同样算出来，必须是 SJ-2 的十类之一（{@code AuditQuery.CATEGORIES}，B6-8 / AC-33-01 加）。
 * 不用正则读 Java（项目索引问题索引《机器检查自己能被绕过》第 6 次的做法：结构化输入用现成的解析器）。
 *
 * <p>算得出的写法：字符串字面量；{@code static final String} 常量——按 Java 的作用域找（从最里层的类往外、再静态 import；类名按外层类和嵌套类 →
 * 本文件 → import → 同一个包 → 通配 import 找，PR #18 测试审查 🟡6 改）；本方法里的局部变量，只要它每一处赋值都算得出、没有 {@code +=} 这类复合赋值；
 * 三目（两边都算）；对象类型可以是 null。算不出就报（宁可多报）：字符串拼接、复合赋值、调方法、方法参数、字段（非 static final）、找不到或不唯一的类、继承来的常量。
 * 另外核对对照表 sensitive 和 {@code Audit.SENSITIVE} 一致（页面按它把敏感字段的改前写"—"、改后写"已改"）。
 *
 * <p><b>看不到的</b>：crm-app 以外（mt-gateway 不写审计）；反射造 Entry；Audit.write 以外的方式往 audit_log 写（AuditAppendOnlyTest、AuditScopeTest 另管）；
 * 局部变量在 lambda 里被改（按方法整体找赋值，lambda 里的赋值也算进去，Java 本身不许改外层局部变量）；对照表里英文写得对不对。
 */
class AuditLabelsTest {
  static final Path MAIN = Path.of("src/main/java");
  static final Path LABELS = Path.of("../web/admin/src/config/auditLabels.json");

  record Result(List<String> problems, Set<String> actions, int calls, Set<String> pairs) {}

  /** 一个可能的值集合；error 不为空就是算不出 */
  record Vals(List<String> values, String error) {
    static Vals of(String v) {
      return new Vals(List.of(v), null);
    }

    static Vals err(String e) {
      return new Vals(List.of(), e);
    }
  }

  static Result check(Map<String, String> sources, JsonNode labels, String auditJava) throws IOException {
    return check(sources, labels, auditJava, app.crm.common.audit.AuditQuery.CATEGORIES);
  }

  /** categories：SJ-2 的十类（{@code AuditQuery.CATEGORIES}，审计页按它分类筛选；B6-8 审计类别记错：写成"客户""系统设置"的记录在页面上哪一类都筛不到） */
  static Result check(Map<String, String> sources, JsonNode labels, String auditJava, List<String> categories) throws IOException {
    JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
    List<JavaFileObject> files = new ArrayList<>();
    sources.forEach((name, src) -> files.add(new SimpleJavaFileObject(URI.create("string:///" + name.replace('\\', '/')), JavaFileObject.Kind.SOURCE) {
      @Override
      public CharSequence getCharContent(boolean ignore) {
        return src;
      }
    }));
    JavacTask task = (JavacTask) jc.getTask(null, null, d -> {}, List.of("-proc:none"), null, files);
    Map<String, CompilationUnitTree> units = new LinkedHashMap<>();
    for (CompilationUnitTree u : task.parse()) units.put(u.getSourceFile().toUri().getPath().substring(1), u);
    SourcePositions pos = Trees.instance(task).getSourcePositions();
    List<String> problems = new ArrayList<>();
    Set<String> actions = new TreeSet<>();
    Set<String> pairs = new TreeSet<>();
    int[] calls = {0};
    for (var e : units.entrySet()) {
      CompilationUnitTree unit = e.getValue();
      boolean imports = isAuditPackage(unit) || unit.getImports().stream().map(ImportTree::getQualifiedIdentifier).map(Object::toString)
          .anyMatch(s -> s.equals("app.crm.common.audit.Audit.Entry") || s.equals("app.crm.common.audit.Audit.*"));
      new TreePathScanner<Void, Void>() {
        @Override
        public Void visitNewClass(NewClassTree n, Void v) {
          String id = n.getIdentifier().toString().replaceAll("<.*>", "");
          boolean audit = id.equals("Audit.Entry") || id.equals("app.crm.common.audit.Audit.Entry") || (id.equals("Entry") && imports);
          if (audit) {
            calls[0]++;
            LineMap lm = unit.getLineMap();
            String where = e.getKey() + ":" + lm.getLineNumber(pos.getStartPosition(unit, n));
            List<? extends ExpressionTree> args = n.getArguments();
            if (args.size() != 11) {
              problems.add(where + "：new Entry( 不是 11 个参数（" + args.size() + "）");
            } else {
              Vals c = resolve(args.get(1), getCurrentPath(), unit, units, false, new java.util.HashSet<>());
              if (c.error() != null) problems.add(where + "：类别" + c.error());
              for (String x : c.values()) {
                if (!categories.contains(x)) problems.add(where + "：类别「" + x + "」不是 SJ-2 的十类之一 " + categories + "（审计页按类别筛不到它）");
              }
              Vals a = resolve(args.get(4), getCurrentPath(), unit, units, false, new java.util.HashSet<>());
              if (a.error() != null) problems.add(where + "：动作" + a.error() + "——动作要写成字符串字面量或常量，好让对照表核得上");
              for (String x : a.values()) {
                actions.add(x);
                for (String y : c.values()) pairs.add(y + "/" + x);
                if (!has(labels.get("actions"), x)) problems.add(where + "：动作「" + x + "」在 auditLabels.json 的 actions 里没有 zh、en");
              }
              Vals t = resolve(args.get(2), getCurrentPath(), unit, units, true, new java.util.HashSet<>());
              if (t.error() != null) problems.add(where + "：对象类型" + t.error());
              for (String x : t.values()) {
                if (!has(labels.get("objectTypes"), x)) problems.add(where + "：对象类型「" + x + "」在 auditLabels.json 的 objectTypes 里没有 zh、en");
              }
            }
          }
          return super.visitNewClass(n, v);
        }
      }.scan(unit, null);
    }
    if (calls[0] == 0) problems.add("一处审计的 new Entry( 都没找到（路径写错了？）");
    Set<String> java = sensitive(auditJava, jc);
    Set<String> json = new TreeSet<>();
    if (labels.get("sensitive") != null) for (JsonNode x : labels.get("sensitive")) json.add(x.asString());
    if (java == null) problems.add("Audit.java 里找不到 SENSITIVE = Set.of(\"…\", …)");
    else if (!java.equals(json)) problems.add("对照表 sensitive " + json + " 和 Audit.SENSITIVE " + java + " 不一致");
    return new Result(problems, actions, calls[0], pairs);
  }

  private static boolean isAuditPackage(CompilationUnitTree u) {
    return u.getPackageName() != null && u.getPackageName().toString().equals("app.crm.common.audit");
  }

  private static boolean has(JsonNode dict, String k) {
    JsonNode x = dict == null ? null : dict.get(k);
    return x != null && x.hasNonNull("zh") && !x.get("zh").asString().isBlank() && x.hasNonNull("en") && !x.get("en").asString().isBlank();
  }

  /** 算出表达式所有可能的字符串值 */
  static Vals resolve(ExpressionTree ex, TreePath at, CompilationUnitTree unit, Map<String, CompilationUnitTree> units, boolean allowNull, Set<String> seen) {
    if (ex instanceof ParenthesizedTree p) return resolve(p.getExpression(), at, unit, units, allowNull, seen);
    if (ex instanceof LiteralTree l) {
      if (l.getValue() instanceof String s) return Vals.of(s);
      if (l.getKind() == Tree.Kind.NULL_LITERAL) return allowNull ? new Vals(List.of(), null) : Vals.err("不能是 null");
      return Vals.err("不是字符串：" + l);
    }
    if (ex instanceof ConditionalExpressionTree c) {
      Vals a = resolve(c.getTrueExpression(), at, unit, units, allowNull, seen);
      Vals b = resolve(c.getFalseExpression(), at, unit, units, allowNull, seen);
      List<String> all = new ArrayList<>(a.values());
      all.addAll(b.values());
      return new Vals(all, a.error() != null ? a.error() : b.error());
    }
    if (ex instanceof BinaryTree b) return Vals.err("是拼接 / 运算出来的，算不出：" + b);
    if (ex instanceof MethodInvocationTree m) return Vals.err("是调方法得来的，算不出：" + m);
    if (ex instanceof MemberSelectTree ms) {
      Type t = typeOf(ms.getExpression(), at, unit, units);
      if (t.error() != null) return Vals.err(t.error() + "：" + ms);
      return field(t, ms.getIdentifier().toString(), units, allowNull, seen);
    }
    if (ex instanceof IdentifierTree id) {
      String name = id.getName().toString();
      MethodTree method = null;
      for (TreePath p = at; p != null; p = p.getParentPath()) {
        if (p.getLeaf() instanceof MethodTree m) {
          method = m;
          break;
        }
      }
      if (method != null) {
        for (VariableTree prm : method.getParameters()) {
          if (prm.getName().contentEquals(name)) return Vals.err("是方法参数 " + name + "，算不出");
        }
        List<ExpressionTree> assigns = new ArrayList<>();
        boolean[] declared = {false};
        boolean[] compound = {false};
        new TreeScanner<Void, Void>() {
          @Override
          public Void visitVariable(VariableTree vt, Void v) {
            if (vt.getName().contentEquals(name)) {
              declared[0] = true;
              if (vt.getInitializer() != null) assigns.add(vt.getInitializer());
            }
            return super.visitVariable(vt, v);
          }

          @Override
          public Void visitAssignment(AssignmentTree a, Void v) {
            if (a.getVariable() instanceof IdentifierTree t && t.getName().contentEquals(name)) assigns.add(a.getExpression());
            return super.visitAssignment(a, v);
          }

          @Override
          public Void visitCompoundAssignment(CompoundAssignmentTree a, Void v) {
            // action += why（PR #18 测试审查 🟡6 的绕过 ①）
            if (a.getVariable() instanceof IdentifierTree t && t.getName().contentEquals(name)) compound[0] = true;
            return super.visitCompoundAssignment(a, v);
          }
        }.scan(method.getBody(), null);
        if (declared[0]) {
          if (compound[0]) return Vals.err("局部变量 " + name + " 有 += 这类复合赋值，算不出");
          if (assigns.isEmpty()) return Vals.err("局部变量 " + name + " 没有赋值");
          List<String> all = new ArrayList<>();
          for (ExpressionTree a : assigns) {
            Vals r = resolve(a, at, unit, units, allowNull, seen);
            if (r.error() != null) return Vals.err("局部变量 " + name + " 有一处赋值" + r.error());
            all.addAll(r.values());
          }
          return new Vals(all, null);
        }
      }
      // 按作用域找字段（PR #18 测试审查 🟡6 的绕过 ②：原来取文件里最后扫到的同名常量）：从最里层的类往外，第一个有这个成员的类算数
      for (ClassTree c : enclosing(at, unit)) {
        if (member(c, name) != null) return field(new Type(unit, c, null), name, units, allowNull, seen);
      }
      // 静态 import 进来的常量
      List<Type> hits = new ArrayList<>();
      for (ImportTree im : unit.getImports()) {
        if (!im.isStatic() || !(im.getQualifiedIdentifier() instanceof MemberSelectTree q)) continue;
        String last = q.getIdentifier().toString();
        if (!last.equals(name) && !last.equals("*")) continue;
        Type t = byName(q.getExpression().toString(), units);
        if (t != null && member(t.cls(), name) != null) hits.add(t);
      }
      if (hits.size() == 1) return field(hits.get(0), name, units, allowNull, seen);
      if (hits.size() > 1) return Vals.err("静态 import 里有不止一个 " + name + "，不唯一");
      return Vals.err("是 " + name + "：不是本方法的局部变量、也不是能找到的 static final 常量，算不出");
    }
    return Vals.err("算不出：" + ex);
  }

  /** 一个类（在哪个文件里）；error 不为空是找不到 / 不唯一 */
  record Type(CompilationUnitTree unit, ClassTree cls, String error) {}

  /** 从里往外的类（at 为空时退回文件里的顶层类） */
  private static List<ClassTree> enclosing(TreePath at, CompilationUnitTree unit) {
    List<ClassTree> out = new ArrayList<>();
    for (TreePath p = at; p != null; p = p.getParentPath()) if (p.getLeaf() instanceof ClassTree c) out.add(c);
    return out;
  }

  private static VariableTree member(ClassTree c, String name) {
    for (Tree m : c.getMembers()) if (m instanceof VariableTree vt && vt.getName().contentEquals(name)) return vt;
    return null;
  }

  private static ClassTree memberClass(ClassTree c, String name) {
    for (Tree m : c.getMembers()) if (m instanceof ClassTree ct && ct.getSimpleName().contentEquals(name)) return ct;
    return null;
  }

  /** 类里名叫 name 的字段：要是 static final（接口里的字段天然是）、有初始值，再算它的初始值 */
  private static Vals field(Type t, String name, Map<String, CompilationUnitTree> units, boolean allowNull, Set<String> seen) {
    VariableTree vt = member(t.cls(), name);
    if (vt == null) return Vals.err(t.cls().getSimpleName() + " 里没有 static final 常量 " + name);
    boolean constant = vt.getInitializer() != null
        && (vt.getModifiers().getFlags().containsAll(Set.of(Modifier.STATIC, Modifier.FINAL)) || t.cls().getKind() == Tree.Kind.INTERFACE);
    if (!constant) return Vals.err("是字段 " + name + "，不是 static final 常量，算不出");
    String key = t.unit().getSourceFile().getName() + "#" + t.cls().getSimpleName() + "." + name;
    if (!seen.add(key)) return Vals.err("循环引用：" + name);
    return resolve(vt.getInitializer(), TreePath.getPath(t.unit(), vt), t.unit(), units, allowNull, seen);
  }

  /** 全限定名（包名.类名[.嵌套类]）找类 */
  private static Type byName(String fqn, Map<String, CompilationUnitTree> units) {
    for (CompilationUnitTree u : units.values()) {
      String pkg = u.getPackageName() == null ? "" : u.getPackageName().toString();
      for (Tree t : u.getTypeDecls()) {
        if (!(t instanceof ClassTree c)) continue;
        String top = (pkg.isEmpty() ? "" : pkg + ".") + c.getSimpleName();
        if (fqn.equals(top)) return new Type(u, c, null);
        if (fqn.startsWith(top + ".")) {
          ClassTree cur = c;
          for (String part : fqn.substring(top.length() + 1).split("\\.")) {
            cur = cur == null ? null : memberClass(cur, part);
          }
          if (cur != null) return new Type(u, cur, null);
        }
      }
    }
    return null;
  }

  /**
   * 类名表达式（X、Outer.Inner、包名.X）按 Java 的作用域找类（PR #18 测试审查 🟡6 的绕过 ③：原来按文件名找，本文件的嵌套类 A.B 被别处的顶层 B.java 冒充）：
   * 外层类自己和它们的嵌套类（从里往外）→ 本文件的顶层类 → 单个 import → 同一个包 → 通配 import（不止一个就报不唯一）。
   */
  private static Type typeOf(ExpressionTree e, TreePath at, CompilationUnitTree unit, Map<String, CompilationUnitTree> units) {
    if (e instanceof MemberSelectTree ms) {
      Type outer = typeOf(ms.getExpression(), at, unit, units);
      String n = ms.getIdentifier().toString();
      if (outer.error() == null) {
        ClassTree inner = memberClass(outer.cls(), n);
        return inner != null ? new Type(outer.unit(), inner, null) : new Type(null, null, outer.cls().getSimpleName() + " 里没有嵌套类 " + n);
      }
      Type fq = byName(e.toString(), units);
      return fq != null ? fq : new Type(null, null, "找不到类 " + e);
    }
    if (!(e instanceof IdentifierTree id)) return new Type(null, null, "算不出类名 " + e);
    String n = id.getName().toString();
    for (ClassTree c : enclosing(at, unit)) {
      if (c.getSimpleName().contentEquals(n)) return new Type(unit, c, null);
      ClassTree inner = memberClass(c, n);
      if (inner != null) return new Type(unit, inner, null);
    }
    for (Tree t : unit.getTypeDecls()) if (t instanceof ClassTree c && c.getSimpleName().contentEquals(n)) return new Type(unit, c, null);
    String pkg = unit.getPackageName() == null ? "" : unit.getPackageName().toString();
    List<String> wild = new ArrayList<>();
    for (ImportTree im : unit.getImports()) {
      if (im.isStatic()) continue;
      String q = im.getQualifiedIdentifier().toString();
      if (q.endsWith("." + n)) {
        Type t = byName(q, units);
        return t != null ? t : new Type(null, null, "import 的 " + q + " 不在 crm-app 里");
      }
      if (q.endsWith(".*")) wild.add(q.substring(0, q.length() - 2));
    }
    Type same = byName((pkg.isEmpty() ? "" : pkg + ".") + n, units);
    if (same != null) return same;
    List<Type> hits = new ArrayList<>();
    for (String w : wild) {
      Type t = byName(w + "." + n, units);
      if (t != null) hits.add(t);
    }
    if (hits.size() == 1) return hits.get(0);
    return new Type(null, null, hits.isEmpty() ? "找不到类 " + n : "类 " + n + " 在通配 import 里不唯一");
  }

  /** Audit.java 的 SENSITIVE = Set.of("…", …) 里的字面量 */
  private static Set<String> sensitive(String auditJava, JavaCompiler jc) throws IOException {
    if (auditJava == null) return null;
    JavaFileObject f = new SimpleJavaFileObject(URI.create("string:///Audit.java"), JavaFileObject.Kind.SOURCE) {
      @Override
      public CharSequence getCharContent(boolean ignore) {
        return auditJava;
      }
    };
    JavacTask task = (JavacTask) jc.getTask(null, null, d -> {}, List.of("-proc:none"), null, List.of(f));
    for (CompilationUnitTree u : task.parse()) {
      VariableTree v = null;
      for (Tree t : u.getTypeDecls()) if (t instanceof ClassTree c && member(c, "SENSITIVE") != null) v = member(c, "SENSITIVE");
      if (v == null || !(v.getInitializer() instanceof MethodInvocationTree m) || !m.getMethodSelect().toString().equals("Set.of")) return null;
      Set<String> out = new TreeSet<>();
      for (ExpressionTree a : m.getArguments()) {
        if (!(a instanceof LiteralTree l) || !(l.getValue() instanceof String s)) return null;
        out.add(s);
      }
      return out;
    }
    return null;
  }

  static JsonNode labels() throws IOException {
    return JsonMapper.builder().build().readTree(Files.readString(LABELS));
  }

  @Test
  @DisplayName("M8：crm-app 每一处 new Audit.Entry( 的类别是 SJ-2 十类之一（AC-33-01），动作、对象类型都在 auditLabels.json 里有 zh、en；对照表 sensitive 和 Audit.SENSITIVE 一致")
  void 审计动作都有中英对照() throws IOException {
    Map<String, String> src = new LinkedHashMap<>();
    try (Stream<Path> s = Files.walk(MAIN)) {
      for (Path p : s.filter(x -> x.toString().endsWith(".java")).toList()) src.put(MAIN.relativize(p).toString().replace('\\', '/'), Files.readString(p));
    }
    Result r = check(src, labels(), Files.readString(MAIN.resolve("app/crm/common/audit/Audit.java")));
    assertThat(r.problems()).isEmpty();
    assertThat(r.calls()).as("扫到了现有的审计写入（路径没写错）").isGreaterThanOrEqualTo(20);
    // AC-33-01 / B6-8 审计类别记错：这几类动作按 SJ-2 归类（只看"在十类里"挡不住归错类，逐条钉住）
    // 每处写入都要归对（同一动作有两处写入的，例如"查看证件"单张和整份，任一处归错都报）
    Map<String, String> want = Map.ofEntries(Map.entry("查看证件", "证件查看"), Map.entry("提交认证", "客户资料"), Map.entry("撤销认证", "客户资料"),
        Map.entry("重置 KYC 驳回次数", "客户资料"), Map.entry("清理证件资料", "客户资料"), Map.entry("改销售", "销售"), Map.entry("离职交接", "销售"),
        Map.entry("改出金设置", "系统"), Map.entry("开入金", "系统"), Map.entry("关入金", "系统"), Map.entry("新增账号类型", "系统"), Map.entry("改账号类型", "系统"));
    for (var w : want.entrySet()) {
      List<String> seen = r.pairs().stream().filter(x -> x.substring(x.indexOf('/') + 1).equals(w.getKey())).toList(); // 类别里没有"/"
      assertThat(seen).as("动作「%s」的每处写入都归到「%s」", w.getKey(), w.getValue()).isNotEmpty().allMatch(x -> x.equals(w.getValue() + "/" + w.getKey()));
    }
    assertThat(r.actions()).contains("释放", "重置 2FA", "首位超管·新建", "首位超管·重发邀请", "首位超管·作废其余邀请", "启用角色", "停用角色");
  }

  /** e2e 的审计日志排版用例拿这些键当"对照表里没有的字段"造数据（看原始值怎么显示）；对照表 fields 登记了它们，那几条 e2e 就不再测原始值 */
  static final List<String> E2E_UNKNOWN_FIELDS = List.of("note");
  static final List<Path> E2E_UNKNOWN_FIELD_USERS = List.of(Path.of("../e2e/tests/notices-layout.spec.ts"), Path.of("../e2e/tests/datalist-layout.spec.ts"));

  @Test
  @DisplayName("对照表 fields 不登记 e2e 当\"不认识的字段\"用的键（#187、#234 两次给 fields 加了 note → notices-layout 原始值 9 个只剩 4 个；第 2 次改成机器检查）；那两个 e2e 文件里还在用这些键（不用了就从这里删掉）")
  void 不登记e2e专用的不认识字段() throws IOException {
    JsonNode fields = labels().get("fields");
    for (String k : E2E_UNKNOWN_FIELDS) {
      assertThat(fields.get(k)).as("auditLabels.json 的 fields 里登记了 %s：e2e 拿它当不认识的字段，请给审计换个专用键名", k).isNull();
      for (Path f : E2E_UNKNOWN_FIELD_USERS) assertThat(Files.readString(f)).as("%s 还在用 %s", f, k).contains("\"" + k + "\":");
    }
  }

  // ---- 反例：用内存里的源码，对照表只登记 释放、通过、撤回 和 approval ----

  static final String AUDIT = "package app.crm.common.audit; public final class Audit { public static final java.util.Set<String> SENSITIVE = Set.of(\"password\", \"totp\"); }";
  static final String IMP = "package app.crm.x;\nimport app.crm.common.audit.Audit.Entry;\n";

  static JsonNode fake() {
    return JsonMapper.builder().build().readTree("""
        {"actions": {"释放": {"zh": "释放", "en": "Release"}, "通过": {"zh": "通过", "en": "Approve"}, "撤回": {"zh": "撤回", "en": "Withdraw"},
                     "半个": {"zh": "半个", "en": " "}},
         "objectTypes": {"approval": {"zh": "审批单", "en": "Approval"}},
         "sensitive": ["totp", "password"]}
        """);
  }

  static String entry(String action, String type) {
    return "audit.write(new Entry(actor, \"审批\", " + type + ", String.valueOf(id), " + action + ", null, Map.of(\"a\", \"(,)\"), null, ip, null, false));";
  }

  static String entry(String action) {
    return entry(action, "\"approval\"");
  }

  static List<String> run(Map<String, String> src) throws IOException {
    return check(src, fake(), AUDIT).problems();
  }

  @Test
  @DisplayName("M8 反例（AC-33-01）：审计类别不在 SJ-2 十类里（例如\"客户\"\"系统设置\"）、算不出，都报")
  void 类别不在十类里() throws IOException {
    String bad = "audit.write(new Entry(actor, \"客户\", \"approval\", String.valueOf(id), \"通过\", null, null, null, ip, null, false));";
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "class A { void x() { " + bad + " } }"))).singleElement().asString().contains("类别「客户」");
    String alias = "audit.write(new Entry(actor, CAT, \"approval\", String.valueOf(id), \"通过\", null, null, null, ip, null, false));";
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "class A { static final String CAT = \"系统设置\"; void x() { " + alias + " } }"))).singleElement().asString()
        .contains("类别「系统设置」");
    String param = "audit.write(new Entry(actor, cat, \"approval\", String.valueOf(id), \"通过\", null, null, null, ip, null, false));";
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "class A { void x(String cat) { " + param + " } }"))).singleElement().asString().contains("类别是方法参数");
  }

  @Test
  @DisplayName("M8 正例：字面量、本类常量、别的类的常量、每处赋值都算得出的局部变量、三目、对象类型 null；别的叫 Entry 的类、注释里的都不算")
  void 正例() throws IOException {
    Map<String, String> src = new LinkedHashMap<>();
    src.put("app/crm/x/A.java", IMP + "import app.crm.b.B;\nclass A { static final String REL = \"释放\";\n void x(boolean k) { " + entry("\"通过\"") + entry("REL") + entry("B.WD")
        + entry("k ? \"通过\" : \"撤回\"") + entry("\"通过\"", "null") + "\n String action; if (k) { action = \"释放\"; } else { action = \"通过\"; } " + entry("action")
        + "\n /* " + entry("\"注释里的\"") + " */ } }");
    src.put("app/crm/b/B.java", "package app.crm.b; public class B { public static final String WD = \"撤回\"; }");
    src.put("app/crm/x/M.java", "package app.crm.x; class M { Object e = new Entry(\"k\", \"v\"); record Entry(String k, String v) {} }");
    Result r = check(src, fake(), AUDIT);
    assertThat(r.problems()).isEmpty();
    assertThat(r.actions()).containsExactlyInAnyOrder("释放", "通过", "撤回");
    assertThat(r.calls()).isEqualTo(6);
  }

  @Test
  @DisplayName("M8 反例：拼接、调方法、方法参数、局部变量有一处赋值算不出、三目有一边没登记、普通字段，都报")
  void 算不出的写法() throws IOException {
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "class A { void x(String why) { " + entry("\"释放\" + why") + " } }"))).singleElement().asString().contains("拼接");
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "class A { void x() { " + entry("name(1)") + " } }"))).singleElement().asString().contains("调方法");
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "class A { void x(String action) { " + entry("action") + " } }"))).singleElement().asString().contains("方法参数");
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "class A { void x(boolean k) { String action = \"通过\"; if (k) action = pick(); " + entry("action") + " } }")))
        .singleElement().asString().contains("有一处赋值");
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "class A { void x(boolean k) { " + entry("k ? \"通过\" : \"作废\"") + " } }"))).singleElement().asString()
        .contains("「作废」");
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "class A { String act = \"通过\"; void x() { " + entry("act") + " } }"))).singleElement().asString()
        .contains("不是 static final 常量");
    // PR #18 测试审查 🟡6 的绕过 ①：复合赋值 action += why
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "class A { void x(String why) { String action = \"通过\"; action += why; " + entry("action") + " } }")))
        .singleElement().asString().contains("复合赋值");
  }

  @Test
  @DisplayName("M8 反例（PR #18 测试审查 🟡6 的绕过 ②③）：同名常量按作用域取最里层的；本文件嵌套类 A.B 不会被别处顶层 B.java 冒充；通配 import 里不唯一、找不到的类都报")
  void 按作用域找常量() throws IOException {
    // ② 外层类 ACT 没登记、嵌套类里另有 ACT = 通过：Entry 写在外层类里，用的是外层的
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "class A { static final String ACT = \"没登记\"; void x() { " + entry("ACT")
        + " } static class In { static final String ACT = \"通过\"; } }"))).singleElement().asString().contains("「没登记」");
    // 对照：Entry 写在嵌套类里，用嵌套类自己的 ACT
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "class A { static final String ACT = \"没登记\"; static class In { static final String ACT = \"通过\"; void x() { "
        + entry("ACT") + " } } }"))).isEmpty();
    // ③ B.WD 指本文件的嵌套类 A.B（没登记），仓库别处有顶层 B.java（登记了）
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "class A { static class B { static final String WD = \"没登记\"; } void x() { " + entry("B.WD") + " } }",
        "app/crm/b/B.java", "package app.crm.b; public class B { public static final String WD = \"撤回\"; }"))).singleElement().asString().contains("「没登记」");
    // 没 import 的别的包的类：找不到
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "class A { void x() { " + entry("B.WD") + " } }", "app/crm/b/B.java",
        "package app.crm.b; public class B { public static final String WD = \"撤回\"; }"))).singleElement().asString().contains("找不到类 B");
    // 同一个包的不用 import
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "class A { void x() { " + entry("B.WD") + " } }", "app/crm/x/B.java",
        "package app.crm.x; class B { static final String WD = \"撤回\"; }"))).isEmpty();
    // 两个通配 import 里都有 B：不唯一
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "import app.crm.b.*; import app.crm.c.*; class A { void x() { " + entry("B.WD") + " } }", "app/crm/b/B.java",
        "package app.crm.b; public class B { public static final String WD = \"撤回\"; }", "app/crm/c/B.java",
        "package app.crm.c; public class B { public static final String WD = \"撤回\"; }"))).singleElement().asString().contains("不唯一");
    // 静态 import 的常量照样算
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "import static app.crm.b.B.WD; class A { void x() { " + entry("WD") + " } }", "app/crm/b/B.java",
        "package app.crm.b; public class B { public static final String WD = \"没登记的静态\"; }"))).singleElement().asString().contains("「没登记的静态」");
    // 两个静态通配 import 里都有 WD（一个登记了、一个没登记）：不唯一，不挑一个
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "import static app.crm.b.B.*; import static app.crm.c.C.*; class A { void x() { " + entry("WD") + " } }",
        "app/crm/b/B.java", "package app.crm.b; public class B { public static final String WD = \"撤回\"; }",
        "app/crm/c/C.java", "package app.crm.c; public class C { public static final String WD = \"没登记\"; }"))).singleElement().asString().contains("不唯一");
  }

  @Test
  @DisplayName("M8 反例：别的类的常量没登记、新动作没登记、只登记了 zh、对象类型没登记、引用的类没有这个常量，都报")
  void 没登记() throws IOException {
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "import app.crm.b.B;\nclass A { void x() { " + entry("B.NEW") + " } }", "app/crm/b/B.java",
        "package app.crm.b; class B { static final String NEW = \"调账\"; }"))).singleElement().asString().contains("「调账」");
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "class A { void x() { " + entry("\"新动作\"") + " } }"))).singleElement().asString().contains("「新动作」");
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "class A { void x() { " + entry("\"半个\"") + " } }"))).singleElement().asString().contains("「半个」");
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "class A { void x() { " + entry("\"释放\"", "\"withdrawal\"") + " } }"))).singleElement().asString()
        .contains("对象类型「withdrawal」");
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "import app.crm.b.B;\nclass A { void x() { " + entry("B.NEW") + " } }", "app/crm/b/B.java", "package app.crm.b; class B { }")))
        .singleElement().asString().contains("没有 static final 常量 NEW");
  }

  @Test
  @DisplayName("M8 反例：全限定名、Audit.Entry、通配 import 也算审计的 Entry；sensitive 不一致、一处都找不到，都报")
  void 换个写法() throws IOException {
    String body = "(a, \"审批\", null, null, \"没登记\", null, null, null, null, null, false)";
    assertThat(run(Map.of("app/crm/x/A.java", "package app.crm.x; class A { void x() { audit.write(new app.crm.common.audit.Audit.Entry" + body + "); } }")))
        .singleElement().asString().contains("「没登记」");
    assertThat(run(Map.of("app/crm/x/A.java", "package app.crm.x; import app.crm.common.audit.Audit; class A { void x() { audit.write(new Audit.Entry" + body
        + "); } }"))).singleElement().asString().contains("「没登记」");
    assertThat(run(Map.of("app/crm/x/A.java", "package app.crm.x; import app.crm.common.audit.Audit.*; class A { void x() { " + entry("\"没登记\"") + " } }")))
        .singleElement().asString().contains("「没登记」");
    Map<String, String> ok = Map.of("app/crm/x/A.java", IMP + "class A { void x() { " + entry("\"通过\"") + " } }");
    assertThat(check(ok, fake(), AUDIT.replace("\"password\", ", "")).problems()).singleElement().asString().contains("sensitive");
    assertThat(run(Map.of("app/crm/x/A.java", "package app.crm.x; class A { }"))).singleElement().asString().contains("都没找到");
  }

  @Test
  @DisplayName("对照表本身：读得到，每个动作、对象类型、类别、字段、值、附带结果都有非空的 zh、en")
  void 对照表完整() throws IOException {
    JsonNode l = labels();
    for (String sec : List.of("actions", "objectTypes", "categories", "fields", "effects")) {
      for (var e : l.get(sec).properties()) assertThat(has(l.get(sec), e.getKey())).as(sec + "." + e.getKey()).isTrue();
    }
    for (var d : l.get("values").properties()) {
      for (var e : d.getValue().properties()) assertThat(has(d.getValue(), e.getKey())).as("values." + d.getKey() + "." + e.getKey()).isTrue();
    }
  }
}
