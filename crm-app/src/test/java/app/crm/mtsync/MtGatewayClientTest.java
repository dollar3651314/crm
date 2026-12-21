package app.crm.mtsync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.error.BizException;
import app.crm.mtsync.api.GatewayResult;
import app.crm.mtsync.api.MtGatewayClient;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * crm-app 网关客户端：只透传判定、资金类不重试、令牌缺失先报错、连不上抛不可达（技术方案 4.1、4.2）。
 * 用 JDK 内置 HttpServer 模拟网关响应，不依赖网络与真实 MT5。
 */
class MtGatewayClientTest {
  private final JsonMapper json = JsonMapper.builder().build();
  private HttpServer server;
  private int port;
  private final AtomicInteger calls = new AtomicInteger();
  private int responseStatus = 200;
  private String forcedOutcome;
  /** 最近一次请求的路径和正文（B3-5 登记：核对发给网关的参数） */
  private volatile String lastPath;
  private volatile JsonNode lastBody;
  /** 最近一次请求的来源头（#94 审查第 1 条） */
  private volatile String lastOrigin;
  /** B6-6：deals/find 换成这个回包（空 = 默认两笔） */
  private volatile String findPayload;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    port = server.getAddress().getPort();
    server.createContext("/", this::handle);
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private void handle(HttpExchange ex) throws IOException {
    calls.incrementAndGet();
    byte[] body = ex.getRequestBody().readAllBytes();
    JsonNode req = body.length == 0 ? json.createObjectNode() : json.readTree(body);
    lastPath = ex.getRequestURI().getPath();
    lastBody = req;
    lastOrigin = ex.getRequestHeaders().getFirst("X-Crm-Origin");
    String command = req.path("command").asString("");
    String outcome = forcedOutcome != null ? forcedOutcome
        : command.equals("trade/refused") ? "REFUSED" : "DONE";
    String retcode = "trade/refused".equals(command) ? "13 Invalid account" : "0 Done";
    String answer = switch (command) {
      case "trade/balance" -> "{\"ticket\":9001}";
      case "user/account/get" -> "{\"Login\":5100231,\"Balance\":500,\"Credit\":0,\"Profit\":0,\"Equity\":500,\"Margin\":200,\"MarginFree\":300,\"MarginLeverage\":100}";
      default -> "{}";
    };
    String payload = "{\"outcome\":\"" + outcome + "\",\"retcode\":\"" + retcode + "\",\"answer\":" + answer + ",\"simulator\":true}";
    if (ex.getRequestURI().getPath().equals("/internal/deals/find")) {
      payload = findPayload != null ? findPayload : "{\"found\":[{\"ticket\":101,\"comment\":\"CRM#W2M-001\",\"profit\":10.5},"
          + "{\"ticket\":102,\"comment\":\"CRM#W2M-001\",\"profit\":10.5}]}";
    }
    ex.getResponseHeaders().set("Content-Type", "application/json");
    ex.sendResponseHeaders(responseStatus, payload.getBytes(StandardCharsets.UTF_8).length);
    try (OutputStream o = ex.getResponseBody()) {
      o.write(payload.getBytes(StandardCharsets.UTF_8));
    }
  }

  private MtGatewayClient client(String token) {
    return new MtGatewayClient("http://127.0.0.1:" + port, token, Duration.ofSeconds(2), Duration.ofSeconds(2));
  }

  @Test
  @DisplayName("成功：DONE 透传")
  void done() {
    GatewayResult r = client("tok").call("time/server", Map.of());
    assertThat(r.done()).isTrue();
    assertThat(r.simulator()).isTrue();
  }

  @Test
  @DisplayName("来源标记：定时任务线程（CallOrigin.asJob 包着）调网关带 X-Crm-Origin: job，请求线程不带")
  void originHeader() {
    client("tok").call("deal/get_batch", Map.of());
    assertThat(lastOrigin).isNull();
    app.crm.common.trace.CallOrigin.asJob(() -> client("tok").call("deal/get_batch", Map.of())).run();
    assertThat(lastOrigin).isEqualTo("job");
    assertThat(app.crm.common.trace.CallOrigin.current()).as("跑完恢复").isNull();
    client("tok").call("deal/get_batch", Map.of());
    assertThat(lastOrigin).isNull();
  }

  @Test
  @DisplayName("明确拒绝：REFUSED 透传，上层据此作废，不当失败重发")
  void refused() {
    GatewayResult r = client("tok").call("trade/refused", Map.of("login", 1));
    assertThat(r.refused()).isTrue();
    assertThat(r.retcode()).startsWith("13");
  }

  @Test
  @DisplayName("没配令牌：不发请求，直接 503")
  void tokenMissing() {
    MtGatewayClient c = new MtGatewayClient("http://127.0.0.1:" + port, "", Duration.ofSeconds(2), Duration.ofSeconds(2));
    assertThatThrownBy(() -> c.call("time/server", Map.of()))
        .isInstanceOf(BizException.class).extracting("code").isEqualTo("GATEWAY_TOKEN_MISSING");
    assertThat(calls.get()).isZero();
  }

