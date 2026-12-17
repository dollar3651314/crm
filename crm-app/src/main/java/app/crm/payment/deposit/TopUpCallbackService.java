package app.crm.payment.deposit;

import app.crm.common.audit.Audit;
import app.crm.common.docno.DocNoAllocator;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxType;
import app.crm.funds.api.NewFundTx;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * B3-3 TopUP 到账回调（技术方案 5.7、5.8 主路回调；说明书 R-04-05～09）。
 *
 * <p>验签 → 核对客户 / 地址 / 链 / 金额 → 按事件号去重 → 同一事务建入金单并调 {@link WalletOps#credit}。
 * 钱不在这里直接 UPDATE wallet；重复回调只写 {@code provider_callback}，不再建第二张入账单。
 */
@Service
public class TopUpCallbackService {
  private static final Logger log = LoggerFactory.getLogger(TopUpCallbackService.class);
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final long MAX_SKEW_SECONDS = 300;

  private final JdbcTemplate jdbc;
  private final FundTxService funds;
  private final WalletOps wallet;
  private final Wallets wallets;
  private final DocNoAllocator docNo;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final String secret;

  public TopUpCallbackService(JdbcTemplate jdbc, FundTxService funds, WalletOps wallet, Wallets wallets, DocNoAllocator docNo,
      TransactionTemplate tx, Clock clock,
      @Value("${crm.payment.topup.secret:${CRM_TOPUP_SECRET:}}") String secret) {
    this.jdbc = jdbc;
    this.funds = funds;
    this.wallet = wallet;
    this.wallets = wallets;
    this.docNo = docNo;
    this.tx = tx;
    this.clock = clock;
    this.secret = secret == null ? "" : secret.strip();
  }

  public Map<String, Object> handle(String raw, Map<String, String> headers) {
    String eventId = header(headers, "X-TopUP-Event-Id");
    String ts = header(headers, "X-TopUP-Timestamp");
    String signature = header(headers, "X-TopUP-Signature");

    JsonNode body = parse(raw);
    if (!verifiable(ts, signature, raw, eventId, body)) {
      recordInvalid(eventId, "unknown", raw, "签名或时间戳不对");
      throw new BizException(401, "TOPUP_SIGNATURE", "回调验签失败");
    }

    String type = body.path("type").asString("");
    JsonNode data = body.path("data");
    if (!"deposit".equals(type)) {
      tx.executeWithoutResult(s -> insertCallback(eventId, type, "VALID", "UNKNOWN_TYPE", null, null, null, null, null, null, raw,
          "不认识的回调类型，只记日志", now()));
      log.info("TopUP 未处理回调类型 eventId={} type={}", eventId, type);
      return Map.of("accepted", true, "type", type);
    }

    CustomerRow customer = matchCustomer(data);
    BigDecimal paidRaw = requireAmount(data, "amount");
    BigDecimal fee = optionalAmount(data, "fee");
    BigDecimal paid = paidRaw.setScale(2, RoundingMode.HALF_UP);

    FundTx existing = funds.byProviderEvent("TOPUP", eventId);
    if (existing != null) {
      String result = existing.paidAmount() != null && existing.paidAmount().compareTo(paid) == 0
          ? "DUPLICATE_SAME" : "DIFFERENT_AMOUNT";
      tx.executeWithoutResult(s -> insertCallback(eventId, type, "VALID", result, existing.id(), customer.id(), customer.no(),
          chain(data), data.path("address").asString(null), data.path("txid").asString(null), raw,
          "同一事件号重复回调", now()));
      return Map.of("accepted", true, "duplicate", true, "result", result, "fundTxId", existing.id());
    }

    String no = docNo.next(FundTxType.DEPOSIT.docNoType(), ServerTime.serverDay(clock.instant()));
    NewFundTx cmd = NewFundTx.of(FundTxType.DEPOSIT).customer(customer.id()).amount(paid)
        .provider("TOPUP", eventId).paid(paidRaw.toPlainString(), paid, fee).source("CALLBACK")
        .to(chain(data), data.path("address").asString(null)).actor(Audit.Actor.system()).txNo(no);
    FundTx saved;
    try {
      saved = tx.execute(s -> {
        // 同一客户的钱包只建一次：先锁客户行，避免 8 线程同时 INSERT wallet 撞唯一键死锁
        jdbc.queryForObject("SELECT id FROM customer WHERE id=? FOR UPDATE", Long.class, customer.id());
        wallets.createBoth(customer.id());
        FundTx fund = funds.createInTx(cmd);
        wallet.credit(customer.id(), "MAIN", paid, fund.id());
        markFirstDeposit(customer, fund, data);
        return fund;
      });
    } catch (org.springframework.dao.DuplicateKeyException e) {
      FundTx again = funds.byProviderEvent("TOPUP", eventId);
      if (again == null) throw e;
      String result = again.paidAmount() != null && again.paidAmount().compareTo(paid) == 0
          ? "DUPLICATE_SAME" : "DIFFERENT_AMOUNT";
      tx.executeWithoutResult(s -> insertCallback(eventId, type, "VALID", result, again.id(), customer.id(), customer.no(),
          chain(data), data.path("address").asString(null), data.path("txid").asString(null), raw,
          "并发到达：同一事件号已入账", now()));
      return Map.of("accepted", true, "duplicate", true, "result", result, "fundTxId", again.id());
    }
    tx.executeWithoutResult(s -> insertCallback(eventId, type, "VALID", "ACCEPTED", saved.id(), customer.id(), customer.no(),
        chain(data), data.path("address").asString(null), data.path("txid").asString(null), raw, null, now()));
    return Map.of("accepted", true, "fundTxId", saved.id(), "paidAmount", paid.toPlainString());
  }

  private boolean verifiable(String ts, String signature, String raw, String headerEvent, JsonNode body) {
    if (secret.isEmpty()) return false;
    long at;
    try {
      at = Long.parseLong(ts);
    } catch (NumberFormatException e) {
      return false;
    }
    if (Math.abs(clock.instant().getEpochSecond() - at) > MAX_SKEW_SECONDS) return false;
    String expected = app.crm.payment.topup.TopUpSigner.signCallback(secret, ts, raw);
    if (!app.crm.payment.topup.TopUpSigner.same(expected, signature)) return false;
    String bodyEvent = body.path("id").asString(null);
    return headerEvent != null && headerEvent.equals(bodyEvent);
  }

  private JsonNode parse(String raw) {
    try {
      return JSON.readTree(raw == null ? "{}" : raw);
    } catch (tools.jackson.core.JacksonException e) {
      throw new BizException(400, "CALLBACK_BODY", "回调不是 JSON");
    }
  }

  private CustomerRow matchCustomer(JsonNode data) {
    String customerRef = data.path("customer_id").asString(null);
    String crmChain = chain(data);
    String address = data.path("address").asString(null);
    if (customerRef == null || customerRef.isBlank()) throw new BizException(422, "CALLBACK_CUSTOMER", "回调缺客户号");
    if (address == null || address.isBlank()) throw new BizException(422, "CALLBACK_ADDRESS", "回调缺地址");
    List<Map<String, Object>> rows = jdbc.queryForList(
        "SELECT c.id, c.customer_no, c.email, c.status, c.sales_id, c.parent_ib_id, c.ftd_deposit_id"
            + " FROM customer c JOIN deposit_address d ON d.customer_id = c.id"
            + " WHERE c.customer_no = ? AND d.chain = ? AND d.address = ?",
        customerRef, crmChain, address);
    if (rows.isEmpty()) throw new BizException(422, "CALLBACK_ADDRESS_MISMATCH", "回调地址不属于这个客户");
    Map<String, Object> r = rows.get(0);
    return new CustomerRow(((Number) r.get("id")).longValue(), (String) r.get("customer_no"), (String) r.get("email"),
        (String) r.get("status"), r.get("sales_id") == null ? null : ((Number) r.get("sales_id")).longValue(),
        r.get("parent_ib_id") == null ? null : ((Number) r.get("parent_ib_id")).longValue(),
        r.get("ftd_deposit_id") == null ? null : ((Number) r.get("ftd_deposit_id")).longValue());
  }

  private static String chain(JsonNode data) {
    String provider = data.path("chain").asString("").strip().toLowerCase();
    return switch (provider) {
      case "tron" -> "TRC20";
      case "eth", "erc20" -> "ERC20";
      case "bsc" -> "BSC";
      default -> throw new BizException(422, "CALLBACK_CHAIN", "回调链不支持");
    };
  }

  private static BigDecimal requireAmount(JsonNode data, String field) {
    String s = data.path(field).asString(null);
    if (s == null || s.isBlank()) throw new BizException(422, "CALLBACK_AMOUNT", "回调缺金额");
    try {
      BigDecimal v = new BigDecimal(s);
      if (v.signum() <= 0) throw new BizException(422, "CALLBACK_AMOUNT", "入账金额必须大于 0");
      return v;
    } catch (NumberFormatException e) {
      throw new BizException(422, "CALLBACK_AMOUNT", "回调金额格式不对");
    }
  }

  private static BigDecimal optionalAmount(JsonNode data, String field) {
    if (data == null || !data.hasNonNull(field)) return BigDecimal.ZERO;
    try {
      return new BigDecimal(data.path(field).asString("0"));
    } catch (NumberFormatException e) {
      return BigDecimal.ZERO;
    }
  }

  private void markFirstDeposit(CustomerRow customer, FundTx fund, JsonNode data) {
    Instant at = Instant.parse(data.path("time").asString(clock.instant().toString()));
    LocalDateTime utc = LocalDateTime.ofInstant(at, ZoneOffset.UTC);
    int updated = jdbc.update("UPDATE customer SET ftd_at_utc = ?, ftd_deposit_id = ? WHERE id = ? AND ftd_deposit_id IS NULL",
        Timestamp.valueOf(utc), fund.id(), customer.id());
    boolean first = updated == 1;
    jdbc.update("INSERT INTO perf_event (event_type, source_id, customer_id, sales_id, team_id, event_mt5_utc, server_day, amount, created_at)"
            + " VALUES (?,?,?,?,?,?,?,?,?)",
        "DEPOSIT", fund.txNo(), customer.id(), customer.salesId(), null, Timestamp.valueOf(utc),
        ServerTime.serverDay(at), fund.paidAmount() == null ? fund.amount() : fund.paidAmount(), Timestamp.valueOf(now()));
    if (first) {
      jdbc.update("INSERT INTO perf_event (event_type, source_id, customer_id, sales_id, team_id, event_mt5_utc, server_day, amount, created_at)"
              + " VALUES ('FIRST_DEPOSIT',?,?,?,?,?,?,?,?)",
          fund.txNo(), customer.id(), customer.salesId(), null, Timestamp.valueOf(utc), ServerTime.serverDay(at),
          fund.paidAmount() == null ? fund.amount() : fund.paidAmount(), Timestamp.valueOf(now()));
      notifyDeposit(customer, fund, fund.paidAmount() == null ? fund.amount() : fund.paidAmount(), true);
    } else {
      notifyDeposit(customer, fund, fund.paidAmount() == null ? fund.amount() : fund.paidAmount(), false);
    }
  }

  private void notifyDeposit(CustomerRow customer, FundTx fund, BigDecimal amount, boolean first) {
    String amountText = amount.toPlainString();
    jdbc.update("INSERT INTO customer_notice (customer_id, event, title_zh, title_en, body_zh, body_en, created_at) VALUES (?,?,?,?,?,?,?)",
        customer.id(), first ? "E-11_FTD" : "E-11", "入金到账", "Deposit received",
        "你的入金 " + amountText + " USDT 已到账。", "Your deposit of " + amountText + " USDT has been credited.",
        Timestamp.valueOf(now()));
    if (first && customer.salesId() != null) {
      insertStaffNotice(customer.salesId(), "FUNDS", "E-11", Map.of("customerNo", customer.no(), "amount", amountText, "fundTxNo", fund.txNo()),
          "fund_tx", String.valueOf(fund.id()), "E-11_FTD:sales:" + customer.salesId() + ":" + fund.txNo());
    }
    if (first && customer.parentIbId() != null) {
      jdbc.update("INSERT INTO customer_notice (customer_id, event, title_zh, title_en, body_zh, body_en, created_at) VALUES (?,?,?,?,?,?,?)",
          customer.parentIbId(), "E-11_FTD", "名下客户首次入金", "Referral first deposit",
          "名下客户 " + customer.no() + " 首次入金 " + amountText + " USDT。",
          "Your referral " + customer.no() + " made a first deposit of " + amountText + " USDT.", Timestamp.valueOf(now()));
    }
  }

  private void insertStaffNotice(long staffId, String type, String event, Map<String, Object> params, String objectType,
      String objectId, String sourceKey) {
    try {
      jdbc.update("INSERT INTO staff_notice (recipient_staff_id, type, event_code, params_json, object_type, object_id, source_key, created_at)"
              + " VALUES (?,?,?,?,?,?,?,?)", staffId, type, event, JSON.writeValueAsString(params), objectType, objectId, sourceKey,
          Timestamp.valueOf(now()));
    } catch (DuplicateKeyException ignored) {
      // 同一事件同一收件人只一条；重放不报错
    }
  }

  private void recordInvalid(String eventId, String type, String raw, String message) {
    tx.executeWithoutResult(s -> insertCallback(eventId, "unknown", "INVALID", "SIGNATURE_FAILED", null, null, null, null, null, null, raw,
        message, now()));
    log.warn("TopUP 回调验签失败 eventId={}", eventId == null ? "" : eventId);
  }

  private void insertCallback(String eventId, String type, String verify, String handle, Long fundTxId, Long customerId,
      String customerRef, String chain, String address, String txid, String raw, String message, LocalDateTime at) {
    jdbc.update("INSERT INTO provider_callback (provider,event_id,callback_type,verify_result,handle_result,fund_tx_id,customer_id,"
            + "customer_ref,chain,address,txid,raw_body,message,received_at_utc,processed_at_utc) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
        "TOPUP", eventId == null ? "" : eventId, type, verify, handle, fundTxId, customerId, customerRef, chain, address, txid, raw, message,
        Timestamp.valueOf(at), Timestamp.valueOf(at));
  }

  private LocalDateTime now() {
    return ClockConfig.utc(clock);
  }

  private static String header(Map<String, String> headers, String name) {
    String v = headers.get(name);
    if (v != null) return v;
    for (Map.Entry<String, String> e : headers.entrySet()) if (e.getKey().equalsIgnoreCase(name)) return e.getValue();
    return "";
  }

  private record CustomerRow(long id, String no, String email, String status, Long salesId, Long parentIbId, Long ftdDepositId) {}
}
