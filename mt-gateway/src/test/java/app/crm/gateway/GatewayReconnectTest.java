package app.crm.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.mt5sim.Mt5SimApplication;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.Security;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * crm-gateway-reconnect#1：MT5 重启后网关怎么恢复。
 *
 * <p>第一条用真的 mt5-sim（同一个 JVM，同一个端口关掉再起）；其余用一个只会"回 JSON / 直接断开 / 不回话"的假 MT5（原始 socket），
 * 数它收到几次请求，断言"查询类连接层出错有限重试、资金类不重发、业务拒绝和读超时不算连接层出错"。
 */
class GatewayReconnectTest {
  private ConfigurableApplicationContext sim;
  private FakeMt5 fake;

  @AfterEach
  void stop() throws IOException {
    if (sim != null) sim.close();
    if (fake != null) fake.close();
  }

  static GatewayProperties props(String url) {
    return new GatewayProperties(url, "", "", Duration.ofSeconds(5),
        List.of("auth/start", "auth/answer", "test/access", "time/server", "trade/balance", "user/get"));
  }

  static GatewayLimits limits(Duration read) {
    return new GatewayLimits(4, 100, read, read, Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ofSeconds(60));
  }

  static ConfigurableApplicationContext startSim(int port) {
    return new SpringApplicationBuilder(Mt5SimApplication.class).profiles("test").properties(
        "server.port=" + port, "server.address=127.0.0.1", "mt5-sim.first-login=100001", "mt5-sim.time-rule=NY_PLUS_7",
        "mt5-sim.groups[0]=real\\standard", "mt5-sim.control-enabled=true", "mt5-sim.callback-hosts[0]=127.0.0.1",
        "mt5-sim.webhook-timeout-ms=1000", "mt5-sim.contract-sizes.EURUSD=100000", "spring.main.banner-mode=off").run("--server.port=" + port);
  }

  @Test
  @DisplayName("MT5 重启：停机时连接层出错当场作废会话和连接，模拟器在同一端口起来后第一次调用就成功（不等 60 秒探活）")
  void simRestartRecoversOnNextCall() throws Exception {
    sim = startSim(0);
    int port = ((WebServerApplicationContext) sim).getWebServer().getPort();
    var c = new Mt5Client(props("http://127.0.0.1:" + port), limits(Duration.ofSeconds(5)), false);
    assertThat(c.execute("time/server", Map.of()).outcome()).isEqualTo(Outcomes.Outcome.DONE);
    assertThat(c.sessionReady()).isTrue();
    int recyclesBefore = c.recycles();

    sim.close();
    sim = null;
    // 停机期间：连接被拒绝 → 确定没发出（查询类在这次调用里退避重试 2 次后仍回 REFUSED），会话和连接池已作废
    assertThat(c.execute("time/server", Map.of()).outcome()).isEqualTo(Outcomes.Outcome.REFUSED);
    assertThat(c.sessionReady()).isFalse();
    assertThat(c.recycles()).isGreaterThan(recyclesBefore);

    sim = startSim(port);
    // 起来后下一次调用：重新连接、重新握手，成功
    assertThat(c.execute("time/server", Map.of()).outcome()).isEqualTo(Outcomes.Outcome.DONE);
    assertThat(c.sessionReady()).isTrue();
  }

  @Test
  @DisplayName("连接已建立、回了半截又被断开（读到 EOF）：查询类退避后最多再试 2 次；资金类只发 1 次不重发，判不明")
  void brokenConnectionRetriesQueriesOnly() throws Exception {
    fake = new FakeMt5(Map.of("/api/user/get", Mode.BREAK, "/api/trade/balance", Mode.BREAK));
    var c = new Mt5Client(props(fake.url()), limits(Duration.ofSeconds(5)), false);

    long t0 = System.nanoTime();
    assertThat(c.execute("user/get", Map.of("login", 1)).outcome()).isEqualTo(Outcomes.Outcome.FAILED);
    long ms = (System.nanoTime() - t0) / 1_000_000;
    assertThat(fake.hits("/api/user/get")).isEqualTo(1 + Mt5Client.RETRY_BACKOFF_MS.length);
    assertThat(ms).as("退避生效（250 + 1000 毫秒）").isGreaterThanOrEqualTo(1200);
    // 每次重试前会话已作废，所以每次都重新握手
    assertThat(fake.hits("/api/auth/start")).isEqualTo(1 + Mt5Client.RETRY_BACKOFF_MS.length);

    assertThat(c.execute("trade/balance", Map.of("login", 1, "amount", 1)).outcome()).isEqualTo(Outcomes.Outcome.UNKNOWN);
    assertThat(fake.hits("/api/trade/balance")).isEqualTo(1);
    assertThat(c.sessionReady()).isFalse();
  }

