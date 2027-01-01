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
import app.crm.funds.api.WalletOps;
import app.crm.mtsync.api.MtSync;
import app.crm.restore.api.RestoreGate;
import app.crm.restore.api.RestoreResume;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
import org.springframework.transaction.support.TransactionTemplate;

/**
 * crm-batch-b#6（遗留 B7-4 ①）：恢复确认后发待发的互转子单（{@link AccountTransferService#resumeAfterRestore}，经 {@link TransferRestoreResume}）。
 * 以前有待发、标了待核对的互转子单就挡确认，又没有页面能处理；现在和划转同一套：发前按 CRM# 查 MT5（[建单 − 1 小时, 现在]），
 * 查到 → 认领、按已完成走；查不到 → 认领、发；多笔 / 不同额 / 连续 3 轮查询失败 → 待人工（现有"标完成 / 标失败"能接）。
 *
 * <p>全类共用 1 个客户（钱包动账写只增表 {@code wallet_ledger}，客户删不掉），每个用例看钱包的前后差；资金单、审计等由
 * {@link app.crm.arch.TestRows.CleanupAfterClass} 删。假网关只回本用例的单（{@code onlyListed}）。
 */
@SpringBootTest(properties = {
    "crm.transfer.stale-scan-ms=3600000", "crm.transfer.stale-scan-initial-delay-ms=3600000",
    "crm.transfer.unknown-query-ms=3600000", "crm.transfer.unknown-query-initial-delay-ms=3600000",
    "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-transfer-child-restore"})
@ActiveProfiles("test")
@org.junit.jupiter.api.extension.ExtendWith(app.crm.arch.TestRows.CleanupAfterClass.class)
class TransferChildRestoreDbTest {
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
  @Autowired RestoreGate restoreGate;
  @Autowired app.crm.common.param.SysParams sysParams;
  @Autowired app.crm.risk.api.Restrictions restrictions;
  @Autowired app.crm.mtsync.api.MtAlerts mtAlerts;

  static final AtomicInteger SEQ = new AtomicInteger(700);
  /** 全类共用的客户（钱包 100.00） */
  static Long shared;

  TransferDbTest.MutableClock clock;
  TransferDbTest.FakeGateway gateway;
  TransferService transfers;
  AccountTransferService accountTransfers;
  TransferRestoreResume resume;
  String to;

