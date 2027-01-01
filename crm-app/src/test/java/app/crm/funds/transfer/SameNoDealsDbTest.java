package app.crm.funds.transfer;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.common.audit.Audit;
import app.crm.common.docno.DocNo;
import app.crm.common.docno.DocNoAllocator;
import app.crm.common.time.ServerTime;
import app.crm.customer.api.Customers;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxStatus;
import app.crm.funds.api.TransferRecon;
import app.crm.funds.api.WalletOps;
import app.crm.mtsync.api.MtSync;
import app.crm.notify.api.Templates;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * crm-fund-dup-detect#1：MT5 上同一 {@code CRM#单号} 出现两笔余额成交（MT5 执行了两次）时，实时路径不记完成、转待人工、发高级提醒。
 *
 * <p>覆盖四条按单号查 MT5 的实时路径：钱包 → MT5 / MT5 → 钱包的"不明再查"（{@link TransferService#resolveUnknown}）、互转子单的"不明再查"
 * （{@link AccountTransferService#resolveRound}）、恢复后发待发划转前的查（{@link TransferService#resumeAfterRestore}）、
 * 日对账解冻标失败单前的实时查（{@link TransferReconService#reconcile}）。"一笔正常"的对照见 {@code TransferDbTest.resolveUnknownFindsDeal}（AC-06-09）、
 * 日对账的同一天 / 跨日两笔见 {@code ReconMt5Test}。
 *
 * <p>资金单直接写表（不经钱包，不留只增的钱包流水），类结束由 {@link app.crm.arch.TestRows.CleanupAfterClass} 删干净；
 * 假网关只回本用例的单（{@code onlyListed}），全库扫描的任务碰到别的类留下的单按"查询失败"保持原状。
 */
@SpringBootTest(properties = {
    "crm.transfer.stale-scan-ms=3600000", "crm.transfer.stale-scan-initial-delay-ms=3600000",
    "crm.transfer.unknown-query-ms=3600000", "crm.transfer.unknown-query-initial-delay-ms=3600000",
    "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-same-no-deals"})
@ActiveProfiles("test")
@org.junit.jupiter.api.extension.ExtendWith(app.crm.arch.TestRows.CleanupAfterClass.class)
class SameNoDealsDbTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired FundTxService funds;
  @Autowired WalletOps wallets;
  @Autowired MtSync mt;
  @Autowired Customers customers;
  @Autowired app.crm.alert.api.AlertRecipients alertRecipients;
  @Autowired app.crm.notify.api.TemplateMailer mailer;
  @Autowired DocNoAllocator docNo;
  @Autowired Audit audit;
  @Autowired PlatformTransactionManager txm;
  @Autowired app.crm.restore.api.RestoreGate restoreGate;
  @Autowired app.crm.common.param.SysParams sysParams;
  @Autowired app.crm.risk.api.Restrictions restrictions;
  @Autowired Templates templates;
  @Autowired app.crm.mtsync.api.MtAlerts mtAlerts;

  static final AtomicInteger SEQ = new AtomicInteger(900);

  TransferDbTest.MutableClock clock;
  TransferDbTest.FakeGateway gateway;
  TransferService transfers;
  AccountTransferService accountTransfers;
  TransferReconService recon;
  String to;

  @BeforeEach
  void setUp() {
    clock = new TransferDbTest.MutableClock();
    gateway = new TransferDbTest.FakeGateway();
    gateway.onlyListed = true;
    transfers = new TransferService(jdbc, funds, wallets, mt, gateway, customers, docNo, audit, clock, txm, alertRecipients, mailer, restoreGate, sysParams,
        restrictions, mtAlerts);
    accountTransfers = new AccountTransferService(jdbc, funds, wallets, mt, gateway, customers, docNo, transfers, clock, txm, audit, mtAlerts);
    recon = new TransferReconService(jdbc, transfers, accountTransfers, funds, wallets, gateway, customers, templates, audit, clock, txm);
    to = "dup-unk-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
    jdbc.update("INSERT INTO alert_recipient (category, email, created_at) VALUES ('UNK', ?, UTC_TIMESTAMP(3))", to);
  }

  @AfterEach
  void dropRecipient() {
    jdbc.update("DELETE FROM alert_recipient WHERE email = ?", to);
  }

  // ------------------------------------------------------------------ 造数（直接写表）

  long customer() {
    String email = "dup-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12) + "@example.test";
    return customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "同单号客户",
        null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 17, 0, 0)));
  }

  LocalDateTime now() {
    return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
  }

  /** 一张已发出的划转单（状态、类型照给），返回 id */
  long order(long customer, String type, Integer leg, Long parent, String status, String amount) {
    DocNo.Type t = switch (type) {
      case "WALLET_TO_MT5" -> DocNo.Type.W2M;
      case "MT5_TO_WALLET" -> DocNo.Type.M2W;
      default -> DocNo.Type.TRF;
    };
    String no = DocNo.format(t, ServerTime.serverDay(clock.instant()), SEQ.getAndIncrement() * 1000 + (int) (Math.random() * 999));
    LocalDateTime at = now();
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, login, amount, leg, parent_tx_id, sent_at_utc, unknown_at_utc, created_at, updated_at)"
        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", no, type, status, customer, 9_100_000L + customer % 100_000, new BigDecimal(amount), leg, parent,
        "PENDING".equals(status) ? null : at, "UNKNOWN".equals(status) ? at : null, at, at);
    return jdbc.queryForObject("SELECT id FROM fund_tx WHERE tx_no = ?", Long.class, no);
  }

  FundTx tx(long id) {
    return funds.byId(id);
  }

  void mt5Has(long id, String... profits) {
    List<Map<String, Object>> deals = new ArrayList<>();
    for (int i = 0; i < profits.length; i++) deals.add(Map.of("ticket", "D-" + id + "-" + (i + 1), "action", 2, "profit", profits[i]));
    gateway.dealsFor.put(DocNo.mt5Comment(tx(id).txNo()), deals);
  }

  int dupMails(long id) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE to_addr = ? AND subject LIKE ?", Integer.class, to,
        "%同一单号有 2 笔%" + tx(id).txNo() + "%");
  }

  // ------------------------------------------------------------------ 用例

  @Test
  @DisplayName("钱包 → MT5 状态不明，按单号查到 2 笔（都是 30.00，金额都对得上）：不记完成、不记 deal 号，转待人工，原因写两笔的成交号；"
      + "高级提醒 1 封（标题带\"高级\"、正文写两笔）；下一轮不重发、也不自动完成")
  void walletToMt5Duplicate() {
    long id = order(customer(), "WALLET_TO_MT5", null, null, "UNKNOWN", "30.00");
    mt5Has(id, "30.00", "30.00");
    transfers.resolveUnknown();
    FundTx after = tx(id);
    assertThat(after.status()).isEqualTo(FundTxStatus.MANUAL);
    assertThat(after.mt5Deal()).isNull();
    assertThat(after.reason()).startsWith("MT5 同单号多笔").contains("2 笔").contains("D-" + id + "-1").contains("D-" + id + "-2");
    assertThat(dupMails(id)).isEqualTo(1);
    Map<String, Object> mail = jdbc.queryForMap("SELECT subject, body FROM mail_outbox WHERE to_addr = ? AND subject LIKE ?", to, "%" + after.txNo() + "%");
    assertThat((String) mail.get("subject")).contains("高级");
    assertThat((String) mail.get("body")).contains("D-" + id + "-1").contains("D-" + id + "-2").contains("没有自动记完成");
    transfers.resolveUnknown();
    assertThat(tx(id).status()).isEqualTo(FundTxStatus.MANUAL);
    assertThat(dupMails(id)).as("下一轮不重发").isEqualTo(1);
  }

  @Test
  @DisplayName("2 笔里只有 1 笔金额对得上（30.00 + 31.00）：同样算多笔，不记完成（以前会认对得上的那笔记完成）")
  void duplicateWithOneMatching() {
    long id = order(customer(), "WALLET_TO_MT5", null, null, "UNKNOWN", "30.00");
    mt5Has(id, "31.00", "30.00");
    transfers.resolveUnknown();
    assertThat(tx(id).status()).isEqualTo(FundTxStatus.MANUAL);
    assertThat(tx(id).reason()).startsWith("MT5 同单号多笔");
    assertThat(tx(id).mt5Deal()).isNull();
  }

  @Test
  @DisplayName("MT5 → 钱包查到 2 笔 −20.00：不记完成（钱包不入账），转待人工、发提醒")
  void mt5ToWalletDuplicate() {
    long c = customer();
    long id = order(c, "MT5_TO_WALLET", null, null, "UNKNOWN", "20.00");
    mt5Has(id, "-20.00", "-20.00");
    transfers.resolveUnknown();
    assertThat(tx(id).status()).isEqualTo(FundTxStatus.MANUAL);
    assertThat(dupMails(id)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM wallet_ledger WHERE fund_tx_id = ?", Integer.class, id)).as("没有入账").isZero();
  }

  @Test
  @DisplayName("已经满 30 分钟转了待人工、之后才查到 2 笔：不自动完成（以前待人工查到就自动完成），原因改成多笔、补发 1 封提醒、高危审计一条；再查不重发")
  void manualThenDuplicate() {
    long id = order(customer(), "WALLET_TO_MT5", null, null, "UNKNOWN", "30.00");
    gateway.dealsFor.put(DocNo.mt5Comment(tx(id).txNo()), List.of());
    clock.plusSeconds(31 * 60);
    transfers.resolveUnknown();
    assertThat(tx(id).status()).isEqualTo(FundTxStatus.MANUAL);
    assertThat(tx(id).reason()).contains("30 分钟");
    mt5Has(id, "30.00", "30.00");
    transfers.resolveUnknown();
    assertThat(tx(id).status()).isEqualTo(FundTxStatus.MANUAL);
    assertThat(tx(id).reason()).startsWith("MT5 同单号多笔");
    assertThat(dupMails(id)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'fund_tx' AND object_id = ? AND action = '资金单原因变更' AND high_risk = 1",
        Integer.class, String.valueOf(id))).isEqualTo(1);
    transfers.resolveUnknown();
    assertThat(dupMails(id)).isEqualTo(1);
  }

  @Test
  @DisplayName("并发：8 个线程同时跑\"不明再查\"，同一张单查到 2 笔 → 只转一次待人工、只发 1 封提醒（5 轮）")
  void concurrentOneAlert() throws Exception {
    long c = customer();
    for (int round = 0; round < 5; round++) {
      long id = order(c, "WALLET_TO_MT5", null, null, "UNKNOWN", "1.00");
      mt5Has(id, "1.00", "1.00");
      ExecutorService pool = Executors.newFixedThreadPool(8);
      CountDownLatch go = new CountDownLatch(1);
      List<Future<Integer>> fs = new ArrayList<>();
      for (int i = 0; i < 8; i++) fs.add(pool.submit(() -> {
        go.await();
        return transfers.resolveUnknown();
      }));
      go.countDown();
      for (Future<Integer> f : fs) f.get();
      pool.shutdown();
      assertThat(tx(id).status()).isEqualTo(FundTxStatus.MANUAL);
      assertThat(dupMails(id)).as("第 " + round + " 轮只 1 封").isEqualTo(1);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'fund_tx' AND object_id = ? AND action = '资金单状态变更'"
          + " AND after_json->>'$.status' = 'MANUAL'", Integer.class, String.valueOf(id))).as("只转一次").isEqualTo(1);
    }
  }

  @Test
  @DisplayName("互转第二段状态不明、按单号查到 2 笔：子单不记完成、转待人工、发提醒；父单不推进（还是处理中）")
  void accountTransferChildDuplicate() {
    long c = customer();
    long parent = order(c, "TRANSFER_PARENT", null, null, "PROCESSING", "100.00");
    long child = order(c, "TRANSFER_CHILD", 2, parent, "UNKNOWN", "100.00");
    mt5Has(child, "100.00", "100.00");
    accountTransfers.resolveRound();
    assertThat(tx(child).status()).isEqualTo(FundTxStatus.MANUAL);
    assertThat(tx(child).reason()).startsWith("MT5 同单号多笔").contains("D-" + child + "-2");
    assertThat(tx(child).mt5Deal()).isNull();
    assertThat(tx(parent).status()).as("父单不推进").isEqualTo(FundTxStatus.PROCESSING);
    assertThat(dupMails(child)).isEqualTo(1);
    accountTransfers.resolveRound();
    assertThat(dupMails(child)).as("下一轮不重发").isEqualTo(1);
  }

  @Test
  @DisplayName("恢复后发待发划转：MT5 已有同单号 2 笔 → 不发、不记完成，转待人工（清掉待核对标记、高危审计写明多笔）、发提醒；MT5 0 次")
  void restoreResumeDuplicate() {
    long id = order(customer(), "WALLET_TO_MT5", null, null, "PENDING", "30.00");
    jdbc.update("UPDATE fund_tx SET restore_check = 'PENDING_CHECK' WHERE id = ?", id);
    mt5Has(id, "30.00", "30.00");
    assertThat(transfers.resumeAfterRestore(id)).isEqualTo(TransferService.Resumed.MANUAL);
    assertThat(tx(id).status()).isEqualTo(FundTxStatus.MANUAL);
    assertThat(jdbc.queryForObject("SELECT restore_check FROM fund_tx WHERE id = ?", String.class, id)).isEqualTo("NONE");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action = '恢复确认后转人工' AND object_id = ? AND high_risk = 1 AND reason LIKE '%同单号多笔%'",
        Integer.class, String.valueOf(id))).isEqualTo(1);
    assertThat(gateway.send.get()).as("不发").isZero();
    assertThat(dupMails(id)).isEqualTo(1);
  }

  /** 一个写发件箱就抛错的 TransferService（其余同 setUp 那个）：证明提醒和转人工在同一事务（提醒写不进去整个回滚） */
  TransferService failingMailTransfers() {
    app.crm.notify.api.TemplateMailer bad = org.mockito.Mockito.spy(mailer);
    org.mockito.Mockito.doThrow(new org.springframework.dao.DataAccessResourceFailureException("发件箱写失败（测试注入）")).when(bad)
        .alertList(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    return new TransferService(jdbc, funds, wallets, mt, gateway, customers, docNo, audit, clock, txm, alertRecipients, bad, restoreGate, sysParams,
        restrictions, mtAlerts);
  }

  long manualAudits(long id) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action = '恢复确认后转人工' AND object_id = ?", Long.class, String.valueOf(id));
  }

  @Test
  @DisplayName("#346 审查 crm-review#76 🟡2：恢复后发划转，同单号 2 笔 → 提醒和转待人工同一事务：发件箱写失败 → 整个回滚（还是待发、标记还在、没有转人工审计、"
      + "没有提醒）；下一轮正常了才转、发 1 封")
  void restoreResumeDuplicateAlertSameTx() {
    long id = order(customer(), "WALLET_TO_MT5", null, null, "PENDING", "30.00");
    jdbc.update("UPDATE fund_tx SET restore_check = 'PENDING_CHECK' WHERE id = ?", id);
    mt5Has(id, "30.00", "30.00");
    TransferService bad = failingMailTransfers();
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> bad.resumeAfterRestore(id))
        .isInstanceOf(org.springframework.dao.DataAccessResourceFailureException.class);
    assertThat(tx(id).status()).isEqualTo(FundTxStatus.PENDING);
    assertThat(jdbc.queryForObject("SELECT restore_check FROM fund_tx WHERE id = ?", String.class, id)).isEqualTo("PENDING_CHECK");
    assertThat(manualAudits(id)).isZero();
    assertThat(dupMails(id)).isZero();
    assertThat(transfers.resumeAfterRestore(id)).isEqualTo(TransferService.Resumed.MANUAL);
    assertThat(dupMails(id)).isEqualTo(1);
    assertThat(manualAudits(id)).isEqualTo(1);
    assertThat(gateway.send.get()).as("不发").isZero();
  }

  int queryFailMails(long id) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE to_addr = ? AND subject LIKE ?", Integer.class, to,
        "%高级%恢复后查 MT5 连续 % 次失败，转待人工%" + tx(id).txNo() + "%");
  }

  @Test
  @DisplayName("#346 审查 crm-review#76 🟡2：恢复后发划转，按单号查 MT5 连续 3 轮失败 → 转待人工并发 1 封高级提醒（和转人工同一事务：发件箱写失败整个回滚，"
      + "还是待发、下一轮再转）；之后不再发、不重发提醒；MT5 0 次")
  void restoreResumeQueryFailsAlerts() {
    long id = order(customer(), "WALLET_TO_MT5", null, null, "PENDING", "30.00");
    jdbc.update("UPDATE fund_tx SET restore_check = 'PENDING_CHECK' WHERE id = ?", id);
    gateway.queryError = new app.crm.common.error.BizException(502, "GATEWAY_DEAL_QUERY", "查成交失败");
    assertThat(transfers.resumeAfterRestore(id)).isEqualTo(TransferService.Resumed.RETRY);
    assertThat(transfers.resumeAfterRestore(id)).isEqualTo(TransferService.Resumed.RETRY);
    assertThat(queryFailMails(id)).isZero();
    TransferService bad = failingMailTransfers();
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> bad.resumeAfterRestore(id))
        .isInstanceOf(org.springframework.dao.DataAccessResourceFailureException.class);
    assertThat(tx(id).status()).as("提醒写不进去，转人工一起回滚").isEqualTo(FundTxStatus.PENDING);
    assertThat(jdbc.queryForObject("SELECT restore_check FROM fund_tx WHERE id = ?", String.class, id)).isEqualTo("PENDING_CHECK");
    assertThat(manualAudits(id)).isZero();
    assertThat(transfers.resumeAfterRestore(id)).isEqualTo(TransferService.Resumed.MANUAL);
    assertThat(tx(id).status()).isEqualTo(FundTxStatus.MANUAL);
    assertThat(queryFailMails(id)).isEqualTo(1);
    assertThat(manualAudits(id)).isEqualTo(1);
    assertThat(transfers.resumeAfterRestore(id)).isEqualTo(TransferService.Resumed.SKIPPED);
    assertThat(queryFailMails(id)).as("不重发").isEqualTo(1);
    assertThat(gateway.send.get()).as("不发").isZero();
  }

  @Test
  @DisplayName("第 7 批 B7-4 ⑬（crm-batch-b#5）恢复后发待发划转：MT5 已有同单号 1 笔但金额不一致（30.00 / 31.00）→ 不发、转待人工，"
      + "发 E-43 高级提醒 1 封（标题写两边金额）；再跑一次已不是待发，不重发")
  void restoreResumeMismatchAlerts() {
    long id = order(customer(), "WALLET_TO_MT5", null, null, "PENDING", "30.00");
    jdbc.update("UPDATE fund_tx SET restore_check = 'PENDING_CHECK' WHERE id = ?", id);
    mt5Has(id, "31.00");
    assertThat(transfers.resumeAfterRestore(id)).isEqualTo(TransferService.Resumed.MANUAL);
    assertThat(tx(id).status()).isEqualTo(FundTxStatus.MANUAL);
    assertThat(gateway.send.get()).as("不发").isZero();
    String subject = "%划转金额不一致 30.00 / 31.00%" + tx(id).txNo() + "%";
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE to_addr = ? AND subject LIKE ?", Integer.class, to, subject)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT subject FROM mail_outbox WHERE to_addr = ? AND subject LIKE ?", String.class, to, subject)).contains("高级");
    assertThat(transfers.resumeAfterRestore(id)).isEqualTo(TransferService.Resumed.SKIPPED);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE to_addr = ? AND subject LIKE ?", Integer.class, to, subject)).as("不重发").isEqualTo(1);
  }

  @Test
  @DisplayName("日对账解冻标失败的钱包 → MT5 单前实时查，查到同单号 2 笔：不改判完成、不解冻（继续冻结，结果写明多笔）")
  void reconFailedFrozenDuplicateKept() {
    long id = order(customer(), "WALLET_TO_MT5", null, null, "FAILED", "30.00");
    mt5Has(id, "30.00", "30.00");
    LocalDate day = ServerTime.serverDay(clock.instant());
    TransferRecon.Day d = recon.reconcile(day);
    TransferRecon.Judged j = d.judged().stream().filter(x -> x.txNo().equals(tx(id).txNo())).findFirst().orElseThrow();
    assertThat(j.outcome()).isEqualTo("KEPT");
    assertThat(j.why()).startsWith("MT5 同单号多笔").contains("D-" + id + "-1").contains("D-" + id + "-2");
    assertThat(tx(id).status()).as("不改判完成").isEqualTo(FundTxStatus.FAILED);
    assertThat(jdbc.queryForObject("SELECT unfrozen_at_utc FROM fund_tx WHERE id = ?", LocalDateTime.class, id)).as("不解冻").isNull();
    assertThat(dupMails(id)).as("crm-transfer-child-manual#2：日对账查到多笔也发一封高级提醒").isEqualTo(1);
  }

  @Test
  @DisplayName("crm-transfer-child-manual#2：互转第二段标失败、钱还冻着 → 日对账实时查到同单号 2 笔：子单不改判完成、不解冻（继续冻结，结果写明多笔）、"
      + "父单不推进、发 1 封高级提醒（不调 reconcileSecond）")
  void reconChildFailedFrozenDuplicateKept() {
    long c = customer();
    long parent = order(c, "TRANSFER_PARENT", null, null, "PROCESSING", "100.00");
    long child = order(c, "TRANSFER_CHILD", 2, parent, "FAILED", "100.00");
    mt5Has(child, "100.00", "100.00");
    LocalDate day = ServerTime.serverDay(clock.instant());
    TransferRecon.Day d = recon.reconcile(day);
    TransferRecon.Judged j = d.judged().stream().filter(x -> x.txNo().equals(tx(child).txNo())).findFirst().orElseThrow();
    assertThat(j.outcome()).isEqualTo("KEPT");
    assertThat(j.why()).startsWith("MT5 同单号多笔").contains("D-" + child + "-1").contains("D-" + child + "-2");
    assertThat(tx(child).status()).as("子单不改判完成").isEqualTo(FundTxStatus.FAILED);
    assertThat(tx(child).mt5Deal()).isNull();
    assertThat(jdbc.queryForObject("SELECT unfrozen_at_utc FROM fund_tx WHERE id = ?", LocalDateTime.class, child)).as("不解冻、继续冻结").isNull();
    assertThat(tx(parent).status()).as("父单不推进").isEqualTo(FundTxStatus.PROCESSING);
    assertThat(dupMails(child)).as("发高级提醒").isEqualTo(1);
  }
}
