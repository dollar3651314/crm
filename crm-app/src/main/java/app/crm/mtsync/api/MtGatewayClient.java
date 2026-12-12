package app.crm.mtsync.api;

import app.crm.common.error.BizException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * crm-app 调 mt-gateway 的唯一出口（技术方案 4.1、4.2）。
 *
 * <p>硬规则：资金类（{@code trade/balance}、{@code user/add}、{@code user/update}）一次失败<b>绝不自动重试</b>；
 * 连不上按“可能没发出 / 也可能已执行”交给上层，由状态机走不明分支。日志只记命令、结果码，不记参数（里面有初始密码）。
 * 令牌只从 {@code GATEWAY_SERVICE_TOKEN} 读，不进仓库。
 */
@Component
public class MtGatewayClient {
  private static final Logger log = LoggerFactory.getLogger(MtGatewayClient.class);
  private static final List<String> FUND_COMMANDS = List.of("trade/balance", "user/add", "user/update");

  private final String baseUrl;
  private final String token;
  private final HttpClient http;
  private final Duration fundReadTimeout;
  private final JsonMapper json = JsonMapper.builder().build();

  public MtGatewayClient(@Value("${CRM_GATEWAY_URL:}") String baseUrl,
      @Value("${mt.gateway.token:${GATEWAY_SERVICE_TOKEN:}}") String token,
      @Value("${mt.gateway.connect-timeout:1s}") Duration connectTimeout,
      @Value("${mt.gateway.fund-read-timeout:15s}") Duration fundReadTimeout) {
    this.baseUrl = baseUrl == null ? "" : baseUrl.strip();
    this.token = token == null ? "" : token.strip();
    this.fundReadTimeout = fundReadTimeout;
    this.http = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
  }

  /** 调一条命令；params 原样转发。不重试。 */
  public GatewayResult call(String command, Map<String, ?> params) {
    if (baseUrl.isEmpty()) throw new BizException(503, "GATEWAY_URL_MISSING", "网关地址未配置");
    if (token.isEmpty()) throw new BizException(503, "GATEWAY_TOKEN_MISSING", "网关服务令牌未配置");
    if (command == null || !command.contains("/")) throw new BizException(400, "GATEWAY_COMMAND", "命令格式不对");
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("command", command);
    body.put("params", params == null ? Map.of() : params);
    int status;
    String text;
    try {
      HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/internal/mt5/call"))
          .header("Content-Type", "application/json")
          .header("X-Gateway-Token", token)
          .timeout(FUND_COMMANDS.contains(command) ? fundReadTimeout : Duration.ofSeconds(15))
          .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
          .build();
      HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
      status = res.statusCode();
      text = res.body();
    } catch (java.net.ConnectException | java.net.http.HttpConnectTimeoutException e) {
      // 连接没建立：当“没发出”交给上层（资金类不自动重发）
      throw new BizException(502, "GATEWAY_UNREACHABLE", "网关连不上：" + command);
    } catch (java.io.IOException | InterruptedException e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      throw new BizException(502, "GATEWAY_TRANSPORT", "网关调用失败：" + command);
    }
    if (status == 401) throw new BizException(401, "GATEWAY_TOKEN_BAD", "网关令牌不对");
    if (status == 503) throw new BizException(503, "GATEWAY_UNAVAILABLE", "网关未就绪");
    if (status == 400) throw new BizException(400, "GATEWAY_COMMAND", "命令被网关拒绝：" + command);
    if (status != 200) throw new BizException(502, "GATEWAY_BAD_STATUS", "网关 HTTP " + status);
    try {
      JsonNode r = json.readTree(text);
      String outcome = r.path("outcome").asString("UNKNOWN");
      GatewayResult result = new GatewayResult(outcome, r.path("retcode").asString(null), r.path("answer"),
          r.path("simulator").asBoolean(false), r.path("inferred").asBoolean(false));
      log.info("mt-gateway {} -> {} {}", command, outcome, result.retcode() == null ? "" : result.retcode());
      return result;
    } catch (tools.jackson.core.JacksonException e) {
      throw new BizException(502, "GATEWAY_BAD_JSON", "网关返回不是 JSON");
    }
  }

  /** 按单号在 MT5 余额成交里找备注完全相等的记录（4.2）；查询失败由上层安排下一轮，不抛假结论。 */
  @SuppressWarnings("unchecked")
  public List<Map<String, Object>> findDeals(long login, String remark, long fromEpoch, long toEpoch) {
    if (baseUrl.isEmpty() || token.isEmpty()) throw new BizException(503, "GATEWAY_UNAVAILABLE", "网关未配置");
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("login", login);
    body.put("remark", remark);
    body.put("from", fromEpoch);
    body.put("to", toEpoch);
    try {
      HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/internal/deals/find"))
          .header("Content-Type", "application/json")
          .header("X-Gateway-Token", token)
          .timeout(Duration.ofSeconds(30))
          .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
          .build();
      HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
      if (res.statusCode() == 502) throw new BizException(502, "GATEWAY_DEAL_QUERY", "查成交失败，下一轮再查");
      if (res.statusCode() != 200) throw new BizException(502, "GATEWAY_BAD_STATUS", "查成交 HTTP " + res.statusCode());
      JsonNode found = json.readTree(res.body()).path("found");
      List<Map<String, Object>> out = new ArrayList<>();
      if (found.isArray()) for (JsonNode d : found) out.add(json.convertValue(d, Map.class));
      return out;
    } catch (java.io.IOException | InterruptedException e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      throw new BizException(502, "GATEWAY_DEAL_QUERY", "查成交网络失败，下一轮再查");
    }
  }
}
