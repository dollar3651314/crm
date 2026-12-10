package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.ClassTree;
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
 * 或者文件就在 {@code app.crm.common.audit} 包里），取第 5 个参数（动作）和第 3 个参数（对象类型），静态算出所有可能的值，每个都要在对照表里有非空的 zh、en。
 * 不用正则读 Java（项目索引问题索引《机器检查自己能被绕过》第 6 次的做法：结构化输入用现成的解析器）。
 *
 * <p>算得出的写法：字符串字面量；本类或别的类（按类名找文件）的 {@code static final String} 常量；本方法里的局部变量，只要它每一处赋值都算得出；
 * 三目（两边都算）；对象类型可以是 null。算不出就报（宁可多报）：字符串拼接、调方法、方法参数、字段（非 static final）、找不到或不唯一的类。
 * 另外核对对照表 sensitive 和 {@code Audit.SENSITIVE} 一致（页面按它把敏感字段的改前写"—"、改后写"已改"）。
 *
 * <p><b>看不到的</b>：crm-app 以外（mt-gateway 不写审计）；反射造 Entry；Audit.write 以外的方式往 audit_log 写（AuditAppendOnlyTest、AuditScopeTest 另管）；
 * 局部变量在 lambda 里被改（按方法整体找赋值，lambda 里的赋值也算进去，Java 本身不许改外层局部变量）；对照表里英文写得对不对。
 */
class AuditLabelsTest {
  static final Path MAIN = Path.of("src/main/java");
  static final Path LABELS = Path.of("../web/admin/src/config/auditLabels.json");

  record Result(List<String> problems, Set<String> actions, int calls) {}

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
              Vals a = resolve(args.get(4), getCurrentPath(), unit, units, false, new java.util.HashSet<>());
              if (a.error() != null) problems.add(where + "：动作" + a.error() + "——动作要写成字符串字面量或常量，好让对照表核得上");
              for (String x : a.values()) {
                actions.add(x);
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
    return new Result(problems, actions, calls[0]);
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
    if (ex instanceof MemberSelectTree ms && ms.getExpression() instanceof IdentifierTree cls) {
      String key = cls.getName() + "." + ms.getIdentifier();
      if (!seen.add(key)) return Vals.err("循环引用：" + key);
      List<CompilationUnitTree> hits = units.entrySet().stream().filter(e -> e.getKey().endsWith("/" + cls.getName() + ".java") || e.getKey().equals(cls.getName() + ".java"))
          .map(Map.Entry::getValue).toList();
      if (hits.size() != 1) return Vals.err("找不到唯一的 " + cls.getName() + ".java（" + hits.size() + " 个）：" + key);
      VariableTree f = constant(hits.get(0), ms.getIdentifier().toString());
      if (f == null) return Vals.err(cls.getName() + " 里没有 static final 常量 " + ms.getIdentifier());
      return resolve(f.getInitializer(), null, hits.get(0), units, allowNull, seen);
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
        }.scan(method.getBody(), null);
        if (declared[0]) {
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
      String key = unit.getSourceFile().getName() + "#" + name;
      if (!seen.add(key)) return Vals.err("循环引用：" + name);
      VariableTree f = constant(unit, name);
      if (f == null) return Vals.err("是 " + name + "：不是本方法的局部变量、也不是本类的 static final 常量，算不出");
      return resolve(f.getInitializer(), null, unit, units, allowNull, seen);
    }
    return Vals.err("算不出：" + ex);
  }

  /** 文件里（任何一层类）名叫 name 的 static final 字段，有初始值 */
  private static VariableTree constant(CompilationUnitTree unit, String name) {
    VariableTree[] out = {null};
    new TreeScanner<Void, Void>() {
      @Override
      public Void visitClass(ClassTree c, Void v) {
        for (Tree m : c.getMembers()) {
          if (m instanceof VariableTree vt && vt.getName().contentEquals(name) && vt.getInitializer() != null
              && (vt.getModifiers().getFlags().containsAll(Set.of(Modifier.STATIC, Modifier.FINAL)) || c.getKind() == Tree.Kind.INTERFACE)) {
            out[0] = vt;
          }
        }
        return super.visitClass(c, v);
      }
    }.scan(unit, null);
    return out[0];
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
      VariableTree v = constant(u, "SENSITIVE");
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
  @DisplayName("M8：crm-app 每一处 new Audit.Entry( 的动作、对象类型都在 auditLabels.json 里有 zh、en；对照表 sensitive 和 Audit.SENSITIVE 一致")
  void 审计动作都有中英对照() throws IOException {
    Map<String, String> src = new LinkedHashMap<>();
    try (Stream<Path> s = Files.walk(MAIN)) {
      for (Path p : s.filter(x -> x.toString().endsWith(".java")).toList()) src.put(MAIN.relativize(p).toString().replace('\\', '/'), Files.readString(p));
    }
    Result r = check(src, labels(), Files.readString(MAIN.resolve("app/crm/common/audit/Audit.java")));
    assertThat(r.problems()).isEmpty();
    assertThat(r.calls()).as("扫到了现有的审计写入（路径没写错）").isGreaterThanOrEqualTo(20);
    assertThat(r.actions()).contains("释放", "重置 2FA", "首位超管·新建", "首位超管·重发邀请", "首位超管·作废其余邀请", "启用角色", "停用角色");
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
  @DisplayName("M8 正例：字面量、本类常量、别的类的常量、每处赋值都算得出的局部变量、三目、对象类型 null；别的叫 Entry 的类、注释里的都不算")
  void 正例() throws IOException {
    Map<String, String> src = new LinkedHashMap<>();
    src.put("app/crm/x/A.java", IMP + "class A { static final String REL = \"释放\";\n void x(boolean k) { " + entry("\"通过\"") + entry("REL") + entry("B.WD")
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
        .contains("不是本方法的局部变量");
  }

  @Test
  @DisplayName("M8 反例：别的类的常量没登记、新动作没登记、只登记了 zh、对象类型没登记、引用的类没有这个常量，都报")
  void 没登记() throws IOException {
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "class A { void x() { " + entry("B.NEW") + " } }", "app/crm/b/B.java",
        "package app.crm.b; class B { static final String NEW = \"调账\"; }"))).singleElement().asString().contains("「调账」");
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "class A { void x() { " + entry("\"新动作\"") + " } }"))).singleElement().asString().contains("「新动作」");
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "class A { void x() { " + entry("\"半个\"") + " } }"))).singleElement().asString().contains("「半个」");
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "class A { void x() { " + entry("\"释放\"", "\"withdrawal\"") + " } }"))).singleElement().asString()
        .contains("对象类型「withdrawal」");
    assertThat(run(Map.of("app/crm/x/A.java", IMP + "class A { void x() { " + entry("B.NEW") + " } }", "app/crm/b/B.java", "package app.crm.b; class B { }")))
        .singleElement().asString().contains("没有 static final 常量 NEW");
  }

  @Test
  @DisplayName("M8 反例：全限定名、Audit.Entry、通配 import 也算审计的 Entry；sensitive 不一致、一处都找不到，都报")
  void 换个写法() throws IOException {
    String body = "(a, \"c\", null, null, \"没登记\", null, null, null, null, null, false)";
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
