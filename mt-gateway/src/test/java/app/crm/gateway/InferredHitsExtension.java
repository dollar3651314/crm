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
 * 差值 > 0 就把"类全名 TAB 用例显示名"（和 surefire 报告里的 classname、name 一致，验收对照检查按它精确对）追加到
 * {@code target/surefire-reports/inferred-hits-gateway.txt}，CI 和测试报告一起交给验收对照检查。
 * 靠 junit-platform.properties 自动注册，所有网关测试都生效。差值按用例前后算，所以不许并行：开了并行直接失败（测试审查 🟡5c）。
 * 管不到的（写在项目地图）：{@code @BeforeAll}、静态初始化、Spring 上下文启动时调到的推断接口不算到任何用例头上；
 * {@code @ParameterizedTest} 每次调用的显示名是 "[1] …"，丢了方法上的 AC 编号，所以 AC 用例不要用参数化。
 */
public class InferredHitsExtension implements BeforeEachCallback, AfterEachCallback {
  static final Path OUT = Path.of("target", "surefire-reports", "inferred-hits-gateway.txt");
  private static final ExtensionContext.Namespace NS = ExtensionContext.Namespace.create(InferredHitsExtension.class);

  @Override
  public void beforeEach(ExtensionContext ctx) {
    if (ctx.getConfigurationParameter("junit.jupiter.execution.parallel.enabled").map(Boolean::parseBoolean).orElse(false)) {
      throw new IllegalStateException("网关测试开了并行：推断标记按用例前后的差值记，并行会算错，先关掉 junit.jupiter.execution.parallel.enabled");
    }
    ctx.getStore(NS).put("before", MarkerFilter.inferredHits());
  }

  @Override
  public void afterEach(ExtensionContext ctx) throws IOException {
    long before = ctx.getStore(NS).get("before", Long.class);
    if (MarkerFilter.inferredHits() > before) {
      Files.createDirectories(OUT.getParent());
      // 没写 @DisplayName 时 JUnit 的显示名带 "()"，测试报告里不带，去掉好对上
      String line = ctx.getRequiredTestClass().getName() + "\t" + ctx.getDisplayName().replaceFirst("\\(\\)$", "") + "\n";
      Files.writeString(OUT, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
  }
}
