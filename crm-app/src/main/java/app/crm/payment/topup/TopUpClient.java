package app.crm.payment.topup;

import app.crm.common.error.BizException;
import app.crm.payment.api.TopUpPayout;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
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
 * 调 TopUP 开放 API（B3-1 只用“确保客户 + 建地址 + 读地址”；回调在 B3-3）。
 * 签名照 {@link TopUpSigner}：时间戳 \n 方法 \n 路径+查询 \n sha256(body)。
 * <p>假 TopUP 在测试里校验同样的参数名和必填项（chain/customer_id），参数错会 422。
 */
@Component
public class TopUpClient implements TopUpPayout {
  private static final Logger log = LoggerFactory.getLogger(TopUpClient.class);
  /** 演练模式下没发出时的错误码（第 7 批 B7-6） */
  public static final String VERIFY_ONLY = "VERIFY_ONLY_NOT_SENT";
  private static final Map<String, String> CHAIN = Map.of("TRC20", "tron", "ERC20", "eth", "BSC", "bsc");

  private final String baseUrl;
  private final String apiKey;
  private final String secret;
  private final Clock clock;
  private final boolean tg1Online;
  private final HttpClient http;
  private final JsonMapper json = JsonMapper.builder().build();
  /** 第 7 批 B7-6：演练模式（verify profile）只记录、不发出；平时照常发 */
  private app.crm.common.outbound.OutboundGate gate = app.crm.common.outbound.OutboundGate.SEND;

  public TopUpClient(@Value("${crm.payment.topup.url:${CRM_TOPUP_URL:}}") String baseUrl,
      @Value("${crm.payment.topup.key:${CRM_TOPUP_KEY:}}") String apiKey,
      @Value("${crm.payment.topup.secret:${CRM_TOPUP_SECRET:}}") String secret,
      @Value("${crm.payment.topup.tg1:false}") boolean tg1Online, Clock clock) {
    this.baseUrl = baseUrl == null ? "" : baseUrl.strip();
    this.apiKey = apiKey == null ? "" : apiKey.strip();
    this.secret = secret == null ? "" : secret.strip();
    this.clock = clock;
    this.tg1Online = tg1Online;
    this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
  }

  /** 演练模式（verify profile）才有这个 Bean；没有时照常发 */
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setOutboundGate(app.crm.common.outbound.OutboundGate gate) {
    if (gate != null) this.gate = gate;
  }

  public static String providerChain(String crmChain) {
    String c = CHAIN.get(crmChain == null ? "" : crmChain.strip().toUpperCase());
    if (c == null) throw new BizException(400, "CHAIN_INVALID", "只支持 TRC20、ERC20、BSC");
    return c;
  }

  /** 确保 TopUP 里有这个客户；返回客户视图（含已有地址） */
  public JsonNode ensureCustomer(String customerId) {
    Map<String, Object> body = Map.of("customer_id", customerId);
    return call("POST", "/api/v1/customers", body, "ensure-" + customerId + "-" + java.util.UUID.randomUUID().toString().substring(0, 8));
  }