  @Test
  @DisplayName("握手时连接被断开：回 REFUSED（业务命令没发出）；查询类重试，资金类不重试")
  void handshakeBrokenIsRefused() throws Exception {
    fake = new FakeMt5(Map.of("/api/auth/start", Mode.BREAK));
    var c = new Mt5Client(props(fake.url()), limits(Duration.ofSeconds(5)), false);
    assertThat(c.execute("trade/balance", Map.of("login", 1, "amount", 1)).outcome()).isEqualTo(Outcomes.Outcome.REFUSED);
    assertThat(fake.hits("/api/auth/start")).isEqualTo(1);
    assertThat(fake.hits("/api/trade/balance")).isZero();
    assertThat(c.execute("user/get", Map.of("login", 1)).outcome()).isEqualTo(Outcomes.Outcome.REFUSED);
    assertThat(fake.hits("/api/auth/start")).isEqualTo(1 + 1 + Mt5Client.RETRY_BACKOFF_MS.length);
  }

  @Test
  @DisplayName("业务拒绝（retcode 3）不算连接层出错：不重试、不作废会话和连接")
  void businessRefusalIsNotConnectionFailure() throws Exception {
    fake = new FakeMt5(Map.of("/api/trade/balance", Mode.REFUSE, "/api/user/get", Mode.REFUSE));
    var c = new Mt5Client(props(fake.url()), limits(Duration.ofSeconds(5)), false);
    assertThat(c.execute("trade/balance", Map.of("login", 1, "amount", 1)).outcome()).isEqualTo(Outcomes.Outcome.REFUSED);
    assertThat(c.execute("user/get", Map.of("login", 1)).outcome()).isEqualTo(Outcomes.Outcome.FAILED);
    assertThat(fake.hits("/api/trade/balance")).isEqualTo(1);
    assertThat(fake.hits("/api/user/get")).isEqualTo(1);
    assertThat(fake.hits("/api/auth/start")).isEqualTo(1);
    assertThat(c.sessionReady()).isTrue();
    assertThat(c.recycles()).isZero();
  }

  @Test
  @DisplayName("读超时不算连接层出错：查询类判失败、不重试、不作废会话（MT5 只是慢）")
  void readTimeoutIsNotConnectionFailure() throws Exception {
    fake = new FakeMt5(Map.of("/api/user/get", Mode.HANG));
    var c = new Mt5Client(props(fake.url()), limits(Duration.ofMillis(400)), false);
    assertThat(c.execute("user/get", Map.of("login", 1)).outcome()).isEqualTo(Outcomes.Outcome.FAILED);
    assertThat(fake.hits("/api/user/get")).isEqualTo(1);
    assertThat(c.sessionReady()).isTrue();
    assertThat(c.recycles()).isZero();
  }

