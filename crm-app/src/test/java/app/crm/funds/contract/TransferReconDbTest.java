package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.admin.api.AdminContext;
import app.crm.common.error.BizException;
import app.crm.common.time.ServerTime;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxStatus;
import app.crm.funds.api.TransferRecon;
import app.crm.funds.api.WalletOps;
import app.crm.funds.transfer.TransferService;
import app.crm.mtsync.api.GatewayResult;
import app.crm.mtsync.api.MtGatewayClient;
import app.crm.recon.api.ReconDiffs;
import app.crm.recon.api.ReconOps;
import app.crm.testsupport.MutableClock;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

/**
 * 第 6 批 B6-6 划转对账（任务书 -4 B6-6）：钱包 → MT5 划转标了失败的单，D 日对账两个条件都满足（① D 日整天补拉完成；② 实时按 CRM#单号查
 * [建单 − 1 小时, 现在] 查不到）才解冻退回钱包（E-44）；查到了改判完成（结算冻结、不出调账单，AC-06-59）；① 不满足 / 查询出错继续冻结、提醒、下一天再判。
 *
 * <p>走真的夜间第 3 步入口 {@link ReconOps#runMt5}（闸 → 划转对账 → 逐笔比）。MT5 一端是契约 B 的 {@link ContractMt5Fake}（成交按时间段筛，
 * 键照 mt-gateway），外面包一层 {@link Flaky}：可以让"按单号查成交"出错。时钟是可调的；每个用例用 1990～2009 年里的一天
 * （比库里别的用例造的划转单都早，候选单只有本类自己的），用例结束用迁移账号删这一天的日结记录、对账批次和差异。
 */
@SpringBootTest(properties = {
    "crm.transfer.stale-scan-ms=3600000", "crm.transfer.stale-scan-initial-delay-ms=3600000",
    "crm.transfer.unknown-query-ms=3600000", "crm.transfer.unknown-query-initial-delay-ms=3600000",
    "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b66-transfer-recon"})
@ActiveProfiles("test")
@Import(TransferReconDbTest.Config.class)
class TransferReconDbTest extends AccountTransferContractSupport {
  private static final AtomicLong DAYS = new AtomicLong(Math.floorMod(System.nanoTime(), 7000L));

  @Autowired
  TransferService transfers;
  @Autowired
  TransferRecon transferRecon;
  @Autowired
  ReconOps recon;
  @Autowired
  FundTxService funds;
  @Autowired
  MutableClock clock;
  @Autowired
  Flaky flaky;
  @Autowired
  Environment env;
  @Autowired
  app.crm.funds.transfer.TransferRejudgeService rejudges;
  @Autowired
  ReconDiffs diffs;
  @Autowired
  app.crm.funds.api.FundsHealth health;

  @TestConfiguration
  static class Config {
    @Bean
    @Primary
    MutableClock b66Clock() {
      return new MutableClock(Instant.parse("2000-01-01T00:00:00Z"));
    }

    @Bean
    ContractMt5Fake b66Mt5(Clock clock) {
      return new ContractMt5Fake(clock);
    }

    @Bean
    @Primary
    Flaky b66Gateway(ContractMt5Fake real) {
      return new Flaky(real);
    }

    @Bean
    @Primary
    CountingWalletOps b66WalletOps(@Qualifier("walletOpsImpl") WalletOps real) {
      return new CountingWalletOps(real);
    }
  }

  /** 原样转给 {@link ContractMt5Fake}；{@link #failFind} 设了就让按单号查成交抛错（同网关 502） */
  static final class Flaky extends MtGatewayClient {
    private final ContractMt5Fake real;
    volatile boolean failFind;
    final AtomicInteger finds = new AtomicInteger();
    volatile Instant lastFrom;
    volatile Instant lastTo;

    Flaky(ContractMt5Fake real) {
      super("", "", Duration.ofSeconds(1), Duration.ofSeconds(1));
      this.real = real;
    }

    @Override
    public boolean connected() {
      return real.connected();
    }

    @Override
    public GatewayResult tradeBalance(long login, BigDecimal signedAmount, String comment, boolean checkMargin) {
      return real.tradeBalance(login, signedAmount, comment, checkMargin);
    }

    @Override
    public LiveAccount liveAccount(long login) {
      return real.liveAccount(login);
    }