  /** 建地址（TopUP 没开订单模式会 403，但地址已生成）；返回 403 也继续去读客户视图 */
  public JsonNode createAddress(String customerId, String crmChain) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("customer_id", customerId);
    body.put("chain", providerChain(crmChain));
    try {
      return call("POST", "/api/v1/orders", body, "addr-" + customerId + "-" + providerChain(crmChain) + "-" + java.util.UUID.randomUUID().toString().substring(0, 8));
    } catch (BizException e) {
      if (e.status() == 409) return null; // order_mode_disabled：地址已生成
      throw e;
    }
  }

  /** 某客户在 TopUP 的到账列表（补漏扫描用；items[].id 就是回调事件号） */
  public JsonNode deposits(String customerId) {
    return call("GET", "/api/v1/deposits?customer_id=" + java.net.URLEncoder.encode(customerId, java.nio.charset.StandardCharsets.UTF_8), null,
        "deposits-" + customerId + "-" + java.util.UUID.randomUUID().toString().substring(0, 8));
  }

  /** 从客户视图里取某条链的地址 */
  public String addressOf(JsonNode customer, String crmChain) {
    String provider = providerChain(crmChain);
    JsonNode addrs = customer == null ? null : customer.path("addresses");
    if (addrs != null && addrs.isArray()) {
      for (JsonNode a : addrs) {
        if (provider.equals(a.path("chain").asString(""))) return a.path("address").asString(null);
      }
    }
    return null;
  }


  /**
   * 第 4 批 B4-1：发付款（POST /api/v1/withdrawals）。200 以外的状态**不抛异常**，把状态码 / error.code / error.withdrawal_no 原样交给调用方：
   * 出金要按状态记「付款中 / 付款状态不明」，不能把 TopUP 的业务错误吞成统一的 502（白名单细分在 B4-5）。
   */
  public TopUpPayout.PayoutResponse payout(String crmChain, String address, java.math.BigDecimal amount, String customerId,
      String merchantRef, String idempotencyKey) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("kind", "payout");
    body.put("customer_id", customerId);
    body.put("chain", providerChain(crmChain));
    body.put("to", address);
    body.put("amount", amount.setScale(2).toPlainString());
    body.put("merchant_ref", merchantRef);
    return raw("POST", "/api/v1/withdrawals", body, idempotencyKey);
  }

  /** 第 4 批 B4-1：按 TopUP 付款编号查一笔（回调和查询走同一个 apply 函数）。 */
  public TopUpPayout.PayoutResponse queryWithdrawal(String payoutNo) {
    String q = java.net.URLEncoder.encode(payoutNo, java.nio.charset.StandardCharsets.UTF_8);
    return raw("GET", "/api/v1/withdrawals?withdrawal_no=" + q, null,
        "query-" + payoutNo + "-" + java.util.UUID.randomUUID().toString().substring(0, 8));
  }

  @Override
  public TopUpPayout.PayoutResponse queryByMerchantRef(String merchantRef) {
    String q = java.net.URLEncoder.encode(merchantRef, java.nio.charset.StandardCharsets.UTF_8);
    return raw("GET", "/api/v1/withdrawals?merchant_ref=" + q, null,
        "query-ref-" + merchantRef + "-" + java.util.UUID.randomUUID().toString().substring(0, 8));
  }

  @Override
  public boolean tg1Online() {
    return tg1Online;
  }

  private TopUpPayout.PayoutResponse raw(String method, String path, Map<String, ?> body, String idem) {
    // B7-6：第一句先问闸门（地址、密钥没配也照样记下这次尝试）；只记录时按"没发出"返回（同连不上）
    if (gate.recordOnly()) {
      gate.record(app.crm.common.outbound.OutboundGate.Channel.TOPUP, method, path, refOf(body));
      return new TopUpPayout.PayoutResponse(0, null, null, null, null, VERIFY_ONLY, true, null, null, null);
    }
    if (baseUrl.isEmpty()) return new TopUpPayout.PayoutResponse(503, null, null, null, null, "TOPUP_URL_MISSING", true, null, null, null);
    if (apiKey.isEmpty() || secret.isEmpty()) return new TopUpPayout.PayoutResponse(503, null, null, null, null, "TOPUP_KEY_MISSING", true, null, null, null);
    String raw = body == null ? "" : json.writeValueAsString(body);
    String ts = String.valueOf(clock.instant().getEpochSecond());
    String sig = TopUpSigner.signRequest(secret, ts, method, path, raw);
    try {
      HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
          .header("Content-Type", "application/json")
          .header("X-TopUP-Key", apiKey)
          .header("X-TopUP-Timestamp", ts)
          .header("X-TopUP-Signature", sig)
          .header("Idempotency-Key", idem)
          .timeout(Duration.ofSeconds(10));
      HttpRequest req = "POST".equals(method) ? b.POST(HttpRequest.BodyPublishers.ofString(raw)).build() : b.GET().build();
      HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      JsonNode node = null;
      try {
        node = json.readTree(res.body() == null ? "{}" : res.body());
      } catch (tools.jackson.core.JacksonException ignore) {
        // 不是 JSON：按状态码处理，错误码给空
      }
      String err = node == null ? null : node.path("error").path("code").asString(null);
      String no = node == null ? null : node.path("withdrawal_no").asString(null);
      if (no == null && node != null) no = node.path("error").path("withdrawal_no").asString(null);
      String st = node == null ? null : node.path("status").asString(null);
      String txid = node == null ? null : node.path("txid").asString(null);
      String reason = node == null ? null : node.path("reason").asString(null);
      String to = node == null ? null : node.path("to").asString(null);
      String chain = node == null ? null : node.path("chain").asString(null);
      java.math.BigDecimal amount = null;
      try {
        String a = node == null ? null : node.path("amount").asString(null);
        if (a != null) amount = new java.math.BigDecimal(a);
      } catch (NumberFormatException ignore) {
        // 查回金额不是数字时仍按菜单处理，由调用方判为对不上
      }
      return new TopUpPayout.PayoutResponse(res.statusCode(), st, no, txid, reason, err, false, to, chain, amount);
    } catch (java.net.http.HttpConnectTimeoutException e) {
      return new TopUpPayout.PayoutResponse(0, null, null, null, null, "TOPUP_TIMEOUT", true, null, null, null);
    } catch (java.net.ConnectException e) {
      return new TopUpPayout.PayoutResponse(0, null, null, null, null, "TOPUP_UNREACHABLE", true, null, null, null);
    } catch (java.io.IOException e) {
      return new TopUpPayout.PayoutResponse(0, null, null, null, null, "TOPUP_TRANSPORT", true, null, null, null);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return new TopUpPayout.PayoutResponse(0, null, null, null, null, "TOPUP_TRANSPORT", true, null, null, null);
    } catch (RuntimeException e) {
      return new TopUpPayout.PayoutResponse(0, null, null, null, null, "TOPUP_TRANSPORT", true, null, null, null);
    }
  }

  private JsonNode call(String method, String path, Map<String, ?> body, String idem) {
    if (gate.recordOnly()) {
      gate.record(app.crm.common.outbound.OutboundGate.Channel.TOPUP, method, path, refOf(body));
      throw new BizException(502, "TOPUP_UNREACHABLE", "演练模式只记录、不发出（TopUP）");
    }
    if (baseUrl.isEmpty()) throw new BizException(503, "TOPUP_URL_MISSING", "TopUP 地址未配置");
    if (apiKey.isEmpty() || secret.isEmpty()) throw new BizException(503, "TOPUP_KEY_MISSING", "TopUP 密钥未配置");
    String raw = body == null ? "" : json.writeValueAsString(body);
    String ts = String.valueOf(clock.instant().getEpochSecond());
    String sig = TopUpSigner.signRequest(secret, ts, method, path, raw);
    try {
      HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
          .header("Content-Type", "application/json")
          .header("X-TopUP-Key", apiKey)
          .header("X-TopUP-Timestamp", ts)
          .header("X-TopUP-Signature", sig)
          .header("Idempotency-Key", idem)
          .timeout(Duration.ofSeconds(10));
      HttpRequest req = "POST".equals(method) ? b.POST(HttpRequest.BodyPublishers.ofString(raw)).build()
          : b.GET().build();
      HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      if (res.statusCode() == 401) throw new BizException(502, "TOPUP_SIGNATURE", "TopUP 拒绝签名");
      if (res.statusCode() == 409) throw new BizException(502, "TOPUP_IDEMPOTENCY", "TopUP 请求编号冲突");
      if (res.statusCode() >= 500) throw new BizException(502, "TOPUP_UNAVAILABLE", "TopUP 暂时不可用");
      if (res.statusCode() == 403) throw new BizException(409, "TOPUP_ORDER_MODE", "TopUP 未开订单模式");
      if (res.statusCode() != 200) throw new BizException(502, "TOPUP_BAD_STATUS", "TopUP HTTP " + res.statusCode());
      return json.readTree(res.body());
    } catch (java.net.ConnectException | java.net.http.HttpConnectTimeoutException e) {
      throw new BizException(502, "TOPUP_UNREACHABLE", "TopUP 连不上");
    } catch (java.io.IOException | InterruptedException e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      throw new BizException(502, "TOPUP_TRANSPORT", "TopUP 调用失败");
    } catch (tools.jackson.core.JacksonException e) {
      throw new BizException(502, "TOPUP_BAD_JSON", "TopUP 返回不是 JSON");
    }
  }

  /** 记录里只留商户单号（crm 出金单号），不留地址、金额、客户号 */
  private static String refOf(Map<String, ?> body) {
    Object ref = body == null ? null : body.get("merchant_ref");
    return ref == null ? "" : ref.toString();
  }
}
