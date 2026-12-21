package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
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
 * 敏感字段出口清单（#122 审查 🔴1 同类第 2 次 → 机器检查）：交易账号（KH-15）、钱包地址（KH-06 / LB-11）、KYC 审核结果（KH-05）这几类字段，
 * 后台接口只守"能进这页"的权限点时会原样漏出去（客户详情、出金列表、KYC 档案、IB 申请都出过）。
 * 用 Java 解析器扫 crm-app/src/main/java 里所有写出这些字段的地方（方法调用里当键用的字符串 {@code put("login", …)}、record 里同名的组件），按 文件 + 种类 数次数，
 * 必须和 src/test/resources/sensitive-field-exits.json 逐条一致，并且每条写明守它的权限点（或为什么不算出口）。
 * 新加一个出口没登记、登记的出口没了、次数变了都红：改代码的人得想清楚这个出口给谁看，再改清单。
 *
 * <p><b>它只是登记表，不核守卫</b>（#122 复审 🔴R2：键来自 SQL 列名、非字面量键、原始 JSON 换键透传、新接口直接返回已有 record、换名 mt5Login 这几种写法它都看不见）。
 * 守卫靠行为扫描 {@code app.crm.admin.auth.SensitiveExitScanTest}：造哨兵数据，用缺 KH-15 / KH-06 / KH-05 的预置角色调全部后台 GET 接口，看整份返回体。
 */
class SensitiveFieldExitsTest {
  static final List<String> KEYS = List.of("login", "logins", "accounts", "address", "toAddress", "rejectCount", "decidedByName", "verifiedByName",
      "decidedAt", "verifiedAt");
  static final Path SRC = Path.of("src/main/java/app/crm");

  /**
   * 用 JDK 的 Java 解析器读（ParserFirstTest：读生产代码不许用正则）：方法调用里不是最后一个的字符串参数等于字段名（{@code put("login", …)}、
   * {@code Map.of("address", …)} 这类键）记一次 key；record 的组件（非 static 字段）同名记一次 record。返回 文件（相对 app/crm）|种类 → 次数。
   */
  static Map<String, Integer> scan(Path root) throws IOException {
    Map<String, String> sources = new TreeMap<>();
    try (Stream<Path> files = Files.walk(root)) {
      for (Path p : files.filter(f -> f.toString().endsWith(".java")).toList()) {
        sources.put(root.relativize(p).toString().replace('\\', '/'), Files.readString(p));
      }
    }
    JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
    List<JavaFileObject> objs = new ArrayList<>();
    sources.forEach((name, src) -> objs.add(new SimpleJavaFileObject(URI.create("string:///" + name), JavaFileObject.Kind.SOURCE) {
      @Override
      public CharSequence getCharContent(boolean ignoreEncodingErrors) {
        return src;
      }
    }));
    JavacTask task = (JavacTask) jc.getTask(null, null, d -> {}, List.of("-proc:none"), null, objs);
    Map<String, Integer> out = new TreeMap<>();
    for (CompilationUnitTree u : task.parse()) {
      String file = u.getSourceFile().toUri().getPath().substring(1);
      new TreeScanner<Void, Void>() {
        @Override
        public Void visitMethodInvocation(MethodInvocationTree m, Void v) {
          List<? extends ExpressionTree> args = m.getArguments();
          for (int i = 0; i < args.size() - 1; i++) {
            if (args.get(i) instanceof LiteralTree l && l.getValue() instanceof String s && KEYS.contains(s)) out.merge(file + "|key:" + s, 1, Integer::sum);
          }
          return super.visitMethodInvocation(m, v);
        }

        @Override
        public Void visitClass(ClassTree c, Void v) {
          if (c.getKind() == Tree.Kind.RECORD) {
            for (Tree t : c.getMembers()) {
              if (t instanceof VariableTree f && !f.getModifiers().getFlags().contains(Modifier.STATIC) && KEYS.contains(f.getName().toString())) {
                out.merge(file + "|record:" + f.getName(), 1, Integer::sum);
              }
            }
          }
          return super.visitClass(c, v);
        }
      }.scan(u, null);
    }
    return out;
  }

  @Test
  @DisplayName("后台返回体里的交易账号、钱包地址、KYC 审核结果出口都登记在 sensitive-field-exits.json 并写明守它的权限点；新增、删掉、次数变了都要改清单")
  void 敏感字段出口都登记了() throws IOException {
    JsonNode reg = JsonMapper.builder().build().readTree(Files.readString(Path.of("src/test/resources/sensitive-field-exits.json")));
    Map<String, Integer> registered = new TreeMap<>();
    for (JsonNode e : reg.get("exits")) {
      String id = e.get("file").asString() + "|" + e.get("kind").asString();
      assertThat(e.path("guard").asString("").strip()).as("%s 要写明守它的权限点", id).isNotEmpty();
      assertThat(registered.put(id, e.get("count").asInt())).as("%s 登记了两次", id).isNull();
    }
    Map<String, Integer> found = scan(SRC);
    assertThat(found).as("扫到的数量不对：扫描规则坏了").hasSizeGreaterThan(30);
    assertThat(found).as("源码里的出口（文件|种类 → 次数）和 sensitive-field-exits.json 不一致；新出口先想清楚给谁看，再登记并写守它的权限点")
        .isEqualTo(registered);
  }

  @Test
  @DisplayName("扫描规则自测：Map.put / Map.of 里的键、record 组件都认得出；最后一个参数、SQL 里、static 字段、别的字段不算")
  void 扫描规则认得出() throws IOException {
    Path dir = Files.createTempDirectory("sfe");
    try {
      Files.writeString(dir.resolve("A.java"), "class A { void f(java.util.Map<String,Object> m) { m.put(\"login\", 1); m.put(\"name\", 2); m.put(\"k\", \"login\");"
          + " java.util.Map.of(\"x\", 1, \"address\", 2); q(\"SELECT login FROM t\", 1); }\n record R(long login, String toAddress, int other) { static int accounts; } }");
      assertThat(scan(dir)).containsExactlyInAnyOrderEntriesOf(Map.of("A.java|key:login", 1, "A.java|key:address", 1, "A.java|record:login", 1,
          "A.java|record:toAddress", 1));
    } finally {
      try (Stream<Path> s = Files.walk(dir)) {
        s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }
}
