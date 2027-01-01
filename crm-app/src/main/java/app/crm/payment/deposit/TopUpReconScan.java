package app.crm.payment.deposit;

import app.crm.common.error.BizException;
import app.crm.common.monitor.JobRuns;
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
 * <p>开着时登记进运行监控"定时任务太久没跑成"（crm-batch-b#1，#329 审查 🟡1：它停了漏掉的入金回调就一直补不上）。"跑成"：没有要查的客户，
 * 或至少一个客户查成了；TopUP 没配地址 / 密钥、所有客户都查失败的不算（开着却一直扫不成，过 3 轮就报）。关着不登记（不会误报）。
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
  /** 运行监控"定时任务太久没跑成"里的名字 */
  static final String JOB = "TOPUP_RECON_SCAN";
  private final JobRuns runs;

  public TopUpReconScan(JdbcTemplate jdbc, Customers customers, FundTxService funds, TopUpClient topup, ReconDiffs reconDiffs,
      Clock clock, @Value("${crm.payment.recon.enabled:false}") boolean enabled, JobRuns runs,
      @Value("${crm.payment.recon.scan-ms:21600000}") long scanMs, @Value("${crm.payment.recon.scan-initial-delay-ms:60000}") long scanFirstMs) {
    this.jdbc = jdbc;
    this.customers = customers;
    this.funds = funds;
    this.topup = topup;
    this.reconDiffs = reconDiffs;
    this.clock = clock;
    this.enabled = enabled;
    this.runs = runs;
    if (enabled) runs.register(JOB, "入金补漏扫描", "Deposit gap scan", scanMs, scanFirstMs);
  }

  @Scheduled(fixedDelayString = "${crm.payment.recon.scan-ms:21600000}", initialDelayString = "${crm.payment.recon.scan-initial-delay-ms:60000}")
  public void run() {
    if (!enabled) return;
    runs.begin(JOB);
    List<Long> ids = jdbc.queryForList("SELECT DISTINCT customer_id FROM deposit_address", Long.class);
    boolean any = ids.isEmpty();
    for (Long id : ids) {
      try {
        scan(id);
        any = true;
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
    if (any) runs.ok(JOB);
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
      if (booked(customerId, crmChain, txid)) continue;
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

  /** 我方有没有这笔到账：按（链、交易哈希）找已接受的入金回调或补单那一行（B6-4 起和入金对账同一个口径），事件号和到账编号都不用。 */
  private boolean booked(long customerId, String crmChain, String txid) {
    Long id = TopUpCallbackService.bookedFund(jdbc, customerId, crmChain, txid);
    return id != null && funds.byId(id) != null;
  }
}
