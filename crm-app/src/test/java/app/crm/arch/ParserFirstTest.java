package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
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
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 机器检查：读生产代码（{@code src/main/java}）的测试不许用正则读 Java（《项目索引》问题索引《机器检查自己能被绕过》第 8 次：
 * 做法"新写机器检查的第一行先选解析器"已经写下了，PR #20 的 403 归类检查还是先写成了正则，被审查用全限定名、括号前空格、子类、注释绕过 → 按 C165 ③ 改成机器检查）。
 *
 * <p>怎么认：用 JDK 自带的 Java 解析器读 {@code src/test/java} 每个文件；文件里有字符串字面量含 {@code src/main/java}（就是在读生产代码），
 * 又 import 了 {@code java.util.regex}（或写了 {@code java.util.regex.Pattern} 全名），就算违规，除非登记在 {@link #ALLOW} 里写明理由。
 * 名单要一直有效：登记了的文件必须还在、还在读生产代码、还在用正则（不用了就删掉那一行）。注释里写的不算（解析器不看注释）。
 *
 * <p>拦不住的：不 import、调用 {@code String.matches / replaceAll / split}、{@code Scanner.findAll / findInLine} 这类自带正则的方法读源码；
 * 把正则放进同包的辅助类（这个文件不 import java.util.regex，调辅助类的方法）；把读源码的路径拼出来（不出现 src/main/java 字面量）。
 */
class ParserFirstTest {
  /** 已有的、用正则但有理由的：理由写清楚它为什么可以不用解析器 */
  static final Map<String, String> ALLOW = Map.of(
      "app/crm/admin/auth/StaffPageTest.java", "正则从邮件正文取邀请链接；第 515 行起本身是白名单式检查（生产代码里把员工改成在职的 SQL 只许 activate、restore 两处），只认字面量 'ACTIVE'，写成 SET status = ? 再传参就能绕过——已知缺口，记在《项目索引》第 9 节待办（PR #20 复审 🟢3），改成解析器前先留在名单里",
      "app/crm/arch/AuditScopeTest.java", "M5 第一道（源码粗筛）：只找表名 AUDIT_LOG 出现在哪些文件；第二道 AuditTableRefsTest 读编译后的常量池，不靠正则",
      "app/crm/arch/LockingReadTest.java", "SQL 由按字符的扫描器取出、规则 4 用 JSqlParser 解析；正则只在扫描器取出的单条 SQL 上找关键字（问题索引第 6 次已改）");

  record Finding(boolean readsMain, boolean regex) {}

  static Map<String, Finding> scan(Map<String, String> sources) throws IOException {
    JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
    List<JavaFileObject> objs = new ArrayList<>();
    sources.forEach((name, src) -> objs.add(new SimpleJavaFileObject(URI.create("string:///" + name), JavaFileObject.Kind.SOURCE) {
      @Override
      public CharSequence getCharContent(boolean ignoreEncodingErrors) {
        return src;
      }
    }));
    JavacTask task = (JavacTask) jc.getTask(null, null, d -> {}, List.of("-proc:none"), null, objs);
    Map<String, Finding> out = new TreeMap<>();
    for (CompilationUnitTree u : task.parse()) {
      boolean[] f = {false, false};
      new TreeScanner<Void, Void>() {
        @Override
        public Void visitLiteral(LiteralTree l, Void v) {
          if (l.getValue() instanceof String s && s.contains("src/main/java")) f[0] = true;
          return null;
        }

        /** import 语句（含 java.util.regex.*）和代码里写的全名都是 MemberSelect，一处认 */
        @Override
        public Void visitMemberSelect(MemberSelectTree m, Void v) {
          if (m.toString().startsWith("java.util.regex")) f[1] = true;
          return super.visitMemberSelect(m, v);
        }
      }.scan(u, null);
      out.put(u.getSourceFile().toUri().getPath().substring(1), new Finding(f[0], f[1]));
    }
    return out;
  }

  static List<String> problems(Map<String, Finding> found, Map<String, String> allow) {
    List<String> out = new ArrayList<>();
    found.forEach((file, f) -> {
      if (f.readsMain() && f.regex() && !allow.containsKey(file)) out.add(file + "：读生产代码的测试用了正则，改用 Java 解析器（JavacTask.parse），见本类说明");
    });
    allow.keySet().forEach(file -> {
      Finding f = found.get(file);
      if (f == null || !f.readsMain() || !f.regex()) out.add(file + "：登记在名单里但已经不在 / 不读生产代码 / 不用正则了，删掉这一行");
    });
    return out;
  }

  @Test
  @DisplayName("机器检查（整个 src/test/java + 名单）：读生产代码的测试不用正则读 Java；名单里每一行都还有效")
  void 读生产代码的测试用解析器() throws IOException {
    Map<String, String> sources = new TreeMap<>();
    Path root = Path.of("src/test/java");
    try (Stream<Path> files = Files.walk(root)) {
      for (Path f : files.filter(x -> x.toString().endsWith(".java")).toList()) sources.put(root.relativize(f).toString().replace('\\', '/'), Files.readString(f));
    }
    Map<String, Finding> found = scan(sources);
    assertThat(found).containsKeys("app/crm/arch/AuditLabelsTest.java", "app/crm/admin/auth/StarRefusalAuditTest.java");
    assertThat(found.get("app/crm/admin/auth/StarRefusalAuditTest.java")).isEqualTo(new Finding(true, false));
    assertThat(problems(found, ALLOW)).isEmpty();
  }

  @Test
  @DisplayName("机器检查的反例（每条只违反一条规则）：读生产代码又 import 正则（含通配）红；写全名 java.util.regex.Pattern 也红；不读生产代码的用正则不报；注释里的 src/main/java 不算；名单里过期的一行红")
  void 反例() throws IOException {
    String reads = "class A { Object p = java.nio.file.Path.of(\"src/main/java\"); }";
    assertThat(problems(scan(Map.of("A.java", "import java.util.regex.Pattern; " + reads)), Map.of())).singleElement().asString().contains("改用 Java 解析器");
    assertThat(problems(scan(Map.of("A.java", "class A { Object p = java.nio.file.Path.of(\"src/main/java\"); Object r = java.util.regex.Pattern.compile(\"x\"); }")), Map.of()))
        .singleElement().asString().contains("改用 Java 解析器");
    assertThat(problems(scan(Map.of("A.java", "import java.util.regex.*; " + reads)), Map.of())).singleElement().asString().contains("改用 Java 解析器");
    assertThat(problems(scan(Map.of("A.java", "import java.util.regex.Pattern; class A { }")), Map.of())).isEmpty();
    assertThat(problems(scan(Map.of("A.java", "import java.util.regex.Pattern; class A { /* src/main/java */ }")), Map.of())).isEmpty();
    assertThat(problems(scan(Map.of("A.java", reads)), Map.of("A.java", "以前用过"))).singleElement().asString().contains("删掉这一行");
  }
}