    @Override
    public List<Map<String, Object>> findBalanceDeals(long login, String remark, Instant fromUtc, Instant toUtc) {
      finds.incrementAndGet();
      lastFrom = fromUtc;
      lastTo = toUtc;
      if (failFind) throw new BizException(502, "GATEWAY_DEAL_QUERY", "查成交失败，下一轮再查");
      return real.findBalanceDeals(login, remark, fromUtc, toUtc);
    }
  }

  LocalDate day;
  String recipient;

  @BeforeEach
  void setDay() {
    day = LocalDate.of(1990, 1, 1).plusDays(DAYS.getAndAdd(3) % 7000);
    // D 日 10:00（服务器时间）建单
    clock.set(ServerTime.toUtc(day.atTime(10, 0), ServerTime.Pass.FIRST));
    flaky.failFind = false;
    clearDays();
    recipient = "b66-recon-" + UUID.randomUUID() + "@example.test";
    jdbc.update("INSERT INTO alert_recipient (category, email, created_at) VALUES ('MT5', ?, UTC_TIMESTAMP(3))", recipient);
  }

  @AfterEach
  void cleanUp() {
    flaky.failFind = false;
    jdbc.update("DELETE FROM alert_recipient WHERE category = 'MT5' AND email = ?", recipient);
    jdbc.update("DELETE FROM mail_outbox WHERE to_addr = ? AND status = 'PENDING'", recipient);
    clearDays();
  }

