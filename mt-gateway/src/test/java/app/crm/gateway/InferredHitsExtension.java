package app.crm.gateway;

import app.crm.mt5sim.MarkerFilter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * 运行时记录"哪个用例碰到了推断实现的接口"（第 1 批，测试审查 🟡1）：每个用例前后各读一次模拟器的推断标记计数（同一 JVM），
 * 差值 > 0 就把用例名（@DisplayName）追加到 {@code target/surefire-reports/inferred-hits-gateway.txt}，CI 和测试报告一起交给验收对照检查。
 * 靠 junit-platform.properties 自动注册，所有网关测试都生效。测试按顺序跑（没开并行），差值不会算到别的用例头上。
 */
public class InferredHitsExtension implements BeforeEachCallback, AfterEachCallback {
  static final Path OUT = Path.of("target", "surefire-reports", "inferred-hits-gateway.txt");
  private static final ExtensionContext.Namespace NS = ExtensionContext.Namespace.create(InferredHitsExtension.class);

  @Override
  public void beforeEach(ExtensionContext ctx) {
    ctx.getStore(NS).put("before", MarkerFilter.inferredHits());
  }

  @Override
  public void afterEach(ExtensionContext ctx) throws IOException {
    long before = ctx.getStore(NS).get("before", Long.class);
    if (MarkerFilter.inferredHits() > before) {
      Files.createDirectories(OUT.getParent());
      // 没写 @DisplayName 时 JUnit 的显示名带 "()"，测试报告里不带，去掉好对上
      Files.writeString(OUT, ctx.getDisplayName().replaceFirst("\\(\\)$", "") + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
  }
}
