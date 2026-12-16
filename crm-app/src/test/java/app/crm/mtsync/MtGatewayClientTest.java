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
    String command = req.path("command").asString("");
    String outcome = forcedOutcome != null ? forcedOutcome
        : command.equals("trade/refused") ? "REFUSED" : "DONE";
    String retcode = "trade/refused".equals(command) ? "13 Invalid account" : "0 Done";
    String payload = "{\"outcome\":\"" + outcome + "\",\"retcode\":\"" + retcode + "\",\"answer\":{},\"simulator\":true}";
    if (ex.getRequestURI().getPath().equals("/internal/deals/find")) {
      payload = "{\"found\":[{\"ticket\":101,\"comment\":\"CRM#W2M-001\",\"profit\":10.5},"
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
}
