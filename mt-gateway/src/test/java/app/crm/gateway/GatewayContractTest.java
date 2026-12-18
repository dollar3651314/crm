package app.crm.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import app.crm.mt5sim.Mt5SimApplication;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

/**
 * 第 2 批 B2-1：网关的结果判定、会话、限速、超时、按单号找、服务令牌。
 *
 * <p>用真的 mt5-sim（同一个 JVM）造错误码和故障；每条用例都断言"判定是什么"，不只断言抛没抛。
 */
class GatewayContractTest {
  static ConfigurableApplicationContext sim;
  static String simUrl;
  static final JsonMapper JSON = JsonMapper.builder().build();
  static final HttpClient HTTP = HttpClient.newHttpClient();

  @BeforeAll
  static void startSim() {
    sim = new SpringApplicationBuilder(Mt5SimApplication.class).profiles("test").properties(
        "server.port=0", "server.address=127.0.0.1", "mt5-sim.first-login=100001", "mt5-sim.time-rule=NY_PLUS_7",
        "mt5-sim.groups[0]=real\\standard", "mt5-sim.control-enabled=true", "mt5-sim.callback-hosts[0]=127.0.0.1", "mt5-sim.webhook-timeout-ms=1000", "mt5-sim.contract-sizes.EURUSD=100000",
        "spring.main.banner-mode=off").run("--server.port=0");
    simUrl = "http://127.0.0.1:" + ((WebServerApplicationContext) sim).getWebServer().getPort();
  }

  @AfterAll
  static void stopSim() {
    sim.close();
  }

  @BeforeEach
  void clearFaults() throws Exception {
    HTTP.send(HttpRequest.newBuilder(URI.create(simUrl + "/sim/faults")).DELETE().build(), HttpResponse.BodyHandlers.discarding());
  }

  static GatewayProperties props(String url) {
    return new GatewayProperties(url, "", "", Duration.ofSeconds(5),
        List.of("auth/start", "auth/answer", "test/access", "time/server", "trade/balance", "user/add", "user/get", "deal/get_page"));
  }

  static GatewayLimits limits(Duration fundRead) {
    return new GatewayLimits(4, 100, Duration.ofSeconds(2), fundRead, Duration.ofSeconds(3), Duration.ofSeconds(5), Duration.ofSeconds(60));
  }

  static Mt5Client client() {
    return new Mt5Client(props(simUrl), limits(Duration.ofSeconds(5)), false);
  }

  static void fault(String path, String mode, String retcode, int times) throws Exception {
    String body = "{\"path\":\"" + path + "\",\"mode\":\"" + mode + "\",\"retcode\":\"" + retcode + "\",\"times\":" + times + "}";
    HTTP.send(HttpRequest.newBuilder(URI.create(simUrl + "/sim/faults")).header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.discarding());
  }

  @Test
  @DisplayName("AC-03-53 a AC-15-54 a 错误码白名单：3/13/10019 算确定没执行，其它非 0 码算不明；查询类非 0 算失败")
  void refusalWhitelist() throws Exception {
    var c = client();
    for (String code : List.of("3 Invalid params", "13 Invalid account", "10019 No money")) {
      fault("/api/trade/balance", "retcode", code, 1);
      assertThat(c.execute("trade/balance", Map.of("login", 100001, "amount", 1)).outcome())
          .as(code).isEqualTo(Outcomes.Outcome.REFUSED);
    }
    fault("/api/trade/balance", "retcode", "100 General error", 1);
    assertThat(c.execute("trade/balance", Map.of("login", 100001)).outcome()).isEqualTo(Outcomes.Outcome.UNKNOWN);

    fault("/api/time/server", "retcode", "100 General error", 1);
    assertThat(c.execute("time/server", Map.of()).outcome()).isEqualTo(Outcomes.Outcome.FAILED);
  }

