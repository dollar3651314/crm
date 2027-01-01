package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.funds.withdraw.WithdrawalPayoutService;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePathScanner;
import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import javax.lang.model.element.Modifier;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * 机器检查（crm-batch-b#1，#327 审查 crm-review#57 🟡3；"英文键漏了"第 3 次，C165 ③）：出金"不能退回"的原因码
 * （{@code WithdrawalPayoutService.RefundBlockCode} 枚举，409 {@code WITHDRAW_REFUND_BLOCKED} 的 {@code extra.reason}）
 * 和后台 {@code err.WITHDRAW_REFUND_BLOCKED_<码>}（退回被拒的报错）、{@code funds.refundBlocked.<码>}（详情页置灰原因）的中英文键一一对应：后端加了码前端没键，英文界面就退回通用句子、中文界面显示后端原话；
 * 前端多出来的键说明码改名或删了没同步。
 */
class RefundBlockedKeysTest {
  static final String PREFIX = "WITHDRAW_REFUND_BLOCKED_";

  /** 后端的原因码 + 某个语言 err 下的键 → 对不上的地方（空 = 一一对应） */
  static List<String> problems(Set<String> codes, Set<String> errKeys, String lang) {
    Set<String> keys = new TreeSet<>();
    for (String k : errKeys) if (k.startsWith(PREFIX)) keys.add(k.substring(PREFIX.length()));
    List<String> out = new ArrayList<>();
    for (String c : new TreeSet<>(codes)) if (!keys.contains(c)) out.add(lang + " 缺 err." + PREFIX + c);
    for (String k : keys) if (!codes.contains(k)) out.add(lang + " 多了 err." + PREFIX + k + "（后端没有这个原因码）");
    return out;
  }

  static Set<String> backendCodes() {
    Set<String> codes = new TreeSet<>();
    for (WithdrawalPayoutService.RefundBlockCode c : WithdrawalPayoutService.RefundBlockCode.values()) codes.add(c.name());
    return codes;
  }

  /**
   * #340 审查 crm-review#65 🟡1：原因码只能是枚举，不能是字符串（拼个字符串传进去，上面按枚举收码的检查就看不见）。
   * 核 owner 和它的内部类：叫 code 的记录字段、叫 refundBlocked / no 的方法的第一个参数，类型都得是 {@code RefundBlockCode}；返回违规的地方
   */
  static List<String> stringCodeProblems(Class<?> owner, Class<?> codeType) {
    List<String> out = new ArrayList<>();
    List<Class<?>> all = new ArrayList<>(List.of(owner));
    all.addAll(List.of(owner.getDeclaredClasses()));
    int seen = 0;
    for (Class<?> c : all) {
      if (c.isRecord()) {
        for (var rc : c.getRecordComponents()) {
          if (!rc.getName().equals("code")) continue;
          seen++;
          if (rc.getType() != codeType) out.add(c.getSimpleName() + ".code 是 " + rc.getType().getSimpleName());
        }
      }
      for (Method m : c.getDeclaredMethods()) {
        if (!m.getName().equals("refundBlocked") && !(c.isRecord() && m.getName().equals("no"))) continue;
        seen++;
        Class<?>[] ps = m.getParameterTypes();
        if (ps.length == 0 || ps[0] != codeType) out.add(c.getSimpleName() + "." + m.getName() + " 第一个参数是 " + (ps.length == 0 ? "（没有）" : ps[0].getSimpleName()));
      }
    }
    if (seen == 0) out.add(owner.getSimpleName() + " 里一处原因码都没认出来（检查失效）");
    return out;
  }

  static Set<String> errKeys(String file) throws java.io.IOException {
    return keysUnder(file, "err", "");
  }

  /** 详情页置灰原因用的 funds.refundBlocked.<码>（{@code FundsPage.refundBlockedText}），前面补上 PREFIX 好和 err 用同一个比法 */
  static Set<String> detailKeys(String file) throws java.io.IOException {
    return keysUnder(file, "funds.refundBlocked", PREFIX);
  }

  private static Set<String> keysUnder(String file, String path, String prefix) throws java.io.IOException {
    JsonNode n = tools.jackson.databind.json.JsonMapper.builder().build().readTree(Files.readString(Path.of("../web/admin/src/i18n/" + file)));
    for (String p : path.split("\\.")) n = n.get(p);
    Set<String> keys = new TreeSet<>();
    n.propertyNames().forEach(k -> keys.add(prefix + k));
    return keys;
  }

