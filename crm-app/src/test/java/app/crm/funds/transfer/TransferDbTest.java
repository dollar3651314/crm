package app.crm.funds.transfer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.admin.api.AdminContext;
import app.crm.common.audit.Audit;
import app.crm.common.docno.DocNoAllocator;
import app.crm.common.error.BizException;
import app.crm.customer.api.Customers;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxStatus;
import app.crm.funds.api.FundTxType;
import app.crm.funds.api.NewFundTx;
import app.crm.funds.api.WalletOps;
import app.crm.mtsync.api.GatewayResult;
import app.crm.mtsync.api.MtGatewayClient;
import app.crm.mtsync.api.MtSync;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** B3-5：钱包 ↔ MT5 划转的主流程、状态不明、最多可转、请求编号并发。 */
@SpringBootTest(properties = {
    "crm.transfer.stale-scan-ms=3600000", "crm.transfer.stale-scan-initial-delay-ms=3600000",
    "crm.transfer.unknown-query-ms=3600000", "crm.transfer.unknown-query-initial-delay-ms=3600000",
    "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-transfer-db"})
@ActiveProfiles("test")
class TransferDbTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired FundTxService funds;
  @Autowired WalletOps wallets;
  @Autowired MtSync mt;
  @Autowired Customers customers;
  @Autowired app.crm.alert.api.AlertRecipients alertRecipients;
  @Autowired app.crm.mtsync.api.MtAlerts mtAlerts;
  @Autowired app.crm.notify.api.TemplateMailer mailer;
  @Autowired DocNoAllocator docNo;
  @Autowired Audit audit;
  @Autowired PlatformTransactionManager txm;
  @Autowired Clock appClock;
  @Autowired app.crm.restore.api.RestoreGate restoreGate;
  @Autowired app.crm.common.param.SysParams sysParams;
  @Autowired app.crm.risk.api.Restrictions restrictions;

  MutableClock clock;
  FakeGateway gateway;
  TransferService transfers;

  static class MutableClock extends Clock {
    volatile Instant now = Instant.parse("2026-12-17T06:00:00Z");
    @Override public ZoneId getZone() { return ZoneOffset.UTC; }
    @Override public Clock withZone(ZoneId zone) { return this; }
    @Override public Instant instant() { return now; }
    void plusSeconds(long s) { now = now.plusSeconds(s); }
  }

  static class FakeGateway extends MtGatewayClient {
    static final long TICKET = 9001001L;
    private static final JsonNode DONE_ANSWER = JsonMapper.builder().build().valueToTree(Map.of("ticket", TICKET));
    boolean connected = true;
    GatewayResult result = new GatewayResult("DONE", "0", DONE_ANSWER, false, false);
    BigDecimal balance = new BigDecimal("100.00");
    BigDecimal marginFree = new BigDecimal("100.00");
    List<Map<String, Object>> deals = new ArrayList<>();
    /** crm-fund-dup-detect#1：按备注单独给的回包（有就用它，没有用 deals）——只让本用例的单查到多笔，不波及库里别的状态不明单 */
    final Map<String, List<Map<String, Object>>> dealsFor = new java.util.concurrent.ConcurrentHashMap<>();
    /** 为真时备注不在 dealsFor 里就按"查询失败"抛（调用方保持现状）——全库扫描的任务不去动别的类留下的单 */
    volatile boolean onlyListed;
    RuntimeException queryError;
    final List<String> calls = new ArrayList<>();
    final AtomicInteger send = new AtomicInteger();

    FakeGateway() { super("", "", Duration.ofSeconds(1), Duration.ofSeconds(1)); }

    @Override public boolean connected() { return connected; }
    @Override public LiveAccount liveAccount(long login) {
      return new LiveAccount(login, balance, BigDecimal.ZERO, balance, BigDecimal.ZERO, marginFree);
    }
    @Override public GatewayResult tradeBalance(long login, BigDecimal signedAmount, String comment, boolean checkMargin) {
      send.incrementAndGet();
      calls.add(login + ":" + signedAmount.toPlainString() + ":" + comment + ":" + checkMargin);
      return result;
    }
    @Override public List<Map<String, Object>> findBalanceDeals(long login, String remark, Instant fromUtc, Instant toUtc) {
      if (queryError != null) throw queryError;
      List<Map<String, Object>> listed = dealsFor.get(remark);
      if (listed == null && onlyListed) throw new BizException(502, "GATEWAY_DEAL_QUERY", "用例：这张单不是本用例的，按查询失败处理");
      return listed != null ? listed : deals;
    }
  }

  @BeforeEach
  void setUp() {
    clock = new MutableClock();
    gateway = new FakeGateway();
    transfers = new TransferService(jdbc, funds, wallets, mt, gateway, customers, docNo, audit, clock, txm, alertRecipients, mailer, restoreGate, sysParams, restrictions, mtAlerts);
  }

  private long customer() {
    String email = "tr-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12) + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "划转客户",
        null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 17, 0, 0)));
    jdbc.update("INSERT INTO wallet (customer_id, kind, balance, frozen, debt, created_at, updated_at)"
        + " VALUES (?, 'MAIN', 0, 0, 0, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", id);
    new TransactionTemplate(txm).executeWithoutResult(s -> wallets.credit(id, "MAIN", new BigDecimal("100.00"), null));
    return id;
  }

  private long account(long customerId, long login) {
    jdbc.update("DELETE FROM mt_account WHERE login=?", login);
    jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at)"
        + " VALUES (?, ?, 'real\\\\standard', 100, 0, 0, 'ACTIVE', UTC_TIMESTAMP(3))", login, customerId);
    return login;
  }

  private AdminContext staff() {
    return staffWith("ZJ-01", "ZJ-04");
  }

  /** 角色代码写 fn：sa 是超管，按代码判断拥有全部权限点，has() 恒真 */
  private static AdminContext staffWith(String... perms) {
    return new AdminContext(1L, "财务", "finance@example.test", "fn", Set.of(perms), "127.0.0.1", "x", false, "ALL");
  }

  @Autowired FundManualTodoSource manualTodo;

  @Test
  @DisplayName("AC-06-02 钱包 → MT5 成功：建单 PENDING → 冻结 → 发送 → 结算，余额减少、流水 2 条、站内信 1 条")
  void walletToMt5Done() {
    long c = customer();
    long login = account(c, 9001001L);
    FundTx tx = transfers.walletToMt5(c, login, new BigDecimal("30.00"), "w2m-" + UUID.randomUUID());
    assertThat(tx.status()).isEqualTo(FundTxStatus.DONE);
    assertThat(tx.mt5Deal()).isEqualTo(String.valueOf(FakeGateway.TICKET));
    assertThat(tx.amount()).isEqualByComparingTo("30.00");
    assertThat(tx.sentAtUtc()).isNotNull();
    assertThat(wallets.read(c, "MAIN").balance()).isEqualByComparingTo("70.00");
    assertThat(wallets.read(c, "MAIN").frozen()).isEqualByComparingTo("0.00");
    assertThat(jdbc.queryForList("SELECT kind FROM wallet_ledger WHERE fund_tx_id=? ORDER BY id", String.class, tx.id()))
        .containsExactly("FREEZE", "SETTLE");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id=? AND event='E-16'", Integer.class, c))
        .isEqualTo(1);
    assertThat(gateway.calls).hasSize(1).allMatch(x -> x.contains(":30.00:CRM#W2M-") && x.endsWith(":false"));
  }

  @Test
  @DisplayName("AC-06-56 Budi 被限制出金：钱包 → 5100231 划 100.00 照常完成")
  void withdrawalRestrictionDoesNotBlockTransfer() {
    long c = customer();
    jdbc.update("INSERT INTO restriction (customer_id, type, status, reason, added_by_type, added_by_name, added_at_utc, created_at, updated_at)"
        + " VALUES (?, 'WITHDRAWAL', 'ACTIVE', '核查', 'STAFF', '风控', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", c);
    long login = account(c, 5100231L);
    FundTx tx = transfers.walletToMt5(c, login, new BigDecimal("100.00"), "w2m-risk-" + UUID.randomUUID());
    assertThat(tx.status()).isEqualTo(FundTxStatus.DONE);
    assertThat(wallets.read(c, "MAIN").balance()).isEqualByComparingTo("0.00");
    assertThat(wallets.read(c, "MAIN").frozen()).isEqualByComparingTo("0.00");
  }

  @Test
  @DisplayName("AC-05-68 补单 24 小时只限出金：钱包 → MT5 划转照常完成")
  void makeupHoldDoesNotBlockWalletToMt5() {
    long c = customer();
    long login = account(c, 5100232L);
    new TransactionTemplate(txm).execute(s2 -> { wallets.credit(c, "MAIN", new BigDecimal("9900.00"), null); return null; });
    FundTx makeup = funds.createInTx(NewFundTx.of(FundTxType.ADJUSTMENT).customer(c).walletKind("MAIN")
        .amount(new BigDecimal("1000.00")).actor(Audit.Actor.system()).txNo("ADJ-" + UUID.randomUUID().toString().substring(0, 12)));
    new TransactionTemplate(txm).execute(s2 -> { wallets.credit(c, "MAIN", new BigDecimal("1000.00"), makeup.id()); return null; });
    jdbc.update("UPDATE fund_tx SET makeup=1 WHERE id=?", makeup.id());

    FundTx moved = transfers.walletToMt5(c, login, new BigDecimal("1000.00"), "w2m-makeup-" + UUID.randomUUID());
    assertThat(moved.status()).isEqualTo(FundTxStatus.DONE);
    assertThat(wallets.read(c, "MAIN").balance()).isEqualByComparingTo("10000.00");
    assertThat(wallets.read(c, "MAIN").frozen()).isEqualByComparingTo("0.00");
  }

  @Test
  @DisplayName("AC-06-03 钱包 → MT5 明确拒绝：解冻、失败·单号作废，余额回到 100，流水 FREEZE/UNFREEZE")
  void walletToMt5Refused() {
    long c = customer();
    long login = account(c, 9001002L);
    gateway.result = new GatewayResult("REFUSED", "10019", null, false, false);
    FundTx tx = transfers.walletToMt5(c, login, new BigDecimal("40.00"), "w2m-r-" + UUID.randomUUID());
    assertThat(tx.status()).isEqualTo(FundTxStatus.FAILED_VOID);
    assertThat(wallets.read(c, "MAIN").balance()).isEqualByComparingTo("100.00");
    assertThat(wallets.read(c, "MAIN").frozen()).isEqualByComparingTo("0.00");
    assertThat(jdbc.queryForList("SELECT kind FROM wallet_ledger WHERE fund_tx_id=? ORDER BY id", String.class, tx.id()))
        .containsExactly("FREEZE", "UNFREEZE");
  }

  @Test
  @DisplayName("AC-06-61 发出后停在处理中超过 30 秒：扫描改成状态不明并记 unknown_at_utc（P12）")
  void markStaleProcessingUnknown() {
    long c = customer();
    long login = account(c, 9001013L);
    FundTx tx = funds.createInTx(NewFundTx.of(FundTxType.WALLET_TO_MT5).customer(c).login(login)
        .amount(new BigDecimal("5.00")).walletKind("MAIN").actor(Audit.Actor.system()).txNo("W2M-T-" + UUID.randomUUID().toString().substring(0, 8)));
    assertThat(transfers.claim(tx.id())).isTrue();
    assertThat(funds.byId(tx.id()).status()).isEqualTo(FundTxStatus.PROCESSING);
    clock.plusSeconds(31);
    assertThat(transfers.markStaleUnknown()).isEqualTo(1);
    FundTx after = funds.byId(tx.id());
    assertThat(after.status()).isEqualTo(FundTxStatus.UNKNOWN);
    assertThat(after.unknownAtUtc()).isNotNull();
  }

  @Test
  @DisplayName("AC-06-06 状态不明下一轮按单号查也失败：保持 UNKNOWN、不重发")
  void resolveUnknownQueryFailureKeepsUnknown() {
    long c = customer();
    long login = account(c, 9001014L);
    gateway.result = new GatewayResult("UNKNOWN", "TIMEOUT", null, false, false);
    FundTx tx = transfers.walletToMt5(c, login, new BigDecimal("8.00"), "qfail-" + UUID.randomUUID());
    int sent = gateway.send.get();
    gateway.queryError = new BizException(502, "GATEWAY_DEAL_QUERY", "查成交失败");
    transfers.resolveUnknown();
    assertThat(funds.byId(tx.id()).status()).isEqualTo(FundTxStatus.UNKNOWN);
    assertThat(gateway.send.get()).isEqualTo(sent);
  }

  @Test
  @DisplayName("AC-06-62 钱包 → MT5 不明：钱仍冻结、状态 UNKNOWN；30 秒后扫描仍不明，30 分钟无成交转待人工")
  void walletToMt5UnknownThenManual() {
    long c = customer();
    long login = account(c, 9001003L);
    gateway.result = new GatewayResult("UNKNOWN", "TIMEOUT", null, false, false);
    FundTx tx = transfers.walletToMt5(c, login, new BigDecimal("50.00"), "w2m-u-" + UUID.randomUUID());
    assertThat(tx.status()).isEqualTo(FundTxStatus.UNKNOWN);
    assertThat(wallets.read(c, "MAIN").frozen()).isEqualByComparingTo("50.00");
    clock.plusSeconds(31);
    assertThat(transfers.markStaleUnknown()).isZero();
    clock.plusSeconds(30 * 60);
    transfers.resolveUnknown();
    assertThat(funds.byId(tx.id()).status()).isEqualTo(FundTxStatus.MANUAL);
  }

  @Test
  @DisplayName("AC-06-04 / AC-06-55 MT5 → 钱包成功：完成才入账；最多可转 = min(余额, 可用保证金) − 在途")
  void mt5ToWalletDoneAndMax() {
    long c = customer();
    long login = account(c, 9001004L);
    gateway.balance = new BigDecimal("200.00");
    gateway.marginFree = new BigDecimal("150.00");
    assertThat(transfers.max(c, login).max()).isEqualByComparingTo("150.00");
    FundTx tx = transfers.mt5ToWallet(c, login, new BigDecimal("60.00"), "m2w-" + UUID.randomUUID());
    assertThat(tx.status()).isEqualTo(FundTxStatus.DONE);
    assertThat(tx.mt5Deal()).isEqualTo(String.valueOf(FakeGateway.TICKET));
    assertThat(wallets.read(c, "MAIN").balance()).isEqualByComparingTo("160.00");
    assertThat(gateway.calls).singleElement().satisfies(x -> assertThat(x).contains(":-60.00:").endsWith(":true"));
    // 在途：把一笔打到 UNKNOWN，最多可转要减掉
    gateway.result = new GatewayResult("UNKNOWN", "TIMEOUT", null, false, false);
    transfers.mt5ToWallet(c, login, new BigDecimal("20.00"), "m2w-u-" + UUID.randomUUID());
    assertThat(transfers.max(c, login).max()).isEqualByComparingTo("130.00");
  }

  @Test
  @DisplayName("AC-06-08 MT5 → 钱包明确拒绝（10019）：失败、钱包不变、不写流水")
  void mt5ToWalletRefused() {
    long c = customer();
    long login = account(c, 9001005L);
    gateway.result = new GatewayResult("REFUSED", "10019", null, false, false);
    FundTx tx = transfers.mt5ToWallet(c, login, new BigDecimal("10.00"), "m2w-r-" + UUID.randomUUID());
    assertThat(tx.status()).isEqualTo(FundTxStatus.FAILED);
    assertThat(wallets.read(c, "MAIN").balance()).isEqualByComparingTo("100.00");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM wallet_ledger WHERE fund_tx_id=?", Integer.class, tx.id())).isZero();
  }

  @Test
  @DisplayName("AC-06-51 MT5 → 钱包同一请求编号重试：在途占额度时返回原单，不误报超上限")
  void mt5ToWalletDuplicateRetry() {
    long c = customer();
    long login = account(c, 9001008L);
    gateway.balance = new BigDecimal("200.00");
    gateway.marginFree = new BigDecimal("200.00");
    gateway.result = new GatewayResult("UNKNOWN", "TIMEOUT", null, false, false);
    String req = "m2w-dup-" + UUID.randomUUID();
    FundTx first = transfers.mt5ToWallet(c, login, new BigDecimal("150.00"), req);
    assertThat(first.status()).isEqualTo(FundTxStatus.UNKNOWN);
    assertThat(transfers.max(c, login).max()).isEqualByComparingTo("50.00");
    FundTx retry = transfers.mt5ToWallet(c, login, new BigDecimal("150.00"), req);
    assertThat(retry.id()).isEqualTo(first.id());
    assertThat(retry.status()).isEqualTo(FundTxStatus.UNKNOWN);
    assertThat(gateway.calls).hasSize(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id=? AND request_id=?", Integer.class, c, req))
        .isEqualTo(1);
  }

  @Test
  @DisplayName("只能操作自己的账号：别人的 / 不存在 404，不建单")
  void otherAccountNotFound() {
    long c = customer();
    long other = customer();
    long login = account(other, 9001006L);
    long before = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id=?", Long.class, c);
    assertThatThrownBy(() -> transfers.max(c, login)).isInstanceOfSatisfying(BizException.class, e -> assertThat(e.status()).isEqualTo(404));
    assertThatThrownBy(() -> transfers.walletToMt5(c, login, new BigDecimal("1.00"), "x-" + UUID.randomUUID()))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.status()).isEqualTo(404));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id=?", Long.class, c)).isEqualTo(before);
  }

  @Test
  @DisplayName("AC-06-51 同一请求编号 8 线程并发（5 轮）：只建一张单、只冻结一次")
  void duplicateRequestConcurrent() throws Exception {
    long c = customer();
    long login = account(c, 9001007L);
    gateway.result = new GatewayResult("UNKNOWN", "TIMEOUT", null, false, false);
    for (int round = 0; round < 5; round++) {
      String req = "dup-" + UUID.randomUUID();
      long before = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id=? AND request_id=?", Long.class, c, req);
      BigDecimal frozenBefore = wallets.read(c, "MAIN").frozen();
      int sentBefore = gateway.send.get();
      int threads = 8;
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      CountDownLatch start = new CountDownLatch(1);
      List<Future<?>> fs = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        fs.add(pool.submit(() -> {
          start.await();
          try { transfers.walletToMt5(c, login, new BigDecimal("1.00"), req); } catch (BizException ignored) { }
          return null;
        }));
      }
      start.countDown();
      for (Future<?> f : fs) f.get();
      pool.shutdown();
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id=? AND request_id=?", Long.class, c, req))
          .as("只一张").isEqualTo(before + 1);
      assertThat(wallets.read(c, "MAIN").frozen()).as("只冻结一笔").isEqualByComparingTo(frozenBefore.add(new BigDecimal("1.00")));
      assertThat(gateway.send.get()).as("只发一次").isEqualTo(sentBefore + 1);
    }
  }

  @Test
  @DisplayName("AC-06-09 状态不明后按 CRM#单号找到金额一致的成交：改完成、结算冻结、记 deal 号；"
      + "crm-batch-b#1（遗留 资金 B5）：前面积压 200 张以上没人处理的待人工单，也不挤掉这张新的状态不明单")
  void resolveUnknownFindsDeal() {
    long c = customer();
    long login = account(c, 9001009L);
    // 遗留 资金 B5：先造 RESOLVE_BATCH + 1 张更早（id 更小）的待人工单（金额对不上，不会被改），以前合在一个 ORDER BY id LIMIT 200 里会把下面这张挤掉
    String prefix = "TSTMAN" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    List<Object[]> manual = new java.util.ArrayList<>();
    for (int i = 0; i <= TransferService.RESOLVE_BATCH; i++) manual.add(new Object[] {prefix + i, c, login});
    jdbc.batchUpdate("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, login, sent_at_utc, created_at, updated_at)"
        + " VALUES (?, 'WALLET_TO_MT5', 'MANUAL', ?, 1.00, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", manual);
    FundTx after;
    FundTx tx;
    try {
      gateway.result = new GatewayResult("UNKNOWN", "TIMEOUT", null, false, false);
      tx = transfers.walletToMt5(c, login, new BigDecimal("30.00"), "find-" + UUID.randomUUID());
      assertThat(wallets.read(c, "MAIN").frozen()).isEqualByComparingTo("30.00");
      gateway.deals = List.of(Map.of("ticket", "D-9001", "action", 2, "profit", "30.00"));
      transfers.resolveUnknown();
      after = funds.byId(tx.id());
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE tx_no LIKE ? AND status = 'MANUAL'", Integer.class, prefix + "%"))
          .as("金额对不上的待人工单不动").isEqualTo(TransferService.RESOLVE_BATCH + 1);
    } finally {
      jdbc.update("DELETE FROM fund_tx WHERE tx_no LIKE ?", prefix + "%");
    }
    assertThat(after.status()).isEqualTo(FundTxStatus.DONE);
    assertThat(after.mt5Deal()).isEqualTo("D-9001");
    assertThat(wallets.read(c, "MAIN").balance()).isEqualByComparingTo("70.00");
    assertThat(wallets.read(c, "MAIN").frozen()).isEqualByComparingTo("0.00");
  }

  @Test
  @DisplayName("AC-06-60 找到单号但金额不一致：不自动改，直接转待人工（P11）")
  void resolveUnknownAmountMismatchGoesManual() {
    long c = customer();
    long login = account(c, 9001010L);
    gateway.result = new GatewayResult("UNKNOWN", "TIMEOUT", null, false, false);
    FundTx tx = transfers.walletToMt5(c, login, new BigDecimal("30.00"), "mis-" + UUID.randomUUID());
    gateway.deals = List.of(Map.of("ticket", "D-9002", "action", 2, "profit", "31.00"));
    transfers.resolveUnknown();
    FundTx after = funds.byId(tx.id());
    assertThat(after.status()).isEqualTo(FundTxStatus.MANUAL);
    assertThat(wallets.read(c, "MAIN").frozen()).isEqualByComparingTo("30.00");
    assertThat(after.reason()).contains("金额不一致");

    // 资金第 13 条（crm-batch-b#2）：超管自己标完成 → 照常结算，审计标"管理员单人完成"，发一条高级提醒
    try {
      assertThat(transfers.markDone(SA, tx.id(), "超管核过 MT5").get("status")).isEqualTo("DONE");
      assertThat(wallets.read(c, "MAIN").frozen()).isEqualByComparingTo("0.00");
      assertThat(adminAloneMark(tx.id(), "资金单标完成")).startsWith("管理员单人完成");
      assertThat(adminAloneAlerts(tx.txNo())).as("高级提醒一条").isEqualTo(1);
      assertThat(jdbc.queryForObject("SELECT body_zh FROM mt_alert WHERE open_key=?", String.class, "ADMIN_ALONE:" + tx.txNo()))
          .contains("钱包 → MT5").contains("30.00").contains("超管核过 MT5");
    } finally {
      jdbc.update("DELETE FROM mt_alert WHERE open_key = ?", "ADMIN_ALONE:" + tx.txNo());
    }
  }

  @Test
  @DisplayName("E-43（B6-10）找到单号但金额不一致：转待人工的同时发一封高级提醒给提醒邮箱『资金单状态不明』那一类，写明 30.00 / 31.00；下一轮再查到不重发；金额一致的不发")
  void resolveUnknownAmountMismatchAlerts() {
    String to = "b610-unk-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
    String other = "b610-mt5-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
    jdbc.update("INSERT INTO alert_recipient (category, email, created_at) VALUES ('UNK', ?, UTC_TIMESTAMP(3))", to);
    jdbc.update("INSERT INTO alert_recipient (category, email, created_at) VALUES ('MT5', ?, UTC_TIMESTAMP(3))", other);
    String[] manualNo = {""};
    try {
      long c = customer();
      long login = account(c, 9001011L);
      gateway.result = new GatewayResult("UNKNOWN", "TIMEOUT", null, false, false);
      FundTx tx = transfers.walletToMt5(c, login, new BigDecimal("30.00"), "mis43-" + UUID.randomUUID());
      gateway.deals = List.of(Map.of("ticket", "D-9043", "action", 2, "profit", "31.00"));
      transfers.resolveUnknown();
      assertThat(funds.byId(tx.id()).status()).isEqualTo(FundTxStatus.MANUAL);
      // 只数本单的信（resolveUnknown 一轮会处理库里所有状态不明的单，别的用例留下的单也可能对不上、也发）
      List<Map<String, Object>> mails = jdbc.queryForList("SELECT kind, subject, body FROM mail_outbox WHERE to_addr = ? AND subject LIKE ?", to, "%" + tx.txNo() + "%");
      assertThat(mails).hasSize(1);
      assertThat(mails.get(0).get("kind")).isEqualTo("FUND_ALERT");
      assertThat((String) mails.get(0).get("subject")).contains("高级").contains("划转金额不一致 30.00 / 31.00").contains(tx.txNo())
          .contains("Transfer amount mismatch 30.00 / 31.00");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE to_addr = ?", Integer.class, other)).as("别的类别不收").isZero();
      transfers.resolveUnknown();
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE to_addr = ? AND subject LIKE ?", Integer.class, to, "%" + tx.txNo() + "%")).as("已经转待人工，下一轮不重发").isEqualTo(1);

      // 金额一致：照常完成，不发
      FundTx ok = transfers.walletToMt5(c, login, new BigDecimal("20.00"), "ok43-" + UUID.randomUUID());
      gateway.deals = List.of(Map.of("ticket", "D-9044", "action", 2, "profit", "20.00"));
      transfers.resolveUnknown();
      assertThat(funds.byId(ok.id()).status()).isEqualTo(FundTxStatus.DONE);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE to_addr = ? AND subject LIKE ?", Integer.class, to, "%" + ok.txNo() + "%")).as("金额一致不发").isZero();

      // 资金第 13 条（crm-batch-b#2）：待人工那张由超管自己标失败 → 钱仍冻结，审计标"管理员单人完成"，发一条高级提醒
      manualNo[0] = tx.txNo();
      assertThat(transfers.markFailed(SA, tx.id(), "超管核过：MT5 没有").get("status")).isEqualTo("FAILED");
      assertThat(adminAloneMark(tx.id(), "资金单标失败")).startsWith("管理员单人完成");
      assertThat(adminAloneAlerts(tx.txNo())).as("高级提醒一条").isEqualTo(1);
      assertThat(jdbc.queryForObject("SELECT body_zh FROM mt_alert WHERE open_key=?", String.class, "ADMIN_ALONE:" + tx.txNo())).contains("标失败");
    } finally {
      jdbc.update("DELETE FROM alert_recipient WHERE email IN (?, ?)", to, other);
      jdbc.update("DELETE FROM mt_alert WHERE open_key = ?", "ADMIN_ALONE:" + manualNo[0]);
    }
  }

  @Autowired
  app.crm.funds.api.FundsHealth health;

  @Test
  @DisplayName("财务标失败：钱包→MT5 的钱仍冻结、状态 FAILED、写高危审计和站内信")
  void adminMarkFailedKeepsFrozen() {
    long c = customer();
    long login = account(c, 9001011L);
    gateway.result = new GatewayResult("UNKNOWN", "TIMEOUT", null, false, false);
    FundTx tx = transfers.walletToMt5(c, login, new BigDecimal("20.00"), "adm-f-" + UUID.randomUUID());
    clock.plusSeconds(31 * 60);
    transfers.resolveUnknown();
    assertThat(funds.byId(tx.id()).status()).isEqualTo(FundTxStatus.MANUAL);
    // B6-12：首页"划转单待人工核对"跟着资金管理页走 ZJ-01（原来是 KH-17）
    assertThat(manualTodo.items(staffWith("ZJ-01", "ZJ-04"))).as("有 ZJ-01 + ZJ-04 给待办").isNotEmpty();
    assertThat(manualTodo.items(staffWith("KH-17", "ZJ-04"))).as("有 KH-17 没有 ZJ-01 不给").isEmpty();
    Map<String, Object> failed = transfers.markFailed(staff(), tx.id(), "MT5 里没有这笔");
    assertThat(failed.get("status")).isEqualTo("FAILED");
    assertThat(wallets.read(c, "MAIN").balance()).isEqualByComparingTo("100.00");
    assertThat(wallets.read(c, "MAIN").frozen()).isEqualByComparingTo("20.00");
    // B6-7 钱包核对（7.5）：已标失败等日对账的钱包 → MT5 单算"还冻着钱"，冻结 20.00 对得上
    assertThat(health.checkCustomer(c).mismatches()).isEmpty();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type='fund_tx' AND object_id=? AND action='资金单标失败' AND high_risk=1", Integer.class, String.valueOf(tx.id())))
        .isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id=? AND event='E-16'", Integer.class, c))
        .isEqualTo(1);
    assertThat(adminAloneMark(tx.id(), "资金单标失败")).as("财务本人做的不标管理员单人完成（资金第 13 条）").isNull();
    assertThat(adminAloneAlerts(tx.txNo())).as("财务本人做的不发高级提醒").isZero();
  }

  @Test
  @DisplayName("MT5 → 钱包待人工后标失败：钱包不动、不写流水、状态 FAILED")
  void adminMarkFailedMt5ToWallet() {
    long c = customer();
    long login = account(c, 9001012L);
    gateway.result = new GatewayResult("UNKNOWN", "TIMEOUT", null, false, false);
    FundTx tx = transfers.mt5ToWallet(c, login, new BigDecimal("10.00"), "adm-m2w-f-" + UUID.randomUUID());
    clock.plusSeconds(31 * 60);
    transfers.resolveUnknown();
    assertThat(funds.byId(tx.id()).status()).isEqualTo(FundTxStatus.MANUAL);
    transfers.markFailed(staff(), tx.id(), "MT5 里没有这笔");
    assertThat(funds.byId(tx.id()).status()).isEqualTo(FundTxStatus.FAILED);
    assertThat(wallets.read(c, "MAIN").balance()).isEqualByComparingTo("100.00");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM wallet_ledger WHERE fund_tx_id=?", Integer.class, tx.id())).isZero();
  }

  private long adminAloneAlerts(String txNo) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE open_key = ? AND level = 'HIGH'", Long.class, "ADMIN_ALONE:" + txNo);
  }

  private String adminAloneMark(long id, String action) {
    return jdbc.queryForObject("SELECT JSON_UNQUOTE(JSON_EXTRACT(after_json, '$.adminAlone')) FROM audit_log WHERE object_type='fund_tx' AND object_id=?"
        + " AND action=? AND high_risk=1", String.class, String.valueOf(id), action);
  }

  private static final AdminContext SA = new AdminContext(1L, "超管", "sa@example.test", "sa", Set.of(), "127.0.0.1", "x", false, "ALL");

  @Test
  @DisplayName("AC-06-58 财务标完成 / 标失败：只允许待人工；标完成结算，标失败钱包→MT5 仍冻结（N12 ⑤），审计高危")
  void adminMark() {
    long c = customer();
    long login = account(c, 9001008L);
    gateway.result = new GatewayResult("UNKNOWN", "TIMEOUT", null, false, false);
    FundTx tx = transfers.walletToMt5(c, login, new BigDecimal("20.00"), "adm-" + UUID.randomUUID());
    assertThat(tx.status()).isEqualTo(FundTxStatus.UNKNOWN);
    clock.plusSeconds(31 * 60);
    transfers.resolveUnknown();
    assertThat(funds.byId(tx.id()).status()).isEqualTo(FundTxStatus.MANUAL);
    Long audits = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type='fund_tx' AND object_id=? AND action='资金单标完成'", Long.class, String.valueOf(tx.id()));
    assertThat(audits).isZero();
    Map<String, Object> done = transfers.markDone(staff(), tx.id(), "银行流水已确认");
    assertThat(done.get("status")).isEqualTo("DONE");
    assertThat(wallets.read(c, "MAIN").frozen()).isEqualByComparingTo("0.00");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type='fund_tx' AND object_id=? AND action='资金单标完成' AND high_risk=1", Integer.class, String.valueOf(tx.id())))
        .isEqualTo(1);
    assertThat(adminAloneMark(tx.id(), "资金单标完成")).as("财务本人做的不标管理员单人完成（资金第 13 条）").isNull();
    assertThat(adminAloneAlerts(tx.txNo())).as("财务本人做的不发高级提醒").isZero();
  }
}
