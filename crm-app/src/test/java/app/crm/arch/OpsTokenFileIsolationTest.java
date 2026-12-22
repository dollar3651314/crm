package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 服务器命令令牌文件（{@code crm.ops.token-file}）每套 Spring 测试上下文一个（PR #10 CI 红，同类问题第 2 次：PR #8 的 ClientIpTrustTest 是第 1 次）。
 * 每套上下文启动时都把新令牌写进这个文件；两套上下文用同一个文件，后起的会覆盖先起的，读文件取令牌的用例就拿错令牌、全回 404，
 * 而且只在某种测试类执行顺序下才出现。
 * 第 3 次（PR #10 测试审查 🟡5）起结构上改了：测试取令牌读这套上下文的 OpsController bean（{@code tokenForTests()}），不读文件。这里两条规则兜底：
 * <ol>
 *   <li>测试源码不许读令牌文件：不许写 {@code ${crm.ops.token-file}}（{@code @Value} 注入路径）；同一个文件里既提到 {@code token-file}
 *       又有读文件的调用（{@code Files.read…}、{@code readString}、{@code readAllBytes} 等）也算（PR #10 测试复审 🟢1）；</li>
 *   <li>会另起一套上下文的测试类（写了 {@code @SpringBootTest}、{@code @MockitoBean}、{@code @MockitoSpyBean}、{@code @MockBean}、{@code @SpyBean}、
 *       {@code @TestPropertySource}、{@code @DynamicPropertySource}、{@code @Import}、{@code @ActiveProfiles}、{@code @ContextConfiguration}、
 *       {@code @DirtiesContext}）都要自己写一个 {@code crm.ops.token-file}，而且各不相同。</li>
 * </ol>
 * 两条规则都有反例用例（拿造出来的源码核对检查本身能报出来）。
 */
class OpsTokenFileIsolationTest {
  private static final Pattern NEW_CONTEXT = Pattern.compile("@(SpringBootTest|MockitoBean|MockitoSpyBean|MockBean|SpyBean|TestPropertySource|DynamicPropertySource|Import|ActiveProfiles|ContextConfiguration|DirtiesContext)\\b");
  private static final Pattern TOKEN_FILE = Pattern.compile("crm\\.ops\\.token-file=([^\"]+)\"");
  private static final Pattern READ_TOKEN_FILE = Pattern.compile("\\$\\{crm\\.ops\\.token-file\\}");
  private static final Pattern FILE_READ = Pattern.compile("\\b(Files\\.read\\w*|readString|readAllBytes|readAllLines|FileReader|FileInputStream)\\b");

  /** 去掉块注释和行注释（注释里提到 @Import 之类的不算）。行注释只认行首或空白后面的 //，字符串里的 jdbc:mysql:// 不误伤 */
  static String code(String src) {
    return src.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)(^|\\s)//.*$", "$1");
  }

  /** 检查一批测试源码（文件名 → 内容），返回问题清单 */
  static List<String> problems(Map<String, String> sources) {
    List<String> out = new ArrayList<>();
    Map<String, String> owner = new HashMap<>();
    for (var e : sources.entrySet()) {
      String name = e.getKey();
      String src = code(e.getValue());
      if (READ_TOKEN_FILE.matcher(src).find()) out.add("读令牌文件路径（${crm.ops.token-file}）：" + name + "，改用 OpsController.tokenForTests()");
      else if (src.contains("token-file") && FILE_READ.matcher(src).find()) out.add("像是在读令牌文件：" + name + "，改用 OpsController.tokenForTests()；若只是读别的文件（登记表、样例 JSON 等），"
            + "用 Jackson readTree(File) 等不经 Files.read… / readAllBytes 的方式（PR #29、#122 两次误判）");
      if (!NEW_CONTEXT.matcher(src).find()) continue;
      Matcher m = TOKEN_FILE.matcher(src);
      if (!m.find()) {
        out.add("会另起上下文，但没写自己的 crm.ops.token-file：" + name);
        continue;
      }
      String prev = owner.putIfAbsent(m.group(1), name);
      if (prev != null) out.add("两套上下文用了同一个令牌文件 " + m.group(1) + "：" + prev + " 和 " + name);
    }
    return out;
  }

  @Test
  @DisplayName("测试源码不读令牌文件；会另起 Spring 上下文的测试类各自写了 crm.ops.token-file，而且互不相同")
  void eachContextHasItsOwnTokenFile() throws IOException {
    Path root = Path.of("src/test/java");
    Map<String, String> sources = new LinkedHashMap<>();
    try (Stream<Path> files = Files.walk(root)) {
      for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
        if (f.getFileName().toString().equals("OpsTokenFileIsolationTest.java")) continue; // 本文件的反例字符串不算
        sources.put(root.relativize(f).toString(), Files.readString(f));
      }
    }
    assertThat(sources.keySet()).as("至少找到 AdminTestSupport").anyMatch(n -> n.endsWith("AdminTestSupport.java"));
    assertThat(problems(sources)).isEmpty();
  }

  @Test
  @DisplayName("反例：读令牌文件、另起上下文没写令牌文件、两套重名都能报出来；注释里提到的、字符串里的 jdbc:mysql:// 不误伤")
  void counterExamples() {
    String q = "\"";
    Map<String, String> bad = new LinkedHashMap<>();
    bad.put("ReadsValue.java", "class A { @Value(" + q + "${crm.ops.token-file}" + q + ") String f; }");
    bad.put("ReadsFile.java", "class B { String t() throws Exception { return Files.readString(Path.of(System.getProperty(" + q + "crm.ops.token-file" + q + "))); } }");
    bad.put("NoOwnFile.java", "@SpringBootTest class C {}");
    bad.put("Dup1.java", "@SpringBootTest(properties = " + q + "crm.ops.token-file=/tmp/x" + q + ") class D {}");
    bad.put("Dup2.java", "@MockitoBean @TestPropertySource(properties = " + q + "crm.ops.token-file=/tmp/x" + q + ") class E {}");
    List<String> p = problems(bad);
    assertThat(p).anyMatch(s -> s.contains("ReadsValue.java")).anyMatch(s -> s.contains("ReadsFile.java") && s.contains("readTree(File)")).anyMatch(s -> s.contains("NoOwnFile.java"))
        .anyMatch(s -> s.contains("Dup1.java") && s.contains("Dup2.java"));
    Map<String, String> ok = new LinkedHashMap<>();
    ok.put("Comment.java", "/** 用 @Import 它的用例 */ class F {}\n// @SpringBootTest 只是注释\nclass G {}");
    ok.put("Jdbc.java", "@SpringBootTest(properties = {" + q + "spring.datasource.url=jdbc:mysql://h/db" + q + ", " + q + "crm.ops.token-file=/tmp/own" + q + "}) class H {}");
    assertThat(problems(ok)).isEmpty();
  }
}