  @Test
  @DisplayName("出金不能退回的原因码和后台中英文 err.WITHDRAW_REFUND_BLOCKED_<码> 一一对应")
  void codesMatchKeys() throws Exception {
    Set<String> codes = backendCodes();
    assertThat(codes).as("认出来的原因码（认不出就是这个检查失效了）").hasSizeGreaterThanOrEqualTo(9).contains("PAID_DIFF", "UNDER_24H");
    List<String> out = new ArrayList<>(problems(codes, errKeys("zh-CN.json"), "zh-CN"));
    out.addAll(problems(codes, errKeys("en.json"), "en"));
    out.addAll(problems(codes, detailKeys("zh-CN.json"), "zh-CN funds.refundBlocked"));
    out.addAll(problems(codes, detailKeys("en.json"), "en funds.refundBlocked"));
    assertThat(out).isEmpty();
  }

  @Test
  @DisplayName("#340 审查 crm-review#65 🟡1：refundBlocked、RefundInfo、RefundBlock 的原因码只收枚举 RefundBlockCode，不收字符串")
  void codesAreEnumOnly() {
    assertThat(stringCodeProblems(WithdrawalPayoutService.class, WithdrawalPayoutService.RefundBlockCode.class)).isEmpty();
  }

  enum FakeCode { A }

  /** 必拦自测用：回到字符串原因码的样子 */
  static final class StringCodes {
    record Info(boolean ok, String code) {
      static Info no(String code, String reason) { return new Info(false, code); }
    }
    static RuntimeException refundBlocked(String code, String reason, Long diff) { return new RuntimeException(code); }
  }

  /** 必拦自测用：都是枚举 */
  static final class EnumCodes {
    record Info(boolean ok, FakeCode code) {
      static Info no(FakeCode code, String reason) { return new Info(false, code); }
    }
    static RuntimeException refundBlocked(FakeCode code, String reason, Long diff) { return new RuntimeException(code.name()); }
  }

  @Test
  @DisplayName("必拦自测：原因码字段、refundBlocked、no 的第一个参数是字符串 → 报；都是枚举 → 不报；一处都认不出 → 报检查失效")
  void stringCodeSelfTest() {
    assertThat(stringCodeProblems(StringCodes.class, FakeCode.class))
        .containsExactlyInAnyOrder("Info.code 是 String", "Info.no 第一个参数是 String", "StringCodes.refundBlocked 第一个参数是 String");
    assertThat(stringCodeProblems(EnumCodes.class, FakeCode.class)).isEmpty();
    assertThat(stringCodeProblems(FakeCode.class, FakeCode.class)).containsExactly("FakeCode 里一处原因码都没认出来（检查失效）");
  }

  // ------------------------------------------------------------------ crm-batch-b#6（#344 审查 crm-review#71 🟡1，《机器检查自己能被绕过》第 34 次）

  /** 错误码本身（不看方法名）：只许出现在 {@code WithdrawalPayoutService.refundBlocked} 里 */
  static final String CODE = "WITHDRAW_REFUND_BLOCKED";
  /** 拼接时的半截：字面量里含它就算（"WITHDRAW_" + "REFUND_BLOCKED"、x + "REFUND_BLOCKED" 这类） */
  static final String PIECE = "REFUND_BLOCKED";
  static final Path MAIN = Path.of("src/main/java");

