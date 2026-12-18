package app.crm.payment.deposit;

import app.crm.common.error.BizException;
import app.crm.common.time.ServerTime;
import app.crm.customer.api.Customers;
import app.crm.funds.api.FundTxService;
import app.crm.payment.topup.TopUpClient;
import app.crm.recon.api.ReconDiffs;
import app.crm.recon.api.ReconDiffs.NewDiff;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * B3-4 补漏扫描（技术方案 5.8 方案 B、说明书 R-04-11）：TopUP 有、crm 没有的入金只记一条对账差异，不入账、不调 WalletOps。
 * 每个有入金地址的客户轮流查；默认关（{@code crm.payment.recon.enabled}），每 6 小时一轮，启动后 60 秒内跑第一轮。
 */
@Component
public class TopUpReconScan {
  private static final Logger log = LoggerFactory.getLogger(TopUpReconScan.class);

  private final JdbcTemplate jdbc;
  private final Customers customers;
  private final FundTxService funds;
  private final TopUpClient topup;
  private final ReconDiffs reconDiffs;
  private final Clock clock;
  private final boolean enabled;

  public TopUpReconScan(JdbcTemplate jdbc, Customers customers, FundTxService funds, TopUpClient topup, ReconDiffs reconDiffs,
      Clock clock, @Value("${crm.payment.recon.enabled:false}") boolean enabled) {
    this.jdbc = jdbc;
    this.customers = customers;
    this.funds = funds;
    this.topup = topup;
    this.reconDiffs = reconDiffs;
    this.clock = clock;
    this.enabled = enabled;
  }

  @Scheduled(fixedDelayString = "${crm.payment.recon.scan-ms:21600000}", initialDelayString = "${crm.payment.recon.scan-initial-delay-ms:60000}")
  public void run() {
    if (!enabled) return;
    List<Long> ids = jdbc.queryForList("SELECT DISTINCT customer_id FROM deposit_address", Long.class);
    for (Long id : ids) {
      try {
        scan(id);
      } catch (BizException e) {
        if ("TOPUP_URL_MISSING".equals(e.code()) || "TOPUP_KEY_MISSING".equals(e.code())) {
          log.debug("TopUP 没配地址 / 密钥，补漏扫描跳过");
          return;
        }
        log.warn("补漏扫描客户 {} 失败：{}", id, e.getMessage());
      } catch (RuntimeException e) {
        log.warn("补漏扫描客户 {} 失败", id, e);
      }
    }
  }

  /** 查一个客户在 TopUP 的到账，缺单的记差异。每条差异用自己的一条语句，不包事务。 */
  void scan(long customerId) {
    String customerNo = customers.get(customerId).no();
    JsonNode res = topup.deposits(customerNo);
    for (JsonNode item : res.path("items")) {
      String refNo = item.path("id").asString("").strip();
      String txid = item.path("txid").asString("").strip();
      if (refNo.isEmpty() || txid.isEmpty()) continue;
      String crmChain;
      try {
        crmChain = TopUpCallbackService.chain(item);
      } catch (BizException e) {
        continue;
      }
      if (booked(crmChain, txid)) continue;
      String raw = item.path("amount").asString("0");
      BigDecimal amount;
      try {
        amount = new BigDecimal(raw).setScale(2, RoundingMode.HALF_UP);
      } catch (NumberFormatException e) {
        continue;
      }
      Instant at;
      try {
        at = Instant.parse(item.path("time").asString(clock.instant().toString()));
      } catch (RuntimeException e) {
        at = clock.instant();
      }
      reconDiffs.record(new NewDiff(ServerTime.serverDay(at), ReconDiffs.PARTY_TOPUP, ReconDiffs.TOPUP_MISSING, refNo,
          customerId, null, null, amount, raw, "TopUP 有到账、crm 没有入金单（补漏扫描，由财务补单）"));
    }
  }

  /** 我方有没有这笔到账：按（链、交易哈希）找已接受的入金回调，事件号和到账编号都不用。 */
  private boolean booked(String crmChain, String txid) {
    List<Long> ids = jdbc.queryForList(
        "SELECT fund_tx_id FROM provider_callback WHERE provider='TOPUP' AND handle_result='ACCEPTED' AND chain=? AND txid=? ORDER BY id LIMIT 1",
        Long.class, crmChain, txid);
    return !ids.isEmpty() && ids.get(0) != null && funds.byId(ids.get(0)) != null;
  }
}