  @Test
  @DisplayName("资金类会话失效：不重放，直接不明；下一次查询会重新握手")
  void fundSessionLostNoReplay() throws Exception {
    var c = client();
    assertThat(c.execute("time/server", Map.of()).outcome()).isEqualTo(Outcomes.Outcome.DONE);
    fault("/api/trade/balance", "unauthorized", "8 Not authorized", 1);
    assertThat(c.execute("trade/balance", Map.of("login", 100001, "amount", 1)).outcome()).isEqualTo(Outcomes.Outcome.UNKNOWN);
    assertThat(c.sessionReady()).isFalse();
    assertThat(c.execute("time/server", Map.of()).outcome()).isEqualTo(Outcomes.Outcome.DONE);
    assertThat(c.sessionReady()).isTrue();
  }

  @Test
  @DisplayName("AC-03-06 会话探活：刚启动没握手也探，探通算连上；连不上标成断开（/internal/status 据此回 connected）")
  void probeHandshakesAndMarksLost() {
    var c = client();
    assertThat(c.sessionReady()).isFalse();
    new SessionProbe(c).probe();
    assertThat(c.sessionReady()).isTrue();

    var down = new Mt5Client(props("http://127.0.0.1:1"), limits(Duration.ofSeconds(5)), false);
    new SessionProbe(down).probe();
    assertThat(down.sessionReady()).isFalse();
  }

  @Test
  @DisplayName("查询类会话失效：重新握手后查一次成功")
  void queryRetriesAfterHandshake() throws Exception {
    var c = client();
    assertThat(c.execute("time/server", Map.of()).outcome()).isEqualTo(Outcomes.Outcome.DONE);
    fault("/api/time/server", "session_expired", "8 Session expired", 1);
    assertThat(c.execute("time/server", Map.of()).outcome()).isEqualTo(Outcomes.Outcome.DONE);
  }

  @Test
  @DisplayName("连不上：连接没建立算确定没发出；读超时算不明")
  void connectVsTimeout() {
    var dead = new Mt5Client(new GatewayProperties("http://127.0.0.1:1", "", "", Duration.ofMillis(300),
        List.of("trade/balance")), limits(Duration.ofMillis(300)), false);
    assertThat(dead.execute("trade/balance", Map.of("login", 1)).outcome()).isEqualTo(Outcomes.Outcome.REFUSED);
  }

  @Test
  @DisplayName("读超时映射：请求超时算不明、连接失败算确定没发出（不靠网络抖动）")
  void timeoutMapping() {
    assertThat(Outcomes.judge("trade/balance", null, true, false)).isEqualTo(Outcomes.Outcome.UNKNOWN);
    assertThat(Outcomes.judge("time/server", null, true, false)).isEqualTo(Outcomes.Outcome.FAILED);
    assertThat(Outcomes.connectFailed(new java.net.http.HttpTimeoutException("request timed out"))).isFalse();
    assertThat(Outcomes.connectFailed(new java.net.ConnectException("refused"))).isTrue();
  }

  @Test
  @DisplayName("限速：并发上限 2 时最多 2 个同时在跑；每秒上限刚好 2 次，第 3 次等到下一秒")
  void rateLimitBoundaries() throws Exception {
    var limiter = new RateLimiter(2, 2);
    AtomicInteger active = new AtomicInteger();
    AtomicInteger max = new AtomicInteger();
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(6);
    List<Future<?>> fs = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      fs.add(pool.submit(() -> {
        start.await();
        limiter.acquire(RateLimiter.Kind.SYNC);
        try {
          int n = active.incrementAndGet();
          max.accumulateAndGet(n, Math::max);
          Thread.sleep(80);
          active.decrementAndGet();
        } finally {
          limiter.release();
        }
        return null;
      }));
    }
    start.countDown();
    for (Future<?> f : fs) f.get();
    pool.shutdown();
    assertThat(max.get()).isLessThanOrEqualTo(2);