  /** 用迁移账号删 D、D+1 两天的日结记录、对账批次和差异 */
  void clearDays() {
    try (Connection c = migrate()) {
      for (String t : List.of("settle_run", "recon_batch", "recon_diff")) {
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + t + " WHERE server_day BETWEEN ? AND ?")) {
          ps.setDate(1, Date.valueOf(day));
          ps.setDate(2, Date.valueOf(day.plusDays(1)));
          ps.executeUpdate();
        }
      }
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  Connection migrate() throws SQLException {
    return DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
        env.getProperty("spring.flyway.password", ""));
  }

  // ------------------------------------------------------------------ 造数

  static AdminContext staff() {
    return new AdminContext(1L, "财务", "finance@example.test", "sa", Set.of("KH-17", "ZJ-04"), "127.0.0.1", "x", false, "ALL");
  }

  /** 钱包 → MT5 划 amount，MT5 回包丢了（mode 决定 MT5 到底执行没有）→ 31 分钟后查一轮没查到 → 待人工 → 财务标失败；钱还冻着 */
  FundTx markedFailed(long c, long login, String amount, ContractMt5Fake.Mode mode) {
    mt5.next(login, mode);
    FundTx f = transfers.walletToMt5(c, login, m(amount), "b66-" + UUID.randomUUID());
    assertThat(f.status()).as("回包丢了 = 状态不明").isEqualTo(FundTxStatus.UNKNOWN);
    clock.advance(Duration.ofMinutes(31));
    transfers.resolveUnknown();
    assertThat(funds.byId(f.id()).status()).as("查不到 → 待人工").isEqualTo(FundTxStatus.MANUAL);
    transfers.markFailed(staff(), f.id(), "MT5 里没看到这笔");
    assertThat(funds.byId(f.id()).status()).isEqualTo(FundTxStatus.FAILED);
    return funds.byId(f.id());
  }

  /** D 日整天补拉完成（条件 ①）；partial = 最后一页不满 */
  void refill(boolean lastPartial) {
    jdbc.update("INSERT INTO settle_run (server_day, refill_deals, refill_pages, refill_last_partial, refill_done_utc) VALUES (?, 0, 1, ?, ?)",
        Date.valueOf(day), lastPartial ? 1 : 0, Timestamp.valueOf(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)));
  }

  /** 时钟到 D+1 00:20（夜间链第 3 步的时候） */
  void nextNight() {
    clock.set(ServerTime.toUtc(day.plusDays(1).atTime(0, 20), ServerTime.Pass.FIRST));
  }

  LocalDateTime unfrozenAt(long id) {
    return jdbc.queryForObject("SELECT unfrozen_at_utc FROM fund_tx WHERE id = ?", LocalDateTime.class, id);
  }

  long ledgerOf(long fundTxId, String kind) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM wallet_ledger WHERE fund_tx_id = ? AND kind = ?", Long.class, fundTxId, kind);
  }

  long alerts() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE to_addr = ? AND kind = 'NIGHTLY_ALERT'", Long.class, recipient);
  }

  String batch() {
    return jdbc.queryForObject("SELECT status FROM recon_batch WHERE server_day = ? AND party = 'MT5'", String.class, Date.valueOf(day));
  }

  // ------------------------------------------------------------------ 用例

  @Test
  @DisplayName("AC-06-01 主流程：标失败的钱包 → MT5 单，D 日补拉完成 + 实时查 MT5 没有 → 解冻退回可用、记解冻时刻、E-44、审计；再跑一遍（同一天、下一天）不退第二次")
  void unfreezeOnce() {
    long c = customer("100.00");
    long login = account(c, "0.00", "0.00");
    FundTx f = markedFailed(c, login, "30.00", ContractMt5Fake.Mode.UNKNOWN_NOT_EXECUTED);
    assertWallet(c, "100.00", "30.00", "70.00", "0.00");
    assertThat(health.checkCustomer(c).mismatches()).as("标失败、还没解冻：算冻着，核对对得上").isEmpty();
    refill(true);
    nextNight();

    ReconOps.Batch b = recon.runMt5(day);

    assertThat(b.diffs()).as("没执行的单不出差异").isZero();
    assertWallet(c, "100.00", "0.00", "100.00", "0.00");
    assertThat(unfrozenAt(f.id())).as("解冻时刻").isEqualTo(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
    assertThat(funds.byId(f.id()).status()).as("状态还是已失败（解冻记在列上，不加状态）").isEqualTo(FundTxStatus.FAILED);
    assertThat(ledgerOf(f.id(), "UNFREEZE")).isEqualTo(1);
    assertThat(health.checkCustomer(c).mismatches()).as("crm-frozen-rule#1：解冻后钱包核对对得上（FAILED 但记了解冻时刻的不算冻着），夜间链不告警").isEmpty();
    assertThat(notices(c, "E-44")).singleElement().asString().contains("30.00").contains(String.valueOf(login));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'fund_tx' AND object_id = ? AND action = '划转标失败日对账后解冻'",
        Integer.class, String.valueOf(f.id()))).isEqualTo(1);
    assertThat(mt5.sendsTo(login)).as("对账不往 MT5 发余额操作").hasSize(1);

    // 同一天重跑、下一天再判：都不再退
    recon.runMt5(day);
    assertThat(transferRecon.reconcile(day.plusDays(1)).judged()).extracting(TransferRecon.Judged::txNo).doesNotContain(f.txNo());
    assertWallet(c, "100.00", "0.00", "100.00", "0.00");
    assertThat(ledgerOf(f.id(), "UNFREEZE")).as("只解冻一次").isEqualTo(1);
    assertThat(health.checkCustomer(c).mismatches()).as("重跑后钱包核对仍对得上").isEmpty();
    assertThat(notices(c, "E-44")).hasSize(1);
    assertLedgerChain(c);
  }

  @Test
  @DisplayName("AC-06-59 AC-06-01 D 日 23:58 建单、MT5 D+1 00:01 才记账（D 日的成交副本里没有）→ 实时查到 → 改判完成、结算冻结、不解冻、不出调账单；MT5 余额只加一次")
  void crossMidnightRejudgedDone() {
    long c = customer("100.00");
    long login = account(c, "0.00", "0.00");
    // 网关 D+1 00:01 才把这笔记进 MT5（回包丢了）；crm 的单是 D 日 23:58 建的
    clock.set(ServerTime.toUtc(day.plusDays(1).atTime(0, 1), ServerTime.Pass.FIRST));
    FundTx f = markedFailed(c, login, "30.00", ContractMt5Fake.Mode.UNKNOWN_EXECUTED);
    LocalDateTime created = LocalDateTime.ofInstant(ServerTime.toUtc(day.atTime(23, 58), ServerTime.Pass.FIRST), ZoneOffset.UTC);
    jdbc.update("UPDATE fund_tx SET created_at = ? WHERE id = ?", created, f.id());
    mt5.reveal(login);
    refill(true);
    nextNight();
    clock.advance(Duration.ofMinutes(40));

    ReconOps.Batch b = recon.runMt5(day);

    FundTx after = funds.byId(f.id());
    assertThat(after.status()).as("改判完成").isEqualTo(FundTxStatus.DONE);
    assertThat(unfrozenAt(f.id())).as("不解冻").isNull();
    assertWallet(c, "70.00", "0.00", "70.00", "0.00");
    assertThat(ledgerOf(f.id(), "SETTLE")).isEqualTo(1);
    assertThat(ledgerOf(f.id(), "UNFREEZE")).isZero();
    assertThat(notices(c, "E-44")).isEmpty();
    // 改判完成给客户的站内信是 E-16（划转完成，说明书 32），不是 E-06（KYC 驳回）；B6-10 审查 🟡4
    // 标失败时已发过一条 E-16"划转没有成功"，改判完成再发一条"已划转"
    assertThat(notices(c, "E-16")).last().isEqualTo("已从钱包划转 30.00 到交易账号 " + login + "（对账确认 MT5 已到账）。");
    assertThat(notices(c, "E-06")).as("不是 KYC 驳回的事件码").isEmpty();
    assertThat(jdbc.queryForObject("SELECT mt5_deal FROM fund_tx WHERE id = ?", String.class, f.id())).isEqualTo(onlySendTo(login).ticket());
    assertThat(mt5.balanceOf(login)).as("AC-06-01 MT5 余额只加一次").isEqualByComparingTo("30.00");
    assertThat(b.diffs()).as("D 日不出差异").isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'ADJUSTMENT'", Long.class, c)).as("不出调账单").isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'fund_tx' AND object_id = ? AND action = '资金单状态变更' AND reason LIKE '%改判完成%'",
        Integer.class, String.valueOf(f.id()))).isEqualTo(1);

    recon.runMt5(day);
    assertWallet(c, "70.00", "0.00", "70.00", "0.00");
    assertThat(ledgerOf(f.id(), "SETTLE")).isEqualTo(1);
    assertLedgerChain(c);
  }

  @Test
  @DisplayName("条件 ①：D 日整天补拉没完成（中途失败：最后一页是满的 / 没有完成标记）→ 对账失败、不解冻、不查 MT5，单子还冻着、发高级提醒")
  void refillNotDoneKeepsFrozen() {
    long c = customer("100.00");
    long login = account(c, "0.00", "0.00");
    FundTx f = markedFailed(c, login, "30.00", ContractMt5Fake.Mode.UNKNOWN_NOT_EXECUTED);
    nextNight();
    int finds = flaky.finds.get();

    assertThatThrownBy(() -> recon.runMt5(day)).as("没有完成标记").hasMessageContaining("整天补拉还没完成");
    refill(false);
    assertThatThrownBy(() -> recon.runMt5(day)).as("最后一页是满的").hasMessageContaining("没拉完");

    assertThat(batch()).isEqualTo("FAILED");
    assertThat(alerts()).as("闸没过、有单在等判：每次都发高级提醒（继续冻结）").isEqualTo(2);
    assertThat(jdbc.queryForList("SELECT body FROM mail_outbox WHERE to_addr = ? AND kind = 'NIGHTLY_ALERT'", String.class, recipient))
        .allSatisfy(body -> assertThat(body).contains("继续冻结").contains("闸没过"));
    assertThat(flaky.finds.get()).as("闸没过不查 MT5").isEqualTo(finds);
    assertWallet(c, "100.00", "30.00", "70.00", "0.00");
    assertThat(unfrozenAt(f.id())).isNull();
    assertThat(notices(c, "E-44")).isEmpty();
  }

  @Test
  @DisplayName("条件 ②：实时查 MT5 出错 → 继续冻结、对账照常完成、高级提醒（MT5 异常类收件人）；第二天查得通了再判 → 解冻")
  void queryErrorKeepsFrozenAndAlerts() {
    long c = customer("100.00");
    long login = account(c, "0.00", "0.00");
    FundTx f = markedFailed(c, login, "30.00", ContractMt5Fake.Mode.UNKNOWN_NOT_EXECUTED);
    refill(true);
    nextNight();
    flaky.failFind = true;

    recon.runMt5(day);

    assertThat(batch()).isEqualTo("DONE");
    assertWallet(c, "100.00", "30.00", "70.00", "0.00");
    assertThat(unfrozenAt(f.id())).isNull();
    assertThat(alerts()).as("提醒").isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT body FROM mail_outbox WHERE to_addr = ? AND kind = 'NIGHTLY_ALERT'", String.class, recipient)).contains(f.txNo());

    flaky.failFind = false;
    clock.advance(Duration.ofDays(1));
    TransferRecon.Day next = transferRecon.reconcile(day.plusDays(1));
    assertThat(next.judged()).filteredOn(j -> j.txNo().equals(f.txNo())).extracting(TransferRecon.Judged::outcome).containsExactly("UNFROZEN");
    assertWallet(c, "100.00", "0.00", "100.00", "0.00");
  }

  @Test
  @DisplayName("并发：两轮对账同时判同一张标失败的单（闸门锁住资金单、两边都排上队再放）→ 只解冻一次、E-44 一封")
  void concurrentReconcileUnfreezesOnce() throws Exception {
    long c = customer("100.00");
    long login = account(c, "0.00", "0.00");
    FundTx f = markedFailed(c, login, "30.00", ContractMt5Fake.Mode.UNKNOWN_NOT_EXECUTED);
    nextNight();
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try (Connection gate = migrate()) {
      gate.setAutoCommit(false);
      try (PreparedStatement ps = gate.prepareStatement("SELECT id FROM fund_tx WHERE id = ? FOR UPDATE")) {
        ps.setLong(1, f.id());
        ps.executeQuery().close();
      }
      Future<TransferRecon.Day> a = pool.submit(() -> transferRecon.reconcile(day));
      awaitQueued(1, a);
      Future<TransferRecon.Day> b = pool.submit(() -> transferRecon.reconcile(day));
      awaitQueued(2, a, b);
      gate.commit();
      List<TransferRecon.Judged> mine = new ArrayList<>();
      for (Future<TransferRecon.Day> d : List.of(a, b)) {
        for (TransferRecon.Judged j : d.get(30, TimeUnit.SECONDS).judged()) if (j.txNo().equals(f.txNo())) mine.add(j);
      }
      assertThat(mine).extracting(TransferRecon.Judged::outcome).containsExactly("UNFROZEN");
    } finally {
      pool.shutdownNow();
    }
    assertWallet(c, "100.00", "0.00", "100.00", "0.00");
    assertThat(ledgerOf(f.id(), "UNFREEZE")).isEqualTo(1);
    assertThat(notices(c, "E-44")).hasSize(1);
    assertLedgerChain(c);
  }

  @Test
  @DisplayName("并发：财务改判（差异页）和日对账同时处理同一张标失败、还冻着的钱包 → MT5 单（闸门锁住资金单、两边都排上队再放）→ 锁后重读，只解冻一次；"
      + "对账先：解冻后改判成功（之后扣回）；改判先：还冻着被拒，对账照常解冻")
  void rejudgeRacesReconcile() throws Exception {
    long c = customer("100.00");
    long login = account(c, "0.00", "0.00");
    FundTx f = markedFailed(c, login, "30.00", ContractMt5Fake.Mode.UNKNOWN_NOT_EXECUTED);
    nextNight();
    diffs.record(new ReconDiffs.NewDiff(day, ReconDiffs.PARTY_MT5, ReconDiffs.CRM_NOT_DONE, f.txNo(), c, f.id(), m("30.00"), m("30.00"), "30.0", "并发用例", login, null, null));
    long d = jdbc.queryForObject("SELECT id FROM recon_diff WHERE ref_no = ? AND diff_type = 'CRM_NOT_DONE'", Long.class, f.txNo());
    jdbc.update("UPDATE recon_diff SET status = 'PROCESSING', claimed_by = ?, claimed_at_utc = UTC_TIMESTAMP(3) WHERE id = ?", staff().staffId(), d);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    Future<Object> judge;
    try (Connection gate = migrate()) {
      gate.setAutoCommit(false);
      try (PreparedStatement ps = gate.prepareStatement("SELECT id FROM fund_tx WHERE id = ? FOR UPDATE")) {
        ps.setLong(1, f.id());
        ps.executeQuery().close();
      }
      Future<TransferRecon.Day> a = pool.submit(() -> transferRecon.reconcile(day));
      awaitQueued(1, a);
      judge = pool.submit(() -> {
        try {
          return rejudges.rejudge(staff(), d, "MT5 成交号已核对");
        } catch (BizException e) {
          return e.code();
        }
      });
      awaitQueued(2, a, judge);
      gate.commit();
      a.get(30, TimeUnit.SECONDS);
      Object r = judge.get(30, TimeUnit.SECONDS);
      if (r instanceof String code) {
        assertThat(code).as("改判先拿到锁：还冻着，拒").isEqualTo("TRANSFER_FROZEN");
        assertThat(funds.byId(f.id()).status()).isEqualTo(FundTxStatus.FAILED);
      } else {
        assertThat(funds.byId(f.id()).status()).as("对账先解冻，改判后成功").isEqualTo(FundTxStatus.DONE);
        assertThat(jdbc.queryForObject("SELECT handle_method FROM recon_diff WHERE id = ?", String.class, d)).isEqualTo("REJUDGE");
      }
    } finally {
      pool.shutdownNow();
    }
    assertWallet(c, "100.00", "0.00", "100.00", "0.00");
    assertThat(ledgerOf(f.id(), "UNFREEZE")).as("只解冻一次").isEqualTo(1);
    assertThat(ledgerOf(f.id(), "SETTLE")).as("不结算冻结").isZero();
    assertLedgerChain(c);
  }

  @Test
  @DisplayName("并发（复审 🔴1）：本轮查 MT5 没查到、排队等锁时另一轮已改判完成（闸门连接锁住资金单、在锁里把它改成已完成后放行，扮演另一轮）→ 本轮锁后重读看到已完成，"
      + "不解冻（解冻会吃掉客户别的冻结）、不发 E-44")
  void otherRoundDoneFirstNoUnfreeze() throws Exception {
    long c = customer("100.00");
    long login = account(c, "0.00", "0.00");
    FundTx f = markedFailed(c, login, "30.00", ContractMt5Fake.Mode.UNKNOWN_NOT_EXECUTED);
    nextNight();
    ExecutorService pool = Executors.newFixedThreadPool(1);
    try (Connection gate = migrate()) {
      gate.setAutoCommit(false);
      try (PreparedStatement ps = gate.prepareStatement("SELECT id FROM fund_tx WHERE id = ? FOR UPDATE")) {
        ps.setLong(1, f.id());
        ps.executeQuery().close();
      }
      Future<TransferRecon.Day> b = pool.submit(() -> transferRecon.reconcile(day));
      awaitQueued(1, b);
      assertThat(b.isDone()).as("本轮在等资金单的锁").isFalse();
      try (PreparedStatement ps = gate.prepareStatement("UPDATE fund_tx SET status = 'DONE', mt5_deal = 'other-round' WHERE id = ?")) {
        ps.setLong(1, f.id());
        assertThat(ps.executeUpdate()).isEqualTo(1);
      }
      gate.commit();
      assertThat(b.get(30, TimeUnit.SECONDS).judged()).extracting(TransferRecon.Judged::txNo).doesNotContain(f.txNo());
    } finally {
      pool.shutdownNow();
    }
    assertThat(funds.byId(f.id()).status()).isEqualTo(FundTxStatus.DONE);
    assertThat(unfrozenAt(f.id())).as("不解冻").isNull();
    assertThat(ledgerOf(f.id(), "UNFREEZE")).as("不解冻").isZero();
    assertWallet(c, "100.00", "30.00", "70.00", "0.00");
    assertThat(notices(c, "E-44")).isEmpty();
  }

  @Test
  @DisplayName("复审 🟡2 升级必修：一张单处理出错（钱包冻结对不上、解冻抛错）只这张继续冻结、记进提醒；后面的单照常解冻，批次照常完成；之后每晚不卡")
  void oneBadOrderDoesNotStopOthers() {
    long bad = customer("100.00");
    long badLogin = account(bad, "0.00", "0.00");
    FundTx fb = markedFailed(bad, badLogin, "30.00", ContractMt5Fake.Mode.UNKNOWN_NOT_EXECUTED);
    long good = customer("100.00");
    long goodLogin = account(good, "0.00", "0.00");
    FundTx fg = markedFailed(good, goodLogin, "20.00", ContractMt5Fake.Mode.UNKNOWN_NOT_EXECUTED);
    assertThat(fb.id()).as("出错的单排在前面").isLessThan(fg.id());
    jdbc.update("UPDATE wallet SET frozen = 0 WHERE customer_id = ? AND kind = 'MAIN'", bad);
    refill(true);
    nextNight();

    ReconOps.Batch b = recon.runMt5(day);

    assertThat(batch()).as("批次不失败").isEqualTo("DONE");
    assertThat(b.diffs()).isZero();
    assertThat(unfrozenAt(fb.id())).as("出错的单继续冻结").isNull();
    assertThat(ledgerOf(fb.id(), "UNFREEZE")).isZero();
    assertThat(unfrozenAt(fg.id())).as("后面的单照常解冻").isNotNull();
    assertWallet(good, "100.00", "0.00", "100.00", "0.00");
    assertThat(alerts()).as("提醒").isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT body FROM mail_outbox WHERE to_addr = ? AND kind = 'NIGHTLY_ALERT'", String.class, recipient))
        .contains(fb.txNo()).contains("处理出错").doesNotContain(fg.txNo());

    // 修好数据后下一天再判 → 解冻
    jdbc.update("UPDATE wallet SET frozen = 30 WHERE customer_id = ? AND kind = 'MAIN'", bad);
    clock.advance(Duration.ofDays(1));
    assertThat(transferRecon.reconcile(day.plusDays(1)).judged()).filteredOn(j -> j.txNo().equals(fb.txNo()))
        .extracting(TransferRecon.Judged::outcome).containsExactly("UNFROZEN");
  }

  @Test
  @DisplayName("#120 复审：建单 40 天前、MT5 查不到 → 查 [建单 − 1 小时, 建单 + 31 天]（终点封顶，不是永远继续冻结）→ 闸过就解冻、E-44")
  void oldOrderNotInMt5Unfreezes() {
    long c = customer("100.00");
    long login = account(c, "0.00", "0.00");
    FundTx f = markedFailed(c, login, "30.00", ContractMt5Fake.Mode.UNKNOWN_NOT_EXECUTED);
    day = day.plusDays(40);
    clearDays();
    refill(true);
    nextNight();

    recon.runMt5(day);

    assertThat(batch()).isEqualTo("DONE");
    assertThat(flaky.lastFrom).isEqualTo(f.createdAt().toInstant(ZoneOffset.UTC).minusSeconds(3600));
    assertThat(flaky.lastTo).as("终点 = 建单 + 31 天（不是现在）").isEqualTo(f.createdAt().toInstant(ZoneOffset.UTC).plus(Duration.ofDays(31)));
    assertThat(unfrozenAt(f.id())).isNotNull();
    assertWallet(c, "100.00", "0.00", "100.00", "0.00");
    assertThat(notices(c, "E-44")).hasSize(1);
    assertThat(alerts()).as("判成了，不提醒").isZero();
  }

  @Test
  @DisplayName("#120 复审：建单 40 天前、MT5 在建单后 1 小时内有这笔成交 → 封顶后的时间段照样查到 → 改判完成、结算冻结、不解冻")
  void oldOrderInMt5RejudgedDone() {
    long c = customer("100.00");
    long login = account(c, "0.00", "0.00");
    FundTx f = markedFailed(c, login, "30.00", ContractMt5Fake.Mode.UNKNOWN_EXECUTED);
    mt5.reveal(login);
    day = day.plusDays(40);
    clearDays();
    refill(true);
    nextNight();

    recon.runMt5(day);

    assertThat(flaky.lastTo).isEqualTo(f.createdAt().toInstant(ZoneOffset.UTC).plus(Duration.ofDays(31)));
    assertThat(funds.byId(f.id()).status()).isEqualTo(FundTxStatus.DONE);
    assertThat(unfrozenAt(f.id())).isNull();
    assertWallet(c, "70.00", "0.00", "70.00", "0.00");
    assertThat(ledgerOf(f.id(), "SETTLE")).isEqualTo(1);
    assertThat(notices(c, "E-44")).isEmpty();
    assertLedgerChain(c);
  }

  /** 等到"在等行锁的事务 + 已经做完的任务"至少 n 个；20 秒没到位就失败（没排上队就不是真并发） */
  void awaitQueued(int n, Future<?>... done) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (true) {
      long waiting;
      try (Connection c = migrate(); var st = c.createStatement();
          var rs = st.executeQuery("SELECT COUNT(DISTINCT REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits")) {
        rs.next();
        waiting = rs.getLong(1);
      }
      long finished = java.util.Arrays.stream(done).filter(Future::isDone).count();
      if (waiting + finished >= n) return;
      if (System.nanoTime() > end) throw new AssertionError("20 秒内没排上队（在等锁 " + waiting + "，做完 " + finished + "）");
      Thread.sleep(20);
    }
  }

  @Test
  @DisplayName("已知死锁 E2（#177 复审，方向 B 待审，只在分支）：划转改判 vs 恢复后孤儿差异导入加限制（客户行 → 这位客户全部差异 FOR SHARE → 锁未完成出金单，"
      + "走客户号索引连划转单一起锁）——旧顺序（划转单 → 改差异）死锁；#177 现在的\"先锁差异\"不死锁（但撞 🔴A、🔴B）")
  void 已知死锁_划转改判对导入加限制() throws Exception {
    long c = customer("100.00");
    long login = account(c, "0.00", "0.00");
    FundTx f = markedFailed(c, login, "30.00", ContractMt5Fake.Mode.UNKNOWN_NOT_EXECUTED);
    refill(true);
    nextNight();
    recon.runMt5(day);
    assertWallet(c, "100.00", "0.00", "100.00", "0.00");
    diffs.record(new ReconDiffs.NewDiff(day, ReconDiffs.PARTY_MT5, ReconDiffs.CRM_NOT_DONE, f.txNo(), c, f.id(), m("30.00"), m("30.00"), "30.0", "E2", login, null, null));
    long d = jdbc.queryForObject("SELECT id FROM recon_diff WHERE ref_no = ? AND diff_type = 'CRM_NOT_DONE'", Long.class, f.txNo());
    jdbc.update("UPDATE recon_diff SET status = 'PROCESSING', claimed_by = ?, claimed_at_utc = UTC_TIMESTAMP(3) WHERE id = ?", staff().staffId(), d);
    ExecutorService two = Executors.newFixedThreadPool(2);
    try (Connection gate = migrate()) {
      gate.setAutoCommit(false);
      try (java.sql.Statement st = gate.createStatement()) {
        st.execute("SET SESSION innodb_lock_wait_timeout = 20");
      }
      long gateThread = app.crm.testsupport.LockWaits.threadId(gate);
      for (String sql : List.of("SELECT id FROM customer WHERE id=? FOR UPDATE",
          "SELECT COUNT(*) FROM recon_diff d WHERE d.customer_id=? AND d.diff_type='RESTORE_ORPHAN_PAYOUT' AND d.status<>'DONE' FOR SHARE OF d")) {
        try (PreparedStatement ps = gate.prepareStatement(sql)) {
          ps.setLong(1, c);
          ps.executeQuery().close();
        }
      }
      Future<Object> judge = two.submit(() -> rejudges.rejudge(staff(), d, "MT5 成交号已核对"));
      app.crm.testsupport.LockWaits.await(env, gateThread, () -> app.crm.testsupport.LockWaits.waitingAny(env), 1, List.of(judge), "改判排在闸门后面");
      Future<Object> scan = two.submit(() -> {
        try (PreparedStatement ps = gate.prepareStatement(
            "SELECT f.id FROM fund_tx f FORCE INDEX (idx_fund_tx_customer_type_status) WHERE f.customer_id=? AND f.type='WITHDRAW' AND f.status IN ('PENDING','WAIT_PAYMENT') ORDER BY f.id FOR UPDATE OF f")) {
          ps.setLong(1, c);
          ps.executeQuery().close();
        }
        gate.commit();
        return null;
      });
      Throwable gateError = null;
      try {
        scan.get(30, TimeUnit.SECONDS);
      } catch (java.util.concurrent.ExecutionException e) {
        gateError = e.getCause();
        gate.rollback();
      }
      judge.get(30, TimeUnit.SECONDS);
      assertThat(gateError).as("闸门（导入加限制的锁顺序）不许被判死锁").isNull();
    } finally {
      two.shutdownNow();
    }
    assertThat(funds.byId(f.id()).status()).isEqualTo(FundTxStatus.DONE);
  }
}
