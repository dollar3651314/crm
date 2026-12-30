package app.crm.admin.auth;

import app.crm.common.guard.NonProductionOnly;
import app.crm.common.guard.ProductionGuard;
import app.crm.common.outbound.OutboundGate;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 调 mt5-sim 的 /sim/ 控制接口（crm-sim-console#1，后台"测试环境"页）：和 {@code crm topup-sim / demo-trade} 进容器调的是同一批接口
 * （/sim/topup、/sim/topup/deposit、/sim/topup/replay、/sim/topup/pause、/sim/demo/trade、PATCH /sim/deals/{deal}），
 * 只是从 crm-app 经 compose 内网直连 {@code crm.sim-mailbox.url}（非生产段写死 http://mt5-sim:8095；mt5-sim 不对外开端口，不经过宿主机）。
 * <p>连不上、超时 → {@link Reply#status} 为 -1（页面提示"连不上 MT5 模拟器"，不报 500）。演练模式（verify profile）不发，也当连不上。
 * <b>日志只写失败的种类（异常类名），不写参数和回的内容。</b>
 * 生产两道：类上的非生产 profile；{@link NonProductionOnly}（万一注册进生产，ProductionGuard 拒绝启动）。
 */
@Component
@Profile(ProductionGuard.NON_PROD)
@NonProductionOnly
class SimConsoleClient {
  private static final Logger log = LoggerFactory.getLogger(SimConsoleClient.class);
  static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
  /** 入金要等模拟器把回调发给 crm-app 再回（crm-app 入账），给宽一点 */
  static final Duration TIMEOUT = Duration.ofSeconds(20);

  /** 模拟器的回复：status = HTTP 状态码（-1 = 连不上 / 没发）；body = 回的 JSON（不是 JSON 时为空对象） */
  record Reply(int status, JsonNode body) {
    boolean reached() {
      return status > 0;
    }
  }

  private final JsonMapper json = JsonMapper.builder().build();
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
  private String url;
  private OutboundGate gate = OutboundGate.SEND;

  SimConsoleClient(@Value("${crm.sim-mailbox.url:http://mt5-sim:8095}") String url) {
    this.url = url == null ? "" : url.strip();
  }

  @Autowired(required = false)
  void setOutboundGate(OutboundGate gate) {
    if (gate != null) this.gate = gate;
  }

  /** 只给用例：指到本机起的假 mt5-sim（端口每次不同） */
  void urlForTests(String url) {
    this.url = url;
  }

  /** method = GET / POST / PATCH；body 为空发 GET 不带正文 */
  Reply call(String method, String path, Map<String, ?> body) {
    // 演练模式不连任何外部（mt5-sim 也不起）：当连不上
    if (gate.recordOnly()) return new Reply(-1, json.createObjectNode());
    if (url.isEmpty()) return new Reply(-1, json.createObjectNode());
    try {
      HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url + path)).timeout(TIMEOUT);
      if (body == null) b.method(method, HttpRequest.BodyPublishers.noBody());
      else b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body), StandardCharsets.UTF_8));
      HttpResponse<String> res = http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      JsonNode node;
      try {
        node = json.readTree(res.body() == null || res.body().isBlank() ? "{}" : res.body());
      } catch (RuntimeException e) {
        node = json.createObjectNode();
      }
      if (!node.isObject()) node = json.createObjectNode();
      return new Reply(res.statusCode(), node);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return new Reply(-1, json.createObjectNode());
    } catch (RuntimeException | java.io.IOException e) {
      log.warn("测试环境页：调不通 mt5-sim 的控制接口（{}）", e.getClass().getSimpleName());
      return new Reply(-1, json.createObjectNode());
    }
  }
}