  @BeforeEach
  void setUp() {
    clock = new TransferDbTest.MutableClock();
    gateway = new TransferDbTest.FakeGateway();
    gateway.onlyListed = true;
    build(restoreGate);
    to = "child-rs-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
    jdbc.update("INSERT INTO alert_recipient (category, email, created_at) VALUES ('UNK', ?, UTC_TIMESTAMP(3))", to);
    if (shared == null) {
      String email = "child-rs-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12) + "@example.test";
      long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "互转恢复客户",
          null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 17, 0, 0)));
      jdbc.update("INSERT INTO wallet (customer_id, kind, balance, frozen, debt, created_at, updated_at)"
          + " VALUES (?, 'MAIN', 0, 0, 0, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", id);
      new TransactionTemplate(txm).executeWithoutResult(s -> wallets.credit(id, "MAIN", new BigDecimal("100.00"), null));
      shared = id;
    }
  }

  void build(RestoreGate gate) {
    transfers = new TransferService(jdbc, funds, wallets, mt, gateway, customers, docNo, audit, clock, txm, alertRecipients, mailer, gate, sysParams,
        restrictions, mtAlerts);
    accountTransfers = new AccountTransferService(jdbc, funds, wallets, mt, gateway, customers, docNo, transfers, clock, txm, audit, mtAlerts);
    resume = new TransferRestoreResume(transfers, accountTransfers, funds);
  }

  @AfterEach
  void dropRecipient() {
    jdbc.update("DELETE FROM alert_recipient WHERE email = ?", to);
  }

  // ------------------------------------------------------------------ 造数

  static final long A = 9_310_001L;
  static final long B = 9_310_002L;

  String no() {
    return DocNo.format(DocNo.Type.TRF, ServerTime.serverDay(clock.instant()), SEQ.getAndIncrement() * 1000 + (int) (Math.random() * 999));
  }

  long insert(String type, String status, long login, long toLogin, Integer leg, Long parent, String amount, boolean pendingCheck) {
    String no = no();
    LocalDateTime at = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, login, to_login, amount, wallet_kind, leg, parent_tx_id, sent_at_utc, restore_check,"
        + " created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, 'MAIN', ?, ?, ?, ?, ?, ?)", no, type, status, shared, login, toLogin, new BigDecimal(amount), leg, parent,
        "DONE".equals(status) ? at : null, pendingCheck ? "PENDING_CHECK" : "NONE", at, at);
    return jdbc.queryForObject("SELECT id FROM fund_tx WHERE tx_no = ?", Long.class, no);
  }

  /** 父单（处理中）+ 待发、标了待核对的第一段；返回 {父单, 第一段} */
  long[] pendingFirst(String amount) {
    long parent = insert("TRANSFER_PARENT", "PROCESSING", A, B, null, null, amount, false);
    long first = insert("TRANSFER_CHILD", "PENDING", A, B, 1, parent, amount, true);
    return new long[] {parent, first};
  }

  /** 父单 + 已完成的第一段 + 待发、标了待核对的第二段（钱已冻结，同建第二段时）；返回 {父单, 第二段} */
  long[] pendingSecond(String amount) {
    long parent = insert("TRANSFER_PARENT", "PROCESSING", A, B, null, null, amount, false);
    insert("TRANSFER_CHILD", "DONE", A, B, 1, parent, amount, false);
    long second = insert("TRANSFER_CHILD", "PENDING", B, A, 2, parent, amount, true);
    new TransactionTemplate(txm).executeWithoutResult(s -> wallets.freeze(shared, "MAIN", new BigDecimal(amount), second));
    return new long[] {parent, second};
  }

  FundTx tx(long id) {
    return funds.byId(id);
  }

  String restoreCheck(long id) {
    return jdbc.queryForObject("SELECT restore_check FROM fund_tx WHERE id = ?", String.class, id);
  }

  /** 第一段完成时建的第二段（没有返回 null） */
  FundTx secondOf(long parent) {
    List<Long> ids = jdbc.queryForList("SELECT id FROM fund_tx WHERE parent_tx_id = ? AND leg = 2", Long.class, parent);
    return ids.isEmpty() ? null : tx(ids.get(0));
  }

  void mt5Has(long id, String... profits) {
    List<Map<String, Object>> deals = new ArrayList<>();
    for (int i = 0; i < profits.length; i++) deals.add(Map.of("ticket", "D-" + id + "-" + (i + 1), "action", 2, "profit", profits[i]));
    gateway.dealsFor.put(DocNo.mt5Comment(tx(id).txNo()), deals);
  }

  void mt5Empty(long id) {
    gateway.dealsFor.put(DocNo.mt5Comment(tx(id).txNo()), List.of());
  }

  WalletOps.State wallet() {
    return wallets.read(shared, "MAIN");
  }

  /** 发到 MT5 的、备注是这张单的次数 */
  long sends(long id) {
    String c = DocNo.mt5Comment(tx(id).txNo());
    synchronized (gateway.calls) {
      return gateway.calls.stream().filter(x -> x.contains(":" + c + ":")).count();
    }
  }

  int manualAudits(long id) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action = '恢复确认后转人工' AND object_id = ? AND high_risk = 1", Integer.class,
        String.valueOf(id));
  }

  // ------------------------------------------------------------------ 用例

  @Test
  @DisplayName("确认前的清单：待发、标了待核对的互转子单列进\"待发的划转\"组等确认后执行，不再挡确认（blockers 为空）")
  void listedNotBlocking() {
    long[] p = pendingFirst("10.00");
    assertThat(resume.waiting()).extracting(RestoreResume.Item::id).contains(p[1]);
    assertThat(resume.blockers()).isEmpty();
    // 收尾：转失败，别留给后面的用例
    jdbc.update("UPDATE fund_tx SET status = 'FAILED', restore_check = 'NONE' WHERE id IN (?, ?)", p[0], p[1]);
  }

  @Test
  @DisplayName("第一段 MT5 已有（备份后扣过 A）：不再发第一段，按已完成入账、冻结、建第二段并照常发出第二段；第二段完成 → 父单完成；钱包前后不变")
  void firstFoundThenSecondSent() {
    WalletOps.State before = wallet();
    long[] p = pendingFirst("30.00");
    mt5Has(p[1], "-30.00");
    assertThat(resume.run(p[1])).isEqualTo(RestoreResume.Result.DONE);
    assertThat(tx(p[1]).status()).isEqualTo(FundTxStatus.DONE);
    assertThat(tx(p[1]).mt5Deal()).isEqualTo("D-" + p[1] + "-1");
    assertThat(restoreCheck(p[1])).as("认领时清掉待核对").isEqualTo("NONE");
    assertThat(sends(p[1])).as("第一段不再发").isZero();
    FundTx second = secondOf(p[0]);
    assertThat(second).as("第一段完成时建了第二段").isNotNull();
    assertThat(sends(second.id())).as("第二段照常发了一次").isEqualTo(1);
    assertThat(gateway.calls).anyMatch(c -> c.equals(B + ":30.00:" + DocNo.mt5Comment(second.txNo()) + ":false"));
    assertThat(second.status()).isEqualTo(FundTxStatus.DONE);
    assertThat(tx(p[0]).status()).isEqualTo(FundTxStatus.DONE);
    WalletOps.State after = wallet();
    assertThat(after.balance()).as("入账 30、结算冻结 30").isEqualByComparingTo(before.balance());
    assertThat(after.frozen()).isEqualByComparingTo(before.frozen());
  }

  @Test
  @DisplayName("第一段 MT5 查不到：认领后照常发第一段（从 A 扣，查保证金），完成后建第二段并发出，父单完成")
  void firstNotFoundSent() {
    long[] p = pendingFirst("20.00");
    mt5Empty(p[1]);
    assertThat(resume.run(p[1])).isEqualTo(RestoreResume.Result.SENT);
    assertThat(gateway.calls).anyMatch(c -> c.equals(A + ":-20.00:" + DocNo.mt5Comment(tx(p[1]).txNo()) + ":true"));
    assertThat(sends(p[1])).isEqualTo(1);
    assertThat(tx(p[1]).status()).isEqualTo(FundTxStatus.DONE);
    assertThat(restoreCheck(p[1])).isEqualTo("NONE");
    assertThat(secondOf(p[0]).status()).isEqualTo(FundTxStatus.DONE);
    assertThat(tx(p[0]).status()).isEqualTo(FundTxStatus.DONE);
  }

  @Test
  @DisplayName("第二段 MT5 已有：不再发，结算冻结、父单完成；第二段 MT5 查不到：照常发（给 B 加）")
  void secondFoundOrSent() {
    WalletOps.State before = wallet();
    long[] found = pendingSecond("15.00");
    mt5Has(found[1], "15.00");
    assertThat(resume.run(found[1])).isEqualTo(RestoreResume.Result.DONE);
    assertThat(sends(found[1])).isZero();
    assertThat(tx(found[1]).status()).isEqualTo(FundTxStatus.DONE);
    assertThat(tx(found[0]).status()).isEqualTo(FundTxStatus.DONE);
    assertThat(wallet().frozen()).as("冻结已结算").isEqualByComparingTo(before.frozen());
    assertThat(wallet().balance()).isEqualByComparingTo(before.balance().subtract(new BigDecimal("15.00")));

    long[] sent = pendingSecond("5.00");
    mt5Empty(sent[1]);
    assertThat(resume.run(sent[1])).isEqualTo(RestoreResume.Result.SENT);
    assertThat(gateway.calls).anyMatch(c -> c.equals(B + ":5.00:" + DocNo.mt5Comment(tx(sent[1]).txNo()) + ":false"));
    assertThat(tx(sent[1]).status()).isEqualTo(FundTxStatus.DONE);
    assertThat(tx(sent[0]).status()).isEqualTo(FundTxStatus.DONE);
    // 把这两笔加回钱包，后面的用例照旧从 100 起看差
    new TransactionTemplate(txm).executeWithoutResult(s -> wallets.credit(shared, "MAIN", new BigDecimal("20.00"), null));
  }

  @Test
  @DisplayName("同单号 2 笔 / 同号不同额：不发、不记完成，转待人工（清标记、高危审计），父单还是处理中——现有\"标完成 / 标失败\"能接（子单待人工、父单处理中）")
  void duplicateOrMismatchToManual() {
    long[] dup = pendingFirst("12.00");
    mt5Has(dup[1], "-12.00", "-12.00");
    assertThat(resume.run(dup[1])).isEqualTo(RestoreResume.Result.FAILED);
    assertThat(tx(dup[1]).status()).isEqualTo(FundTxStatus.MANUAL);
    assertThat(restoreCheck(dup[1])).isEqualTo("NONE");
    assertThat(manualAudits(dup[1])).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT reason FROM audit_log WHERE action = '恢复确认后转人工' AND object_id = ?", String.class, String.valueOf(dup[1])))
        .contains("同单号多笔");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE to_addr = ? AND subject LIKE ?", Integer.class, to,
        "%同一单号有 2 笔%" + tx(dup[1]).txNo() + "%")).as("多笔发高级提醒").isEqualTo(1);
    assertThat(sends(dup[1])).isZero();
    assertThat(tx(dup[0]).status()).isEqualTo(FundTxStatus.PROCESSING);
    assertThat(secondOf(dup[0])).as("没建第二段").isNull();

    long[] mis = pendingSecond("8.00");
    mt5Has(mis[1], "9.00");
    assertThat(resume.run(mis[1])).isEqualTo(RestoreResume.Result.FAILED);
    assertThat(tx(mis[1]).status()).isEqualTo(FundTxStatus.MANUAL);
    assertThat(sends(mis[1])).isZero();
    assertThat(tx(mis[0]).status()).isEqualTo(FundTxStatus.PROCESSING);
    assertThat(resume.run(mis[1])).as("再跑一轮：已不是待发，跳过").isEqualTo(RestoreResume.Result.SKIPPED);
    // 收尾：放掉第二段冻着的钱
    new TransactionTemplate(txm).executeWithoutResult(s -> wallets.unfreeze(shared, "MAIN", new BigDecimal("8.00"), mis[1]));
    jdbc.update("UPDATE fund_tx SET status = 'FAILED' WHERE id IN (?, ?, ?, ?)", dup[0], dup[1], mis[0], mis[1]);
  }

  @Test
  @DisplayName("划转行为不变（查 MT5 抽成公共方法后）：钱包 → MT5 同号不同额 → 待人工、不发；MT5 → 钱包查到 → 按已完成、不发；两种都经同一个清单、同一个 run")
  void walletTransfersUnchanged() {
    long w2m = insert("WALLET_TO_MT5", "PENDING", A, 0, null, null, "30.00", true);
    jdbc.update("UPDATE fund_tx SET to_login = NULL WHERE id = ?", w2m);
    mt5Has(w2m, "31.00");
    assertThat(resume.waiting()).extracting(RestoreResume.Item::id).contains(w2m);
    assertThat(resume.run(w2m)).isEqualTo(RestoreResume.Result.FAILED);
    assertThat(tx(w2m).status()).isEqualTo(FundTxStatus.MANUAL);
    assertThat(manualAudits(w2m)).isEqualTo(1);
    assertThat(sends(w2m)).isZero();
    WalletOps.State before = wallet();
    long m2w = insert("MT5_TO_WALLET", "PENDING", A, 0, null, null, "4.00", true);
    jdbc.update("UPDATE fund_tx SET to_login = NULL WHERE id = ?", m2w);
    mt5Has(m2w, "-4.00");
    assertThat(resume.run(m2w)).isEqualTo(RestoreResume.Result.DONE);
    assertThat(tx(m2w).status()).isEqualTo(FundTxStatus.DONE);
    assertThat(sends(m2w)).isZero();
    assertThat(wallet().balance()).as("MT5 → 钱包按已完成入账").isEqualByComparingTo(before.balance().add(new BigDecimal("4.00")));
    new TransactionTemplate(txm).executeWithoutResult(st -> wallets.freeze(shared, "MAIN", new BigDecimal("4.00"), m2w));
    new TransactionTemplate(txm).executeWithoutResult(st -> wallets.settleFrozen(shared, "MAIN", new BigDecimal("4.00"), m2w));
    jdbc.update("UPDATE fund_tx SET status = 'FAILED' WHERE id = ?", w2m);
  }

  @Test
  @DisplayName("查 MT5 失败：前两轮不动（RETRY、仍待发、标记还在），第 3 轮转待人工；一次都没发")
  void queryFailsThreeTimes() {
    long[] p = pendingFirst("7.00");
    gateway.queryError = new RuntimeException("用例：MT5 查询失败");
    assertThat(resume.run(p[1])).isEqualTo(RestoreResume.Result.RETRY);
    assertThat(resume.run(p[1])).isEqualTo(RestoreResume.Result.RETRY);
    assertThat(tx(p[1]).status()).isEqualTo(FundTxStatus.PENDING);
    assertThat(restoreCheck(p[1])).isEqualTo("PENDING_CHECK");
    assertThat(resume.run(p[1])).isEqualTo(RestoreResume.Result.FAILED);
    assertThat(tx(p[1]).status()).isEqualTo(FundTxStatus.MANUAL);
    assertThat(manualAudits(p[1])).isEqualTo(1);
    gateway.queryError = null;
    assertThat(sends(p[1])).isZero();
    jdbc.update("UPDATE fund_tx SET status = 'FAILED' WHERE id IN (?, ?)", p[0], p[1]);
  }

  @Test
  @DisplayName("恢复数据还没确认（RestoreGate 待确认）：查到了也不认领、不发，单子留在待发、标记还在")
  void notBeforeConfirm() {
    RestoreGate pending = org.mockito.Mockito.mock(RestoreGate.class);
    org.mockito.Mockito.when(pending.pending()).thenReturn(true);
    build(pending);
    long[] p = pendingFirst("6.00");
    mt5Empty(p[1]);
    assertThat(resume.run(p[1])).isEqualTo(RestoreResume.Result.SKIPPED);
    assertThat(tx(p[1]).status()).isEqualTo(FundTxStatus.PENDING);
    assertThat(restoreCheck(p[1])).isEqualTo("PENDING_CHECK");
    assertThat(sends(p[1])).isZero();
    jdbc.update("UPDATE fund_tx SET status = 'FAILED', restore_check = 'NONE' WHERE id IN (?, ?)", p[0], p[1]);
  }

  @Test
  @DisplayName("两轮同时跑同一张第一段（真并发：两边都查完 MT5 才一起去认领）：只有一边认领、发了一次第一段和一次第二段，另一边 SKIPPED")
  void twoRoundsAtOnce() throws Exception {
    CyclicBarrier bothQueried = new CyclicBarrier(2);
    TransferDbTest.FakeGateway racing = new TransferDbTest.FakeGateway() {
      @Override
      public List<Map<String, Object>> findBalanceDeals(long login, String remark, Instant fromUtc, Instant toUtc) {
        List<Map<String, Object>> r = super.findBalanceDeals(login, remark, fromUtc, toUtc);
        try {
          bothQueried.await(20, TimeUnit.SECONDS); // 两边都拿到"查不到"之后再一起去认领
        } catch (Exception e) {
          throw new IllegalStateException(e);
        }
        return r;
      }

      @Override
      public synchronized app.crm.mtsync.api.GatewayResult tradeBalance(long login, BigDecimal signedAmount, String comment, boolean checkMargin) {
        return super.tradeBalance(login, signedAmount, comment, checkMargin);
      }
    };
    racing.onlyListed = true;
    gateway = racing;
    build(restoreGate);
    long[] p = pendingFirst("9.00");
    mt5Empty(p[1]);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<RestoreResume.Result> x = pool.submit(() -> resume.run(p[1]));
      Future<RestoreResume.Result> y = pool.submit(() -> resume.run(p[1]));
      List<RestoreResume.Result> rs = List.of(x.get(60, TimeUnit.SECONDS), y.get(60, TimeUnit.SECONDS));
      assertThat(rs).containsExactlyInAnyOrder(RestoreResume.Result.SENT, RestoreResume.Result.SKIPPED);
    } finally {
      pool.shutdownNow();
    }
    assertThat(sends(p[1])).as("第一段只发一次").isEqualTo(1);
    FundTx second = secondOf(p[0]);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE parent_tx_id = ? AND leg = 2", Integer.class, p[0])).as("只建一张第二段").isEqualTo(1);
    assertThat(sends(second.id())).as("第二段只发一次").isEqualTo(1);
    assertThat(tx(p[0]).status()).isEqualTo(FundTxStatus.DONE);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_id = ? AND action LIKE '%状态%' AND reason = '恢复确认后发送到 MT5'",
        Integer.class, String.valueOf(p[1]))).as("认领只记一次").isLessThanOrEqualTo(1);
  }
}