  @Test
  @DisplayName("MT5 一直连不上：换连接池有上限（同一代只换一次、两次至少隔 1 秒），查询类每次调用最多 3 次尝试")
  void recycleIsCapped() throws Exception {
    int port;
    try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      port = s.getLocalPort();
    }
    var c = new Mt5Client(props("http://127.0.0.1:" + port), limits(Duration.ofSeconds(1)), false);
    // 资金类不重试：连续 5 次只在第一次换连接池（都在 1 秒内）
    for (int i = 0; i < 5; i++) {
      assertThat(c.execute("trade/balance", Map.of("login", 1, "amount", 1)).outcome()).isEqualTo(Outcomes.Outcome.REFUSED);
    }
    assertThat(c.recycles()).isEqualTo(1);
    // 查询类一次调用 3 次尝试、跨 1.25 秒：最多再换 2 次
    assertThat(c.execute("time/server", Map.of()).outcome()).isEqualTo(Outcomes.Outcome.REFUSED);
    assertThat(c.recycles()).isBetween(1, 3);
  }

  @Test
  @DisplayName("网关 JVM 的 DNS 缓存：查不到只缓存 1 秒、查到的缓存 5 秒（JDK 默认 10 秒 / 30 秒会让 MT5 重启后 10 秒内都报连不上）")
  void dnsCacheShortened() {
    GatewayDns.apply();
    if (System.getProperty("sun.net.inetaddr.negative.ttl") == null) {
      assertThat(Security.getProperty("networkaddress.cache.negative.ttl")).isEqualTo(GatewayDns.NEGATIVE_TTL).isEqualTo("1");
    }
    if (System.getProperty("sun.net.inetaddr.ttl") == null) {
      assertThat(Security.getProperty("networkaddress.cache.ttl")).isEqualTo(GatewayDns.TTL).isEqualTo("5");
    }
  }

  /**
   * BREAK = 回一行状态行就断开（读到 EOF）；DROP = 收到请求一个字节都不回就断开——以前 JDK HttpClient 对 GET 会自己悄悄重发一次
   * （ConnectionExpiredException），crm-gateway-fund-replay#1 起关掉了（{@link NoAutoResend}），守住它的用例在 {@link GatewayFundReplayTest}。
   */
  enum Mode { OK, BREAK, DROP, REFUSE, HANG }

  /** 假 MT5：按路径回 "0 Done"、回半截就断开、一个字节不回就断开、回 "3 Invalid parameters" 或一直不回；每条连接只处理一个请求。 */
  static final class FakeMt5 implements AutoCloseable {
    private final ServerSocket server;
    private final Map<String, Mode> modes;
    private final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();
    private final Thread acceptor;

    FakeMt5(Map<String, Mode> modes) throws IOException {
      this.modes = modes;
      this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
      this.acceptor = Thread.ofVirtual().start(this::acceptLoop);
    }

    String url() {
      return "http://127.0.0.1:" + server.getLocalPort();
    }

    int hits(String path) {
      AtomicInteger n = hits.get(path);
      return n == null ? 0 : n.get();
    }

    private void acceptLoop() {
      while (!server.isClosed()) {
        try {
          Socket s = server.accept();
          Thread.ofVirtual().start(() -> handle(s));
        } catch (IOException e) {
          return;
        }
      }
    }

    private void handle(Socket s) {
      try (s) {
        var in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
        String requestLine = in.readLine();
        if (requestLine == null) return;
        String line;
        while ((line = in.readLine()) != null && !line.isEmpty()) {
          // 只读掉请求头
        }
        String target = requestLine.split(" ")[1];
        String path = target.contains("?") ? target.substring(0, target.indexOf('?')) : target;
        hits.computeIfAbsent(path, k -> new AtomicInteger()).incrementAndGet();
        switch (modes.getOrDefault(path, Mode.OK)) {
          case DROP -> { }
          case BREAK -> {
            s.getOutputStream().write("HTTP/1.1 200 OK\r\n".getBytes(StandardCharsets.US_ASCII));
            s.getOutputStream().flush();
          }
          case HANG -> Thread.sleep(5_000);
          case REFUSE -> respond(s.getOutputStream(), "{\"retcode\":\"3 Invalid parameters\"}");
          case OK -> respond(s.getOutputStream(), "{\"retcode\":\"0 Done\",\"answer\":{}}");
        }
      } catch (IOException | InterruptedException e) {
        // 连接被对方关掉或测试结束
      }
    }

    private static void respond(OutputStream out, String body) throws IOException {
      byte[] b = body.getBytes(StandardCharsets.UTF_8);
      out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + b.length + "\r\nConnection: close\r\n\r\n")
          .getBytes(StandardCharsets.US_ASCII));
      out.write(b);
      out.flush();
    }

    @Override
    public void close() throws IOException {
      server.close();
      acceptor.interrupt();
    }
  }
}