  @Test
  @DisplayName("网关 401：令牌不对；503：网关未就绪，都只调一次（资金类不重试）")
  void statusErrorsNoRetry() {
    responseStatus = 401;
    assertThatThrownBy(() -> client("bad").call("trade/balance", Map.of())).satisfies(e -> {
      BizException b = (BizException) e;
      assertThat(b.code()).isEqualTo("GATEWAY_TOKEN_BAD");
    });
    responseStatus = 503;
    assertThatThrownBy(() -> client("tok").call("trade/balance", Map.of())).satisfies(e -> {
      BizException b = (BizException) e;
      assertThat(b.code()).isEqualTo("GATEWAY_UNAVAILABLE");
    });
    assertThat(calls.get()).isEqualTo(2);
  }

  @Test
  @DisplayName("连不上：抛 GATEWAY_UNREACHABLE，由上层按不明/未发处理，客户端不重连")
  void unreachable() {
    server.stop(0);
    MtGatewayClient c = new MtGatewayClient("http://127.0.0.1:" + port, "tok", Duration.ofMillis(300), Duration.ofSeconds(2));
    assertThatThrownBy(() -> c.call("trade/balance", Map.of())).isInstanceOf(BizException.class)
        .extracting("code").isEqualTo("GATEWAY_UNREACHABLE");
  }

  @Test
  @DisplayName("按单号查成交：两条同备注都返回，交给上层转人工")
  void findDeals() {
    List<Map<String, Object>> found = client("tok").findDeals(700001L, "CRM#W2M-001", 1_765_000_000L, 1_765_100_000L);
    assertThat(found).hasSize(2);
    assertThat(found).allMatch(d -> "CRM#W2M-001".equals(d.get("comment")));
  }

