package app.crm.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.mt5sim.Mt5SimApplication;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.mock.env.MockEnvironment;

/**
 * mt-gateway 对 mt5-sim 联调（第 0 批骨架）：在同一个 JVM 里起一个模拟器（独立的 Spring 上下文和端口）。
 * 模拟器的配置写在这里：两个工程的 application.yml 同名，测试 classpath 上只看得到网关自己的那份。
 */
class GatewaySimTest {
  static ConfigurableApplicationContext sim;
  static String url;

  @BeforeAll
  static void startSim() {
    sim = new SpringApplicationBuilder(Mt5SimApplication.class).profiles("test").properties(
        "server.port=0", "server.address=127.0.0.1", "mt5-sim.first-login=100001", "mt5-sim.time-rule=NY_PLUS_7",
        "mt5-sim.groups[0]=real\\standard", "mt5-sim.contract-sizes.EURUSD=100000", "mt5-sim.webhook-timeout-ms=1000",
        "mt5-sim.control-enabled=true", "mt5-sim.callback-hosts[0]=127.0.0.1", "spring.main.banner-mode=off").run();
    url = "http://127.0.0.1:" + ((WebServerApplicationContext) sim).getWebServer().getPort();
  }

  @AfterAll
  static void stopSim() {
    sim.close();
  }

  static Mt5Client client(boolean prod) {
    var props = new GatewayProperties(url, "", "", Duration.ofSeconds(5),
        List.of("auth/start", "auth/answer", "time/server", "user/add", "user/logins", "trade/balance"));
    return new Mt5Client(props, prod);
  }

  @Test
  void 握手_调用_认出模拟器和推断实现() throws Exception {
    Mt5Client c = client(false);
    c.handshake();
    var t = c.call("time/server", Map.of());
    assertThat(t.done()).isTrue();
    assertThat(t.simulator()).isTrue();
    assertThat(t.inferred()).isFalse();
    c.call("user/add", Map.of("group", "real\\standard", "leverage", 100, "pass_main", "Main1234", "pass_investor", "Inv12345"));
    var logins = c.call("user/logins", Map.of("group", "real*"));
    assertThat(logins.inferred()).isTrue();
    assertThat(logins.answer().size()).isEqualTo(1);
  }

  @Test
  void 来源标记原样转给模拟器_后台任务的推断调用单独计数() throws Exception {
    var props = new GatewayProperties(url, "", "", Duration.ofSeconds(5), List.of("auth/start", "auth/answer", "deal/get_batch"));
    Mt5Client c = new Mt5Client(props, false);
    long before = app.crm.mt5sim.MarkerFilter.inferredHits();
    long jobBefore = app.crm.mt5sim.MarkerFilter.jobInferredHits().getOrDefault("deal/get_batch", 0L);
    var r = c.execute("deal/get_batch", Map.of("group", "*", "from", 0, "to", 1), Mt5Client.JOB_ORIGIN);
    assertThat(r.inferred()).isTrue();
    assertThat(app.crm.mt5sim.MarkerFilter.inferredHits()).isEqualTo(before);
    assertThat(app.crm.mt5sim.MarkerFilter.jobInferredHits()).containsEntry("deal/get_batch", jobBefore + 1);
    c.execute("deal/get_batch", Map.of("group", "*", "from", 0, "to", 1));
    assertThat(app.crm.mt5sim.MarkerFilter.inferredHits()).isEqualTo(before + 1);
  }

  @Test
  void 白名单外的命令不转() {
    assertThatThrownBy(() -> client(false).call("deal/get_batch", Map.of())).hasMessageContaining("白名单");
  }

  @Test
  void 生产模式拒绝模拟器的响应() {
    assertThatThrownBy(() -> client(true).call("time/server", Map.of())).hasMessageContaining("模拟器");
  }

  @Test
  void 连不上算状态不明() {
    var props = new GatewayProperties("http://127.0.0.1:1", "", "", Duration.ofSeconds(1), List.of("time/server"));
    assertThatThrownBy(() -> new Mt5Client(props, false).call("time/server", Map.of())).isInstanceOf(Mt5Client.Mt5Unknown.class);
  }

  static MockEnvironment prod(String... profiles) {
    MockEnvironment env = new MockEnvironment();
    env.setActiveProfiles(profiles);
    env.setProperty("mt-gateway.mt5-url", "https://mt5.example.invalid");
    env.setProperty("mt-gateway.manager-login", "x");
    env.setProperty("mt-gateway.manager-password", "x");
    return env;
  }

  @Test
  void 生产配置指向模拟器_启动检查不通过() {
    MockEnvironment env = prod("prod");
    assertThat(ProductionGuard.problems(env)).isEmpty();
    env.setProperty("mt-gateway.mt5-url", "http://mt5-sim:8095");
    assertThat(ProductionGuard.problems(env)).singleElement().asString().contains("指向了模拟器");
  }

  @Test
  void 忘了设profile也按生产查_登录名密码不能空() {
    MockEnvironment env = prod();
    assertThat(ProductionGuard.isProduction(env)).isTrue();
    env.setProperty("mt-gateway.manager-login", "");
    env.setProperty("mt-gateway.manager-password", " ");
    assertThat(ProductionGuard.problems(env)).satisfiesExactly(
        p -> assertThat(p).contains("MT5 Manager 登录名"), p -> assertThat(p).contains("MT5 Manager 密码"));
    env.setProperty("mt-gateway.mt5-url", "");
    assertThat(ProductionGuard.problems(env)).hasSize(3).first().asString().contains("没有配置 MT5 地址");
  }

  @Test
  void 测试类profile不管_和prod同时带要拦() {
    MockEnvironment env = prod("staging");
    env.setProperty("mt-gateway.mt5-url", "http://mt5-sim:8095");
    env.setProperty("mt-gateway.manager-password", "");
    assertThat(ProductionGuard.problems(env)).isEmpty();
    env.setActiveProfiles("prod", "staging");
    // 同时带：先报冲突，再照生产查一遍（指向模拟器、密码空都列出来）
    assertThat(ProductionGuard.problems(env)).satisfiesExactly(
        p -> assertThat(p).contains("同时使用"), p -> assertThat(p).contains("指向了模拟器"), p -> assertThat(p).contains("MT5 Manager 密码"));
  }
}
