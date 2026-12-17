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
import java.util.Set;
import java.util.TreeSet;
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
 * <p>第 3 批 B3-2 起有一处登记（{@link #DEFAULT_CONTEXT}）：契约测试是我方写、外包原样放进仓库、一个字不能改的文件（任务书第三节，逐个核对 SHA-256），
 * 没写自己的令牌文件。登记只认"裸"的默认上下文，规则 2 要防的"两套不同的上下文写同一个文件"照样防得住：
 * <ul>
 *   <li>登记的文件另起上下文的注解只许是不带参数的 {@code @SpringBootTest} 和 {@code @ActiveProfiles("test")}，不许有内部配置类
 *       （{@code @Configuration}、{@code @TestConfiguration}）、不许写令牌文件——这样它们的上下文配置完全一样，Spring 缓存里是同一套上下文，
 *       用 application-test.yml 的默认令牌文件 {@link #DEFAULT_TOKEN_FILE}；</li>
 *   <li>默认令牌文件算这一组占用了，别的类再写这个文件名按重名报；没登记的类不写令牌文件照旧报；</li>
 *   <li>登记的文件找不到了也报（名单只减不增，契约改版时一起把令牌文件写进去、从这里删掉）。</li>
 * </ul>
 */
class OpsTokenFileIsolationTest {
  private static final Pattern NEW_CONTEXT = Pattern.compile("@(SpringBootTest|MockitoBean|MockitoSpyBean|MockBean|SpyBean|TestPropertySource|DynamicPropertySource|Import|ActiveProfiles|ContextConfiguration|DirtiesContext)\\b");
  private static final Pattern TOKEN_FILE = Pattern.compile("crm\\.ops\\.token-file=([^\"]+)\"");
  private static final Pattern READ_TOKEN_FILE = Pattern.compile("\\$\\{crm\\.ops\\.token-file\\}");
  private static final Pattern FILE_READ = Pattern.compile("\\b(Files\\.read\\w*|readString|readAllBytes|readAllLines|FileReader|FileInputStream)\\b");
  /** 登记的文件里允许出现的、会另起上下文的注解（原样）：只有这两种写法 */
  private static final Set<String> BARE = Set.of("@SpringBootTest", "@ActiveProfiles(\"test\")");
  private static final Pattern CONTEXT_ANNOTATION = Pattern.compile("@(SpringBootTest|MockitoBean|MockitoSpyBean|MockBean|SpyBean|TestPropertySource|DynamicPropertySource|Import|ActiveProfiles|ContextConfiguration|DirtiesContext|Configuration|TestConfiguration)\\b(\\s*\\([^)]*\\))?");

  /** application-test.yml 里的默认令牌文件（登记的默认上下文用它） */
  static final String DEFAULT_TOKEN_FILE = "${java.io.tmpdir}/crm-ops-token-test";

  /** 用默认上下文、不写自己令牌文件的契约测试（我方写、外包原样放、不能改；第 3 批契约 A，B3-2）。只许删，不许为别的文件加 */
  static final Set<String> DEFAULT_CONTEXT = Set.of(
      "app/crm/funds/contract/WalletOpsContractTest.java",
      "app/crm/funds/contract/WalletOpsTxContractTest.java",
      "app/crm/funds/contract/WalletOpsConcurrencyContractTest.java");

  /** 去掉块注释和行注释（注释里提到 @Import 之类的不算）。行注释只认行首或空白后面的 //，字符串里的 jdbc:mysql:// 不误伤 */
  static String code(String src) {
    return src.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)(^|\\s)//.*$", "$1");
  }

  /** 检查一批测试源码（文件名 → 内容），返回问题清单（没有登记） */
  static List<String> problems(Map<String, String> sources) {
    return problems(sources, Set.of());
  }

  /** 检查一批测试源码；defaultContext 是登记的、用默认上下文的文件（见类注释） */
  static List<String> problems(Map<String, String> sources, Set<String> defaultContext) {
    List<String> out = new ArrayList<>();
    Map<String, String> owner = new HashMap<>();
    if (!defaultContext.isEmpty()) owner.put(DEFAULT_TOKEN_FILE, "登记的默认上下文 " + new TreeSet<>(defaultContext));
    for (String f : new TreeSet<>(defaultContext)) {
      if (!sources.containsKey(f)) out.add("登记的默认上下文文件找不到了：" + f + "（从 DEFAULT_CONTEXT 删掉）");
    }
    for (var e : sources.entrySet()) {
      String name = e.getKey();
      String src = code(e.getValue());
      if (READ_TOKEN_FILE.matcher(src).find()) out.add("读令牌文件路径（${crm.ops.token-file}）：" + name + "，改用 OpsController.tokenForTests()");
      else if (src.contains("token-file") && FILE_READ.matcher(src).find()) out.add("像是在读令牌文件：" + name + "，改用 OpsController.tokenForTests()");
      if (!NEW_CONTEXT.matcher(src).find()) continue;
      if (defaultContext.contains(name)) {
        Matcher a = CONTEXT_ANNOTATION.matcher(src);
        while (a.find()) {
          if (!BARE.contains(a.group().replaceAll("\\s+", ""))) out.add("登记的默认上下文文件只许写不带参数的 @SpringBootTest 和 @ActiveProfiles(\"test\")，却写了 " + a.group() + "：" + name);
        }
        if (src.contains("token-file")) out.add("登记的默认上下文文件写了令牌文件：" + name + "（从 DEFAULT_CONTEXT 删掉）");
        continue;
      }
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
    assertThat(problems(sources, DEFAULT_CONTEXT)).isEmpty();
  }

  @Test
  @DisplayName("反例：登记的默认上下文文件多写了别的注解 / 带参数的 @SpringBootTest / 内部配置类 / 令牌文件、找不到了、别人占用默认令牌文件都能报出来；裸写法不报")
  void defaultContextCounterExamples() {
    String q = "\"";
    Set<String> reg = Set.of("Bare.java", "Mock.java", "Props.java", "Conf.java", "Own.java", "Gone.java");
    Map<String, String> src = new LinkedHashMap<>();
    src.put("Bare.java", "@SpringBootTest\n@ActiveProfiles(" + q + "test" + q + ")\nclass A extends S {}");
    src.put("Mock.java", "@SpringBootTest @ActiveProfiles(" + q + "test" + q + ") class B { @MockitoBean Clock c; }");
    src.put("Props.java", "@SpringBootTest(properties = " + q + "x=1" + q + ") @ActiveProfiles(" + q + "test" + q + ") class C {}");
    src.put("Conf.java", "@SpringBootTest @ActiveProfiles(" + q + "test" + q + ") class D { @TestConfiguration static class K {} }");
    src.put("Own.java", "@SpringBootTest(properties = " + q + "crm.ops.token-file=/tmp/own" + q + ") @ActiveProfiles(" + q + "test" + q + ") class E {}");
    src.put("Taker.java", "@SpringBootTest(properties = " + q + "crm.ops.token-file=" + DEFAULT_TOKEN_FILE + q + ") class F {}");
    src.put("NotRegistered.java", "@SpringBootTest @ActiveProfiles(" + q + "test" + q + ") class G {}");
    List<String> p = problems(src, reg);
    assertThat(problems(Map.of("Bare.java", src.get("Bare.java")), Set.of("Bare.java"))).as("裸写法登记了不报").isEmpty();
    assertThat(p).noneMatch(s -> s.endsWith("：Bare.java"))
        .anyMatch(s -> s.contains("Mock.java") && s.contains("@MockitoBean"))
        .anyMatch(s -> s.contains("Props.java") && s.contains("@SpringBootTest(properties"))
        .anyMatch(s -> s.contains("Conf.java") && s.contains("@TestConfiguration"))
        .anyMatch(s -> s.contains("Own.java") && s.contains("写了令牌文件"))
        .anyMatch(s -> s.contains("Gone.java") && s.contains("找不到"))
        .anyMatch(s -> s.contains("Taker.java") && s.contains("登记的默认上下文"))
        .anyMatch(s -> s.contains("NotRegistered.java") && s.contains("没写自己的 crm.ops.token-file"));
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
    assertThat(p).anyMatch(s -> s.contains("ReadsValue.java")).anyMatch(s -> s.contains("ReadsFile.java")).anyMatch(s -> s.contains("NoOwnFile.java"))
        .anyMatch(s -> s.contains("Dup1.java") && s.contains("Dup2.java"));
    Map<String, String> ok = new LinkedHashMap<>();
    ok.put("Comment.java", "/** 用 @Import 它的用例 */ class F {}\n// @SpringBootTest 只是注释\nclass G {}");
    ok.put("Jdbc.java", "@SpringBootTest(properties = {" + q + "spring.datasource.url=jdbc:mysql://h/db" + q + ", " + q + "crm.ops.token-file=/tmp/own" + q + "}) class H {}");
    assertThat(problems(ok)).isEmpty();
  }
}