  @Test
  @DisplayName("B3-5 登记：按单号找给 UTC 时刻，发给网关的 from / to 是服务器时间秒（冬令 +2 小时、夏令 +3 小时）")
  void findBalanceDealsSendsServerSeconds() {
    java.time.Instant now = java.time.Instant.parse("2026-12-17T08:00:00Z");
    List<Map<String, Object>> found = client("tok").findBalanceDeals(700001L, "CRM#W2M-001", now.minusSeconds(600), now);
    assertThat(found).hasSize(2);
    assertThat(lastPath).isEqualTo("/internal/deals/find");
    assertThat(lastBody.path("from").asLong()).isEqualTo(now.minusSeconds(600).getEpochSecond() + 2 * 3600);
    assertThat(lastBody.path("to").asLong()).isEqualTo(now.getEpochSecond() + 2 * 3600);
    assertThat(lastBody.path("remark").asString()).isEqualTo("CRM#W2M-001");

    java.time.Instant summer = java.time.Instant.parse("2026-07-01T08:00:00Z");
    client("tok").findBalanceDeals(700001L, "CRM#W2M-001", summer.minusSeconds(600), summer);
    assertThat(lastBody.path("to").asLong()).isEqualTo(summer.getEpochSecond() + 3 * 3600);
    assertThatThrownBy(() -> client("tok").findBalanceDeals(700001L, "CRM#W2M-001", now, now.minusSeconds(1)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  @DisplayName("B6-6（#120 审查 🟡3）：查成交回包没有 found 列表（缺字段 / 不是列表）→ 抛查询失败，不当没找到；空列表才是没找到")
  void findWithoutFoundListFails() {
    java.time.Instant now = java.time.Instant.parse("2026-12-17T08:00:00Z");
    findPayload = "{}";
    assertThatThrownBy(() -> client("tok").findBalanceDeals(700001L, "CRM#W2M-001", now.minusSeconds(600), now))
        .isInstanceOf(app.crm.common.error.BizException.class).hasMessageContaining("没有 found");
    findPayload = "{\"found\":{\"ticket\":1}}";
    assertThatThrownBy(() -> client("tok").findBalanceDeals(700001L, "CRM#W2M-001", now.minusSeconds(600), now))
        .isInstanceOf(app.crm.common.error.BizException.class);
    findPayload = "{\"found\":[]}";
    assertThat(client("tok").findBalanceDeals(700001L, "CRM#W2M-001", now.minusSeconds(600), now)).isEmpty();
  }

  @Test
  @DisplayName("B3-5 登记：余额操作参数名照 mt5-sim（balance 不是 amount、type 2、check_margin 只在要时带），成交号从 answer.ticket 取")
  void tradeBalanceParams() {
    GatewayResult in = client("tok").tradeBalance(5100231L, new java.math.BigDecimal("100.00"), "CRM#W2M-261217-000001", false);
    assertThat(in.done()).isTrue();
    assertThat(MtGatewayClient.ticketOf(in)).isEqualTo("9001");
    JsonNode p = lastBody.path("params");
    assertThat(lastBody.path("command").asString()).isEqualTo("trade/balance");
    assertThat(p.path("login").asLong()).isEqualTo(5100231L);
    assertThat(p.path("type").asInt()).isEqualTo(2);
    assertThat(p.path("balance").asString()).isEqualTo("100.00");
    assertThat(p.has("amount")).as("参数名是 balance，不是 amount").isFalse();
    assertThat(p.path("comment").asString()).isEqualTo("CRM#W2M-261217-000001");
    assertThat(p.has("check_margin")).as("钱包 → MT5 不带 check_margin").isFalse();

    client("tok").tradeBalance(5100231L, new java.math.BigDecimal("-200.00"), "CRM#M2W-261217-000001", true);
    assertThat(lastBody.path("params").path("balance").asString()).isEqualTo("-200.00");
    assertThat(lastBody.path("params").path("check_margin").asInt()).as("MT5 → 钱包带 check_margin = 1").isEqualTo(1);

    int before = calls.get();
    assertThatThrownBy(() -> client("tok").tradeBalance(5100231L, new java.math.BigDecimal("0.00"), "CRM#X", false))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> client("tok").tradeBalance(5100231L, new java.math.BigDecimal("1.001"), "CRM#X", false))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> client("tok").tradeBalance(5100231L, java.math.BigDecimal.ONE, "C".repeat(32), false))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(calls.get()).as("参数不对：不发请求").isEqualTo(before);
  }

  @Test
  @DisplayName("B3-5 登记：余额操作三态——网关回不明 / 读超时 / 5xx 一律 UNKNOWN（只查不重发），没到 MT5 的（连不上、401、503）才算 REFUSED，都只调一次")
  void tradeBalanceOutcomes() {
    forcedOutcome = "UNKNOWN";
    assertThat(client("tok").tradeBalance(1L, java.math.BigDecimal.TEN, "CRM#A", false).unknown()).isTrue();
    forcedOutcome = "FAILED";
    assertThat(client("tok").tradeBalance(1L, java.math.BigDecimal.TEN, "CRM#A", false).unknown()).as("资金类不该有 FAILED，按不明").isTrue();
    forcedOutcome = null;
    responseStatus = 500;
    GatewayResult r500 = client("tok").tradeBalance(1L, java.math.BigDecimal.TEN, "CRM#A", false);
    assertThat(r500.unknown()).isTrue();
    assertThat(r500.retcode()).isEqualTo("GATEWAY_BAD_STATUS");
    responseStatus = 401;
    assertThat(client("tok").tradeBalance(1L, java.math.BigDecimal.TEN, "CRM#A", false).refused()).isTrue();
    responseStatus = 503;
    assertThat(client("tok").tradeBalance(1L, java.math.BigDecimal.TEN, "CRM#A", false).refused()).isTrue();
    assertThat(calls.get()).as("每次只调一次，不重试").isEqualTo(5);
    // 读超时：网关收到了、迟迟不回 → 不明
    server.removeContext("/");
    server.createContext("/", ex -> {
      calls.incrementAndGet();
      try {
        Thread.sleep(1500);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      ex.close();
    });
    MtGatewayClient slow = new MtGatewayClient("http://127.0.0.1:" + port, "tok", Duration.ofSeconds(1), Duration.ofMillis(300));
    assertThat(slow.tradeBalance(1L, java.math.BigDecimal.TEN, "CRM#A", false).unknown()).isTrue();
    assertThat(calls.get()).isEqualTo(6);
    server.stop(0);
    MtGatewayClient down = new MtGatewayClient("http://127.0.0.1:" + port, "tok", Duration.ofMillis(300), Duration.ofSeconds(2));
    GatewayResult notSent = down.tradeBalance(1L, java.math.BigDecimal.TEN, "CRM#A", false);
    assertThat(notSent.refused()).as("连接没建立 = 确定没发出").isTrue();
    assertThat(notSent.retcode()).isEqualTo("GATEWAY_UNREACHABLE");
  }

  @Test
  @DisplayName("B3-5 登记：实时账号资金（user/account/get）取 Balance、MarginFree；查不到抛 502，不拿旧快照顶替")
  void liveAccount() {
    MtGatewayClient.LiveAccount a = client("tok").liveAccount(5100231L);
    assertThat(lastBody.path("command").asString()).isEqualTo("user/account/get");
    assertThat(a.balance()).isEqualByComparingTo("500.00");
    assertThat(a.marginFree()).isEqualByComparingTo("300.00");
    assertThat(a.balance().min(a.marginFree())).as("AC-06-04 的最多可转（在途为 0）").isEqualByComparingTo("300.00");
    forcedOutcome = "FAILED";
    assertThatThrownBy(() -> client("tok").liveAccount(5100231L)).isInstanceOf(BizException.class)
        .extracting("code").isEqualTo("GATEWAY_ACCOUNT_QUERY");
  }
}