    // 每秒 2 次：前两次立即，第三次要等窗口
    var solo = new RateLimiter(4, 2);
    long t0 = System.nanoTime();
    solo.acquire(RateLimiter.Kind.SYNC);
    solo.release();
    solo.acquire(RateLimiter.Kind.SYNC);
    solo.release();
    solo.acquire(RateLimiter.Kind.SYNC);
    long waitedMs = (System.nanoTime() - t0) / 1_000_000;
    solo.release();
    assertThat(waitedMs).as("第 3 次应等到下一秒").isGreaterThanOrEqualTo(900);
  }

  @Test
  @DisplayName("按单号找：备注完全相等才返回；两条同备注都返回，交给 crm-app 转人工")
  void findByRemark() throws Exception {
    var c = client();
    var simBean = sim.getBean(app.crm.mt5sim.Mt5Sim.class);
    simBean.userAdd(700001L, "real\\standard", 100, "Deal Finder", "df@example.invalid", "Main1234", "Inv12345", null);
    simBean.balance(700001, app.crm.mt5sim.Model.DEAL_BALANCE, 10.5, "CRM#W2M-261209-000001", false, "manager");
    simBean.balance(700001, app.crm.mt5sim.Model.DEAL_BALANCE, 10.5, "CRM#W2M-261209-000001", false, "manager");
    simBean.balance(700001, app.crm.mt5sim.Model.DEAL_BALANCE, 10.5, "CRM#OTHER", false, "manager");

    assertThat(simBean.deals(700001L, 0, Long.MAX_VALUE)).as("sim 里应有三条 deal").hasSize(3);
    var raw = c.execute("deal/get_page", Map.of("login", 700001, "from", 0, "to", Long.MAX_VALUE, "offset", 0, "total", 1000));
    assertThat(raw.done()).as("deal/get_page " + raw.retcode()).isTrue();
    assertThat(raw.answer()).as("answer").isNotNull();
    assertThat(raw.answer().size()).as("answer size").isEqualTo(3);
    var finder = new DealFinder(c);
    var found = finder.byRemark(700001, "CRM#W2M-261209-000001", DealFinder.now() - 172800, DealFinder.now() + 172800);
    assertThat(found).hasSize(2);
    assertThat(found).allMatch(f -> f.comment().equals("CRM#W2M-261209-000001"));
    assertThat(finder.byRemark(700001, "CRM#NOPE", DealFinder.now() - 172800, DealFinder.now() + 172800)).isEmpty();
  }

  @Test
  @DisplayName("B3-6 账号互转两段走真 mt5-sim：A −100、B +100，两边按备注都查得到余额成交")
  void accountTransferTwoLegsRealSim() {
    var simBean = sim.getBean(app.crm.mt5sim.Mt5Sim.class);
    long a = 700301L, b = 700302L;
    simBean.userAdd(a, "real\\standard", 100, "A2A A", "a2a-a@example.invalid", "Main1234", "Inv12345", null);
    simBean.userAdd(b, "real\\standard", 100, "A2A B", "a2a-b@example.invalid", "Main1234", "Inv12345", null);
    simBean.balance(a, app.crm.mt5sim.Model.DEAL_BALANCE, 500.0, "CRM#OPEN", false, "manager");
    var c = client();
    String firstRemark = "CRM#TRF-261218-000101";
    String secondRemark = "CRM#TRF-261218-000102";
    var first = c.execute("trade/balance", Map.of("login", a, "type", 2, "balance", "-100.00", "comment", firstRemark));
    var second = c.execute("trade/balance", Map.of("login", b, "type", 2, "balance", "100.00", "comment", secondRemark));
    assertThat(first.done()).as("A 转出 " + first.retcode()).isTrue();
    assertThat(second.done()).as("B 转入 " + second.retcode()).isTrue();
    assertThat(simBean.deals(a, 0, Long.MAX_VALUE)).as("A：开户 + 转出两笔").hasSize(2);
    assertThat(simBean.deals(b, 0, Long.MAX_VALUE)).as("B：转入一笔").hasSize(1);
    var finder = new DealFinder(c);
    assertThat(finder.byRemark(a, firstRemark, DealFinder.now() - 172800, DealFinder.now() + 172800)).hasSize(1);
    assertThat(finder.byRemark(b, secondRemark, DealFinder.now() - 172800, DealFinder.now() + 172800)).hasSize(1);
  }

  /** 服务器时间秒数，按 NY_PLUS_7（纽约 + 7 小时；和 crm-app {@code ServerTime.toMt5Seconds} 同一规则，技术方案 10.3） */
  static long serverSeconds(java.time.Instant utc) {
    return utc.getEpochSecond() + java.time.ZoneId.of("America/New_York").getRules().getOffset(utc).getTotalSeconds() + 7 * 3600;
  }

  @Test
  @SuppressWarnings("unchecked")
  @DisplayName("B3-5 登记：模拟器时区非 0（冬令 +2、夏令 +3），按 [现在 − 10 分钟, 现在] 换成服务器时间秒去找，能找到刚发的余额 deal；照旧传 UTC 秒找不到")
  void findByRemarkServerTimeWindow() throws Exception {
    var simBean = sim.getBean(app.crm.mt5sim.Mt5Sim.class);
    var clock = sim.getBean(app.crm.mt5sim.ServerClock.class);
    var c = client();
    var ctl = new GatewayController(c, new DealFinder(c), "s3cret");
    long login = 700101;
    try {
      for (String at : List.of("2026-12-17T08:00:00Z", "2026-07-01T08:00:00Z")) {
        java.time.Instant now = java.time.Instant.parse(at);
        clock.fixAt(now);
        simBean.userAdd(login, "real\\standard", 100, "Window " + at, "w" + login + "@example.invalid", "Main1234", "Inv12345", null);
        String remark = "CRM#W2M-" + (at.startsWith("2026-12") ? "261217" : "260701") + "-000001";
        // 真接口：/api/trade/balance，参数名 balance（不是 amount），type 2 = 余额
        var sent = c.execute("trade/balance", Map.of("login", login, "type", 2, "balance", "100.00", "comment", remark));
        assertThat(sent.done()).as("trade/balance " + sent.retcode()).isTrue();
        int offsetHours = (int) ((serverSeconds(now) - now.getEpochSecond()) / 3600);
        assertThat(offsetHours).as(at + " 的服务器时区偏移").isEqualTo(at.startsWith("2026-12") ? 2 : 3);

        java.time.Instant from = now.minus(java.time.Duration.ofMinutes(10));
        Map<String, Object> ok = ctl.find("s3cret", Map.of("login", login, "remark", remark, "from", serverSeconds(from), "to", serverSeconds(now)));
        var found = (List<Map<String, Object>>) ok.get("found");
        assertThat(found).as(at + "：按服务器时间秒的窗口找到刚发的那笔").hasSize(1);
        assertThat(found.get(0)).containsEntry("comment", remark).containsEntry("profit", 100.0).containsEntry("action", "2")
            .containsEntry("time", serverSeconds(now));

        Map<String, Object> utc = ctl.find("s3cret", Map.of("login", login, "remark", remark, "from", from.getEpochSecond(), "to", now.getEpochSecond()));
        assertThat((List<?>) utc.get("found")).as(at + "：照旧传 UTC 秒，窗口比成交早 " + offsetHours + " 小时，找不到（这就是要修的问题）").isEmpty();
        login++;
      }
    } finally {
      clock.useSystem();
    }
  }

  static void balance(long login, double amount, String comment) throws Exception {
    String body = "{\"login\":" + login + ",\"amount\":" + amount + ",\"comment\":\"" + comment + "\"}";
    HTTP.send(HttpRequest.newBuilder(URI.create(simUrl + "/sim/admin/balance")).header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.discarding());
  }

  @Test
  @DisplayName("服务令牌：没配 503、配了但不对 401、对了 200")
  void serviceToken() throws Exception {
    var c = client();
    var noToken = new GatewayController(c, new DealFinder(c), "");
    assertThat(code(() -> noToken.call(null, Map.of("command", "time/server")))).isEqualTo(503);

    var withToken = new GatewayController(c, new DealFinder(c), "s3cret");
    assertThat(code(() -> withToken.call("bad", Map.of("command", "time/server")))).isEqualTo(401);
    var ok = withToken.call("s3cret", Map.of("command", "time/server"));
    assertThat(ok.get("outcome")).isEqualTo("DONE");
    assertThat(withToken.status("s3cret")).containsKey("connected");
  }

  static int code(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
    try {
      call.call();
      return 200;
    } catch (org.springframework.web.server.ResponseStatusException e) {
      return e.getStatusCode().value();
    } catch (Throwable t) {
      throw new AssertionError(t);
    }
  }
}
