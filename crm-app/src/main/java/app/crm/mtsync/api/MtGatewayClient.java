package app.crm.mtsync.api;

import app.crm.common.error.BizException;
import app.crm.common.trace.CallOrigin;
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
  /** 第 7 批 B7-6：演练模式（verify profile）只记录、不发出；平时照常发 */
  private app.crm.common.outbound.OutboundGate gate = app.crm.common.outbound.OutboundGate.SEND;

  public MtGatewayClient(@Value("${CRM_GATEWAY_URL:}") String baseUrl,
      @Value("${mt.gateway.token:${GATEWAY_SERVICE_TOKEN:}}") String token,
      @Value("${mt.gateway.connect-timeout:1s}") Duration connectTimeout,
      @Value("${mt.gateway.fund-read-timeout:15s}") Duration fundReadTimeout) {
    this.baseUrl = baseUrl == null ? "" : baseUrl.strip();
    this.token = token == null ? "" : token.strip();
    this.fundReadTimeout = fundReadTimeout;
    this.http = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
  }

  /** 演练模式（verify profile）才有这个 Bean；没有时照常发 */
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setOutboundGate(app.crm.common.outbound.OutboundGate gate) {
    if (gate != null) this.gate = gate;
  }

  /** 调一条命令；params 原样转发。不重试。 */
  public GatewayResult call(String command, Map<String, ?> params) {
    // B7-6：第一句先问闸门；只记录时按"连不上、没发出"抛（资金类上层不自动重发）
    if (gate.recordOnly()) {
      gate.record(app.crm.common.outbound.OutboundGate.Channel.MT5_GATEWAY, "POST", "/internal/mt5/call", command);
      throw new BizException(502, "GATEWAY_UNREACHABLE", "演练模式只记录、不发出：" + command);
    }
    if (baseUrl.isEmpty()) throw new BizException(503, "GATEWAY_URL_MISSING", "网关地址未配置");
    if (token.isEmpty()) throw new BizException(503, "GATEWAY_TOKEN_MISSING", "网关服务令牌未配置");
    if (command == null || !command.contains("/")) throw new BizException(400, "GATEWAY_COMMAND", "命令格式不对");
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("command", command);
    body.put("params", params == null ? Map.of() : params);
    int status;
    String text;
    try {
      HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + "/internal/mt5/call"))
          .header("Content-Type", "application/json")
          .header("X-Gateway-Token", token)
          .timeout(FUND_COMMANDS.contains(command) ? fundReadTimeout : Duration.ofSeconds(15))
          .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
      // 定时任务发起的调用带来源标记（#94 审查第 1 条；网关转给 MT5，模拟器分开计推断标记）
      if (CallOrigin.JOB.equals(CallOrigin.current())) b.header(CallOrigin.HEADER, CallOrigin.JOB);
      HttpRequest req = b.build();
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

  /** 网关状态缓存多久（毫秒）：门户每次读交易账号页都看一眼，不让每个请求都去问网关 */
  static final long STATUS_CACHE_MS = 10_000;
  private volatile long statusAt = Long.MIN_VALUE;
  private volatile boolean statusOk;

  /**
   * 网关和 MT5 现在连得上吗（R-03-03、AC-03-06：连接断开时门户显示"开户暂停中"、不建单）：问 mt-gateway 的 {@code /internal/status}，
   * 回 200 且 {@code connected=true} 才算连上；网关没配、连不上、超时（2 秒）、令牌不对、回别的都算断开。结果缓存 {@link #STATUS_CACHE_MS}。
   * 网关每 60 秒探一次 MT5（断开时也重新握手），所以 MT5 断开后最多约 70 秒这里才变成断开，恢复同样。
   */
  public boolean connected() {
    long now = System.nanoTime() / 1_000_000;
    if (statusAt != Long.MIN_VALUE && now - statusAt < STATUS_CACHE_MS) return statusOk;
    boolean ok = false;
    if (gate.recordOnly()) {
      // B7-6 演练模式：不问网关，按断开（只在状态变化时记一笔，见下面的缓存）
      if (statusAt == Long.MIN_VALUE) gate.record(app.crm.common.outbound.OutboundGate.Channel.MT5_GATEWAY, "GET", "/internal/status", "");
    } else if (!baseUrl.isEmpty() && !token.isEmpty()) {
      try {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/internal/status")).header("X-Gateway-Token", token)
            .timeout(Duration.ofSeconds(2)).GET().build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
        ok = res.statusCode() == 200 && json.readTree(res.body()).path("connected").asBoolean(false);
      } catch (java.io.IOException | tools.jackson.core.JacksonException e) {
        ok = false;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        ok = false;
      }
    }
    // 只在变化时记一行（断开期间每 10 秒问一次，不刷日志）
    if (statusAt == Long.MIN_VALUE ? !ok : ok != statusOk) {
      if (ok) log.info("mt-gateway 状态：MT5 已连上");
      else log.warn("mt-gateway 状态：MT5 连接断开（或网关不通），门户显示暂停开户");
    }
    statusOk = ok;
    statusAt = now;
    return ok;
  }

  /** 网关地址和服务令牌都配了（没配时 {@link #connected} 一定是 false，运行监控不把"没配"当成断开，B6-7） */
  public boolean configured() {
    return !baseUrl.isEmpty() && !token.isEmpty();
  }

  /** 测试用：忘掉缓存的网关状态，下一次 {@link #connected} 重新问 */
  public void forgetStatus() {
    statusAt = Long.MIN_VALUE;
  }

  /**
   * 余额操作（技术方案 4.2、5.4；第 3 批 B3-5 派工前我方登记）：{@code trade/balance}，参数名照 mt5-sim {@code WebApiController.balance}
   * 和 agents 仓库《接口清单》第 7 行：{@code login}、{@code type = 2}（余额）、{@code balance}（正数入、负数出；<b>参数名是 balance 不是 amount</b>）、
   * {@code comment}（{@code CRM#单号}，≤ 31 字符）、{@code check_margin = 1}（只在出 MT5 时带）。<b>不重试</b>。
   *
   * <p>结果只有三种，调用方按它走状态机：
   * <ul>
   *   <li>{@code DONE}：成功；成交号在 {@code answer.ticket}（{@link #ticketOf}）；</li>
   *   <li>{@code REFUSED}：确定没执行——网关按白名单（3 / 13 / 10019）判的明确拒绝，以及请求根本没到 MT5 的情况
   *       （网关地址 / 令牌没配、连接没建立、网关回 400 / 401 / 503：都是网关在调 MT5 之前就挡下的）；</li>
   *   <li>{@code UNKNOWN}：其余一切——网关判的不明（白名单外的非 0 码、超时）、读超时 / 连接被重置、网关回别的 HTTP 码、回包不是 JSON。
   *       <b>只查不重发</b>（4.2 第 3、4 条）。</li>
   * </ul>
   * 这里不抛 {@link BizException}：资金单已经认领成"处理中"，抛出去容易被当成"没发出"处理。
   *
   * @param signedAmount 正数 = 钱包 → MT5，负数 = MT5 → 钱包；最多两位小数、不能为 0
   */
  public GatewayResult tradeBalance(long login, java.math.BigDecimal signedAmount, String comment, boolean checkMargin) {
    if (signedAmount == null || signedAmount.signum() == 0 || signedAmount.stripTrailingZeros().scale() > 2) {
      throw new IllegalArgumentException("金额不能为 0、最多两位小数");
    }
    if (comment == null || comment.length() > COMMENT_MAX) throw new IllegalArgumentException("备注要有、最多 " + COMMENT_MAX + " 个字符");
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("login", login);
    p.put("type", 2);
    p.put("balance", signedAmount.toPlainString());
    p.put("comment", comment);
    if (checkMargin) p.put("check_margin", 1);
    try {
      GatewayResult r = call("trade/balance", p);
      if (r.done() || r.refused() || r.unknown()) return r;
      // 网关对资金类只会给上面三种；万一给了 FAILED 之类，按不明处理（宁可只查不发）
      return new GatewayResult("UNKNOWN", r.retcode(), r.answer(), r.simulator(), r.inferred());
    } catch (BizException e) {
      boolean notSent = switch (e.code()) {
        case "GATEWAY_URL_MISSING", "GATEWAY_TOKEN_MISSING", "GATEWAY_UNREACHABLE", "GATEWAY_TOKEN_BAD", "GATEWAY_UNAVAILABLE", "GATEWAY_COMMAND" -> true;
        default -> false;
      };
      return new GatewayResult(notSent ? "REFUSED" : "UNKNOWN", e.code(), null, false, false);
    }
  }

  /** MT5 备注上限（mt5-sim {@code Mt5Sim.COMMENT_MAX}；真实 MT5 的上限【推断】，上线前实测，技术方案 4.2"要实测"） */
  public static final int COMMENT_MAX = 31;

  /** 成功的余额操作回的成交号（{@code answer.ticket}，mt5-sim {@code Mt5Sim.balance}）；没有返回 null */
  public static String ticketOf(GatewayResult r) {
    if (r == null || r.answer() == null) return null;
    JsonNode t = r.answer().has("ticket") ? r.answer().get("ticket") : r.answer().get("Ticket");
    return t == null || t.isNull() ? null : t.asString();
  }

  /** 账号实时资金（{@code user/account/get}，《接口清单》第 6 行；mt5-sim {@code Mt5Sim.account}）。金额是 MT5 口径，两位小数 */
  public record LiveAccount(long login, java.math.BigDecimal balance, java.math.BigDecimal credit, java.math.BigDecimal equity,
      java.math.BigDecimal margin, java.math.BigDecimal marginFree) {}

  /**
   * 实时取一个账号的余额、可用保证金（技术方案 5.6"用 {@code user/account/get} 实时取，单个账号，不用批量"）。查询类：网关回 DONE 才算拿到；
   * 别的（查询失败、网关不通、回包缺字段）抛 {@link BizException} 502 {@code GATEWAY_ACCOUNT_QUERY}，调用方当场提示"暂时查不到"，不拿旧快照顶替。
   * 键名大小写都认（模拟器首字母大写，真实 MT5 的写法未实测，和 {@code GatewayMtDirectory} 同一做法）。
   */
  public LiveAccount liveAccount(long login) {
    GatewayResult r = call("user/account/get", Map.of("login", login));
    if (!r.done() || r.answer() == null || !r.answer().isObject()) {
      throw new BizException(502, "GATEWAY_ACCOUNT_QUERY", "查账号资金失败：" + r.outcome());
    }
    JsonNode a = r.answer();
    return new LiveAccount(login, money(a, "Balance"), money(a, "Credit"), money(a, "Equity"), money(a, "Margin"), money(a, "MarginFree"));
  }

  private static java.math.BigDecimal money(JsonNode a, String key) {
    JsonNode v = a.has(key) ? a.get(key) : a.get(Character.toLowerCase(key.charAt(0)) + key.substring(1));
    if (v == null || v.isNull()) throw new BizException(502, "GATEWAY_ACCOUNT_QUERY", "账号资金缺字段：" + key);
    return new java.math.BigDecimal(v.asString()).setScale(2, java.math.RoundingMode.HALF_UP);
  }

  /**
   * 按单号去 MT5 找（技术方案 4.2 第 4 条；第 3 批 B3-5 派工前我方登记）：时间段给 <b>UTC 时刻</b>，这里换成 MT5 服务器时间秒数
   * （{@link app.crm.common.time.ServerTime#toMt5Seconds}，10.3）再交给网关的 {@code /internal/deals/find} → {@code deal/get_page}。
   * {@code deal/get_page} 的 from / to 是服务器时间秒（mt5-sim {@code WebApiController.dealPage} 注释、成交时间 = {@code ServerClock.nowServerSeconds}），
   * 直接传 UTC 秒会让窗口比成交早 2～3 小时，"[发出 − 10 分钟, 现在]"永远找不到刚发的那笔。业务代码只用这个方法。
   * 返回网关挑出的备注完全相等的成交（键 ticket、comment、profit、action、time；time 是服务器时间秒）；查询失败抛 502，调用方下一轮再查。
   */
  public List<Map<String, Object>> findBalanceDeals(long login, String remark, java.time.Instant fromUtc, java.time.Instant toUtc) {
    if (fromUtc == null || toUtc == null || fromUtc.isAfter(toUtc)) throw new IllegalArgumentException("时间段要有、不能反");
    return findDeals(login, remark, app.crm.common.time.ServerTime.toMt5Seconds(fromUtc), app.crm.common.time.ServerTime.toMt5Seconds(toUtc));
  }

  /**
   * 按单号在 MT5 成交里找备注完全相等的记录（4.2）；查询失败由上层安排下一轮，不抛假结论。
   * <b>from / to 是 MT5 服务器时间秒数</b>（不是 UTC 秒）；业务代码用 {@link #findBalanceDeals}，由它换算。
   */
  @SuppressWarnings("unchecked")
  public List<Map<String, Object>> findDeals(long login, String remark, long fromServerSeconds, long toServerSeconds) {
    long fromEpoch = fromServerSeconds;
    long toEpoch = toServerSeconds;
    if (gate.recordOnly()) {
      gate.record(app.crm.common.outbound.OutboundGate.Channel.MT5_GATEWAY, "POST", "/internal/deals/find", remark);
      throw new BizException(502, "GATEWAY_DEAL_QUERY", "演练模式只记录、不发出，查不了成交");
    }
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
      // B6-6（#120 审查 🟡3）：没有 found 列表不能当"没找到"（日对账会据此解冻），算查询失败
      if (!found.isArray()) throw new BizException(502, "GATEWAY_DEAL_QUERY", "查成交回包没有 found 列表，下一轮再查");
      List<Map<String, Object>> out = new ArrayList<>();
      for (JsonNode d : found) out.add(json.convertValue(d, Map.class));
      return out;
    } catch (java.io.IOException | InterruptedException e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      throw new BizException(502, "GATEWAY_DEAL_QUERY", "查成交网络失败，下一轮再查");
    }
  }
}