  /**
   * 用 JDK 自带的 Java 解析器（只解析，不编译）读源码，找出"错误码 WITHDRAW_REFUND_BLOCKED"出现的每一处：
   * <ul>
   *   <li>字符串字面量含 {@code REFUND_BLOCKED}（大小写不分，包括拆开拼接的后半截）；</li>
   *   <li>能在编译期算出来的字符串表达式（字面量、{@code +} 拼接、{@code static final} 字符串常量——同文件的直接名字、别的文件的 {@code 类名.常量}）算出来含 {@code WITHDRAW_REFUND_BLOCKED}
   *       （"WITHDRAW_" + "REFUND_" + "BLOCKED"、常量拆成几段再拼）。</li>
   * </ul>
   * 只许出现在 {@code WithdrawalPayoutService.java} 顶层类的 {@code refundBlocked} 方法里，而且正好一处；别处出现、或者那里出现不止一处都报。
   * 注释、Javadoc 解析器不看，不算。
   * <p>拦不了（靠审查）：运行时才拼出来的（{@code "WITHDRAW_" + x}、{@code toUpperCase()}、从配置 / 数据库读、char 数组拼），
   * 反射、别的模块的同名常量经通配 import 引进来直接用名字（这时只能靠"别的文件的常量要写类名"认）。
   */
  static List<String> codeSiteProblems(Map<String, String> sources, String ownerFile) {
    JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
    List<JavaFileObject> files = new ArrayList<>();
    sources.forEach((name, src) -> files.add(new SimpleJavaFileObject(URI.create("string:///" + name.replace('\\', '/')), JavaFileObject.Kind.SOURCE) {
      @Override
      public CharSequence getCharContent(boolean ignore) {
        return src;
      }
    }));
    JavacTask task = (JavacTask) jc.getTask(null, null, d -> {}, List.of("-proc:none"), null, files);
    List<CompilationUnitTree> units = new ArrayList<>();
    try {
      if (!files.isEmpty()) task.parse().forEach(units::add);
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
    // 第一遍：所有 static final 字符串常量的初始化表达式（类简单名.常量名、文件内直接名字）
    Map<String, ExpressionTree> global = new HashMap<>();
    Map<CompilationUnitTree, Map<String, ExpressionTree>> local = new HashMap<>();
    for (CompilationUnitTree u : units) {
      Map<String, ExpressionTree> mine = new HashMap<>();
      new TreePathScanner<Void, Void>() {
        @Override
        public Void visitVariable(VariableTree v, Void p) {
          var mods = v.getModifiers().getFlags();
          boolean field = getCurrentPath().getParentPath().getLeaf() instanceof ClassTree;
          boolean iface = field && ((ClassTree) getCurrentPath().getParentPath().getLeaf()).getKind() == Tree.Kind.INTERFACE;
          if (field && v.getInitializer() != null && (iface || (mods.contains(Modifier.STATIC) && mods.contains(Modifier.FINAL)))) {
            String cls = ((ClassTree) getCurrentPath().getParentPath().getLeaf()).getSimpleName().toString();
            mine.put(v.getName().toString(), v.getInitializer());
            global.put(cls + "." + v.getName(), v.getInitializer());
          }
          return super.visitVariable(v, p);
        }
      }.scan(u, null);
      local.put(u, mine);
    }
    List<String> out = new ArrayList<>();
    int allowed = 0;
    for (CompilationUnitTree u : units) {
      String path = u.getSourceFile().toUri().getPath();
      String file = path.substring(1); // string:///<相对路径>
      Map<String, ExpressionTree> mine = local.get(u);
      var lines = u.getLineMap();
      var positions = com.sun.source.util.Trees.instance(task).getSourcePositions();
      int[] allowedHere = {0};
      new TreePathScanner<Void, Void>() {
        /** 只看最外层的字符串表达式（拼接的里层不重复报） */
        @Override
        public Void scan(Tree t, Void p) {
          if (t instanceof ExpressionTree e && (t instanceof LiteralTree || t instanceof BinaryTree || t instanceof IdentifierTree || t instanceof MemberSelectTree)) {
            String v = fold(e, mine, global, 0);
            boolean literalHit = false;
            for (LiteralTree l : literals(e)) if (l.getValue() instanceof String str && str.toUpperCase(java.util.Locale.ROOT).contains(PIECE)) literalHit = true;
            boolean foldHit = v != null && v.toUpperCase(java.util.Locale.ROOT).contains(CODE);
            if (literalHit || foldHit) {
              if (file.equals(ownerFile) && inRefundBlocked()) {
                allowedHere[0]++;
              } else {
                long line = lines.getLineNumber(positions.getStartPosition(u, t));
                out.add(file + ":" + line + " 出现错误码 " + CODE + "（只许在 " + ownerFile + " 的 refundBlocked 里建这个错误）");
              }
              return null;
            }
            if (t instanceof BinaryTree) return null;
          }
          return super.scan(t, p);
        }

        boolean inRefundBlocked() {
          var path = getCurrentPath();
          for (var x = path; x != null; x = x.getParentPath()) {
            if (x.getLeaf() instanceof MethodTree m && m.getName().contentEquals("refundBlocked")) {
              // 方法所在的类要是文件的顶层类
              var cls = x.getParentPath().getLeaf();
              return cls instanceof ClassTree && x.getParentPath().getParentPath().getLeaf() instanceof CompilationUnitTree;
            }
          }
          return false;
        }
      }.scan(u, null);
      allowed += allowedHere[0];
      if (file.equals(ownerFile) && allowedHere[0] > 1) out.add(file + " 的 refundBlocked 里出现 " + allowedHere[0] + " 处 " + CODE + "（只许一处）");
    }
    if (sources.containsKey(ownerFile) && allowed == 0) out.add(ownerFile + " 的 refundBlocked 里一处 " + CODE + " 都没认出来（检查失效）");
    return out;
  }

  /** 编译期能算出来的字符串值；算不出（方法调用、局部变量、参数）返回 null */
  static String fold(ExpressionTree e, Map<String, ExpressionTree> mine, Map<String, ExpressionTree> global, int depth) {
    if (depth > 20) return null;
    if (e instanceof ParenthesizedTree p) return fold(p.getExpression(), mine, global, depth + 1);
    if (e instanceof LiteralTree l) return l.getValue() == null ? null : String.valueOf(l.getValue());
    if (e instanceof BinaryTree b && b.getKind() == Tree.Kind.PLUS) {
      String l = fold(b.getLeftOperand(), mine, global, depth + 1);
      String r = fold(b.getRightOperand(), mine, global, depth + 1);
      return l == null || r == null ? null : l + r;
    }
    if (e instanceof IdentifierTree id) {
      ExpressionTree init = mine.get(id.getName().toString());
      return init == null ? null : fold(init, mine, global, depth + 1);
    }
    if (e instanceof MemberSelectTree ms) {
      String owner = ms.getExpression() instanceof IdentifierTree oi ? oi.getName().toString()
          : ms.getExpression() instanceof MemberSelectTree om ? om.getIdentifier().toString() : null;
      ExpressionTree init = owner == null ? null : global.get(owner + "." + ms.getIdentifier());
      return init == null ? null : fold(init, mine, global, depth + 1);
    }
    return null;
  }

  /** 表达式里（含拼接各段、括号里）的字符串字面量 */
  static List<LiteralTree> literals(ExpressionTree e) {
    List<LiteralTree> out = new ArrayList<>();
    new com.sun.source.util.TreeScanner<Void, Void>() {
      @Override
      public Void visitLiteral(LiteralTree l, Void p) {
        out.add(l);
        return null;
      }
    }.scan(e, null);
    return out;
  }

  static Map<String, String> mainSources() throws java.io.IOException {
    Map<String, String> out = new java.util.TreeMap<>();
    try (var walk = Files.walk(MAIN)) {
      for (Path f : walk.filter(x -> x.toString().endsWith(".java")).toList()) out.put(MAIN.relativize(f).toString(), Files.readString(f));
    }
    return out;
  }

  @Test
  @DisplayName("crm-review#71 🟡1：错误码 WITHDRAW_REFUND_BLOCKED 只在 WithdrawalPayoutService.refundBlocked 里建（不看方法名：别的方法直接 new BizException、拼接、常量拆开都拦）")
  void codeOnlyInRefundBlocked() throws Exception {
    Map<String, String> src = mainSources();
    assertThat(src).as("读到了生产代码").hasSizeGreaterThan(300);
    String owner = "app/crm/funds/withdraw/WithdrawalPayoutService.java";
    assertThat(src).containsKey(owner);
    assertThat(codeSiteProblems(src, owner)).isEmpty();
  }

  @Test
  @DisplayName("必拦自测：换方法名直接 new BizException、两段字面量拼接、常量拆开再拼、别的文件 类名.常量、refundBlocked 里多一处 → 都报；只在 refundBlocked 里一处 → 不报；一处都没有 → 报检查失效")
  void codeSiteSelfTest() {
    String ok = """
        package x;
        class WithdrawalPayoutService {
          static RuntimeException refundBlocked(Object code, String reason, Long diff) {
            return new BizException(409, "WITHDRAW_REFUND_BLOCKED", reason, null);
          }
        }
        """;
    assertThat(codeSiteProblems(Map.of("WithdrawalPayoutService.java", ok), "WithdrawalPayoutService.java")).isEmpty();
    // 评审原样：别的名字的方法直接建
    String renamed = ok.replace("}\n}", "}\n  static RuntimeException other() { return new BizException(409, \"WITHDRAW_REFUND_BLOCKED\", \"x\", Map.of(\"reason\", \"NEW_\" + \"X\")); }\n}");
    assertThat(codeSiteProblems(Map.of("WithdrawalPayoutService.java", renamed), "WithdrawalPayoutService.java")).singleElement().asString()
        .contains("WithdrawalPayoutService.java:6");
    // 两段字面量拼接（别的文件）
    String concat = "package y; class A { Object f() { return new BizException(409, \"WITHDRAW_\" + \"REFUND_BLOCKED\", \"x\"); } }";
    assertThat(codeSiteProblems(Map.of("WithdrawalPayoutService.java", ok, "A.java", concat), "WithdrawalPayoutService.java")).singleElement().asString().startsWith("A.java:1");
    // 常量拆开再拼：每段都不含 REFUND_BLOCKED
    String split = "package y; class B { static final String P = \"WITHDRAW_REFUND_\"; static final String Q = \"BLOCK\" + \"ED\"; Object f() { return new BizException(409, P + Q, \"x\"); } }";
    assertThat(codeSiteProblems(Map.of("WithdrawalPayoutService.java", ok, "B.java", split), "WithdrawalPayoutService.java")).singleElement().asString().startsWith("B.java:1");
    // 别的文件的 类名.常量
    String consts = "package y; final class Codes { static final String W = \"WITHDRAW_\"; static final String R = \"REFUND_\"; static final String B = \"BLOCK\" + \"ED\"; }";
    String use = "package y; class C { Object f() { return new BizException(409, Codes.W + Codes.R + Codes.B, \"x\"); } }";
    assertThat(codeSiteProblems(Map.of("WithdrawalPayoutService.java", ok, "Codes.java", consts, "C.java", use), "WithdrawalPayoutService.java"))
        .singleElement().asString().startsWith("C.java:1");
    // 半截字面量（运行时拼的另一半）
    String half = "package y; class D { Object f(String x) { return new BizException(409, x + \"_refund_blocked\", \"x\"); } }";
    assertThat(codeSiteProblems(Map.of("WithdrawalPayoutService.java", ok, "D.java", half), "WithdrawalPayoutService.java")).singleElement().asString().startsWith("D.java:1");
    // refundBlocked 里出现两处
    String twice = ok.replace("return new BizException", "String t = \"WITHDRAW_REFUND_BLOCKED\";\n    return new BizException");
    assertThat(codeSiteProblems(Map.of("WithdrawalPayoutService.java", twice), "WithdrawalPayoutService.java")).singleElement().asString().contains("只许一处");
    // 内部类里同名方法不算"那一处"
    String inner = "package x; class WithdrawalPayoutService { static class In { static Object refundBlocked() { return new BizException(409, \"WITHDRAW_REFUND_BLOCKED\", \"x\"); } } }";
    assertThat(codeSiteProblems(Map.of("WithdrawalPayoutService.java", inner), "WithdrawalPayoutService.java")).hasSize(2);
    // 一处都没有 → 检查失效；注释里写的不算
    String none = "package x; class WithdrawalPayoutService { /** WITHDRAW_REFUND_BLOCKED */ static Object refundBlocked() { return null; } }";
    assertThat(codeSiteProblems(Map.of("WithdrawalPayoutService.java", none), "WithdrawalPayoutService.java")).containsExactly("WithdrawalPayoutService.java 的 refundBlocked 里一处 WITHDRAW_REFUND_BLOCKED 都没认出来（检查失效）");
  }

  @Test
  @DisplayName("必拦自测：英文少一个键、中文多一个键 → 报；一一对应 → 不报；别的 err 键不管")
  void selfTest() {
    Set<String> codes = Set.of("A", "B");
    assertThat(problems(codes, Set.of(PREFIX + "A", PREFIX + "B", "OTHER"), "en")).isEmpty();
    assertThat(problems(codes, Set.of(PREFIX + "A"), "en")).containsExactly("en 缺 err." + PREFIX + "B");
    assertThat(problems(codes, Set.of(PREFIX + "A", PREFIX + "B", PREFIX + "C"), "zh-CN"))
        .containsExactly("zh-CN 多了 err." + PREFIX + "C（后端没有这个原因码）");
  }
}
