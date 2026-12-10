package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 服务器命令令牌文件（{@code crm.ops.token-file}）每套 Spring 测试上下文一个（PR #10 CI 红，同类问题第 2 次：PR #8 的 ClientIpTrustTest 是第 1 次）。
 * 每套上下文启动时都把新令牌写进这个文件；两套上下文用同一个文件，后起的会覆盖先起的，读文件取令牌的用例（Reset2faTest、StaffPageTest）就拿错令牌、全回 404，
 * 而且只在某种测试类执行顺序下才出现。所以规定：凡是会另起一套上下文的测试类（写了 {@code @SpringBootTest}、{@code @MockitoBean}、
 * {@code @TestPropertySource}、{@code @DynamicPropertySource}，以及 {@code @MockitoSpyBean}、{@code @MockBean}、{@code @SpyBean}、{@code @Import}、
 * {@code @ActiveProfiles}、{@code @ContextConfiguration}、{@code @DirtiesContext}），都要自己写一个 {@code crm.ops.token-file}，而且各不相同。
 * 第 3 次（PR #10 测试审查 🟡5）起结构上改了：测试取令牌改为读这套上下文的 OpsController bean（{@code tokenForTests()}），不再读文件；
 * 这里留作兜底，防止以后有人又去读文件。
 */
class OpsTokenFileIsolationTest {
  private static final Pattern NEW_CONTEXT = Pattern.compile("@(SpringBootTest|MockitoBean|MockitoSpyBean|MockBean|SpyBean|TestPropertySource|DynamicPropertySource|Import|ActiveProfiles|ContextConfiguration|DirtiesContext)\\b");
  private static final Pattern TOKEN_FILE = Pattern.compile("crm\\.ops\\.token-file=([^\"]+)\"");

  @Test
  @DisplayName("会另起 Spring 上下文的测试类各自写了 crm.ops.token-file，而且互不相同")
  void eachContextHasItsOwnTokenFile() throws IOException {
    Path root = Path.of("src/test/java");
    List<String> missing = new ArrayList<>();
    Map<String, String> owner = new HashMap<>();
    List<String> dup = new ArrayList<>();
    try (Stream<Path> files = Files.walk(root)) {
      for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
        // 去掉块注释和行注释（注释里提到 @Import 之类的不算）
        String src = Files.readString(f).replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
        if (!NEW_CONTEXT.matcher(src).find()) continue;
        Matcher m = TOKEN_FILE.matcher(src);
        if (!m.find()) {
          missing.add(root.relativize(f).toString());
          continue;
        }
        String prev = owner.putIfAbsent(m.group(1), f.getFileName().toString());
        if (prev != null) dup.add(m.group(1) + "：" + prev + " 和 " + f.getFileName());
      }
    }
    assertThat(owner).as("至少找到 AdminTestSupport 这一套").isNotEmpty();
    assertThat(missing).as("这些测试类会另起上下文，但没写自己的 crm.ops.token-file").isEmpty();
    assertThat(dup).as("两套上下文用了同一个令牌文件").isEmpty();
  }
}
