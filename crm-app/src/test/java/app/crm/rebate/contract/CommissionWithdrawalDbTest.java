package app.crm.rebate.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.approval.api.ApprovalCenter;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.common.time.ServerTime;
import app.crm.rebate.api.CommissionCalcOps.Outcome;
import app.crm.rebate.api.SettlementOps;
import app.crm.rebate.internal.CommissionWithdrawalRepo;
import app.crm.rebate.internal.CommissionWithdrawalReview;
import app.crm.rebate.internal.CommissionWithdrawalService;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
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
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * B5-4 提佣（主流程第 7～9 步；任务书 -4 B5-4，说明书 R-11-08～R-11-15，技术方案 6.10、6.11）。造数沿用契约 E / F 那一套：
 * budi（上级 C）两笔 1.00 手 → 00:20 日结后 C 的佣金钱包 12.00（AC-11-01 的前置）。
 * 并发用例用闸门（另一条连接锁住 C 的两只钱包），从 {@code performance_schema.data_lock_waits} 看到对方真的在等锁再放开，不靠睡。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b54-cwd"})
@ActiveProfiles("test")
@Import(CommissionCalcContractSupport.Config.class)
class CommissionWithdrawalDbTest extends CommissionCalcContractSupport {
  @Autowired
  SettlementOps settle;
  @Autowired
  CommissionWithdrawalService service;
  @Autowired
  CommissionWithdrawalReview review;
  @Autowired
  ApprovalCenter center;
  @Autowired
  PlatformTransactionManager txm;
  @Autowired
  Environment env;

  /** 和日结契约一样往后挪年份（共用库里日闸按服务器日只有一份）；和 SettlementContractTest 的 3～42 年错开 */
  static final int YEARS = 50 + (int) (SEQ.get() / 1000 % 40);
  final ExecutorService pool = Executors.newFixedThreadPool(2);
  LocalDate day;
  Reviewer f1;
  Reviewer f2;

  @BeforeEach
  void settled() {
    now = BASE.atZone(ZoneOffset.UTC).plusYears(YEARS).toInstant().plus(Duration.ofDays(DAY.getAndAdd(4)));
    clock.set(now);
    fixture.cursorAt(now.minus(Duration.ofMinutes(30)));
    day = ServerTime.serverDay(now);
    out(w.budi, now.minusSeconds(400), w.eur, 10_000);
    out(w.budi, now.minusSeconds(300), w.eur, 10_000);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    clock.set(ServerTime.toUtc(day.plusDays(1).atTime(0, 20), ServerTime.Pass.FIRST));
    assertThat(settle.settle(day).outcome()).isEqualTo(SettlementOps.Outcome.DONE);
    assertThat(commission()[0]).isEqualByComparingTo("12.00");
    f1 = finance("F1", null);
    f2 = finance("F2", null);
  }

  @AfterEach
  void stop() {
    pool.shutdownNow();
  }

  // ------------------------------------------------------------------ 工具

  Reviewer finance(String name, Long linkedCustomer) {
    String email = "cwd-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12) + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at) SELECT ?, ?, ?, id, 'ACTIVE', ?, ? FROM role ORDER BY id LIMIT 1",
        email, email, name, "$2a$10$abcdefghijklmnopqrstuv", LocalDateTime.now());
    long id = jdbc.queryForObject("SELECT id FROM staff WHERE email_lc = ?", Long.class, email);
    return new Reviewer(id, name, email, false, Set.of(Reviewer.VIEW_PERM, "SP-07"), linkedCustomer, "127.0.0.1");
  }

  BigDecimal[] wallet(long customer, String kind) {
    List<Map<String, Object>> r = jdbc.queryForList("SELECT balance, frozen, debt FROM wallet WHERE customer_id = ? AND kind = ?", customer, kind);
    if (r.isEmpty()) return new BigDecimal[] {BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO};
    return new BigDecimal[] {(BigDecimal) r.get(0).get("balance"), (BigDecimal) r.get(0).get("frozen"), (BigDecimal) r.get(0).get("debt")};
  }

  BigDecimal[] commission() {
    return wallet(w.cCust, "COMMISSION");
  }

  BigDecimal[] main() {
    return wallet(w.cCust, "MAIN");
  }

  CommissionWithdrawalRepo.Row submit(String amount) {
    return service.submit(w.cCust, new BigDecimal(amount), "rq-" + next(), "127.0.0.1");
  }

  long approvalOf(CommissionWithdrawalRepo.Row r) {
    return jdbc.queryForObject("SELECT id FROM approval WHERE type = 'CWD' AND ref_id = ?", Long.class, String.valueOf(r.id()));
  }

  void tx(Runnable r) {
    new TransactionTemplate(txm).executeWithoutResult(s -> r.run());
  }

  void claim(Reviewer by, CommissionWithdrawalRepo.Row r) {
    tx(() -> center.claim(by, approvalOf(r)));
  }

  void approve(Reviewer by, CommissionWithdrawalRepo.Row r, String note) {
    tx(() -> center.approve(by, approvalOf(r), note));
  }

  String status(CommissionWithdrawalRepo.Row r) {
    return jdbc.queryForObject("SELECT status FROM fund_tx WHERE id = ?", String.class, r.id());
  }

  int count(String sql, Object... args) {
    return jdbc.queryForObject(sql, Integer.class, args);
  }

  List<String> notices(String event) {
    return jdbc.queryForList("SELECT body_zh FROM customer_notice WHERE customer_id = ? AND event = ? ORDER BY id", String.class, w.cCust, event);
  }

  String code(Runnable r) {
    try {
      r.run();
      return "OK";
    } catch (BizException e) {
      return e.code();
    }
  }

  // ------------------------------------------------------------------ 主流程

  @Test
  @DisplayName("AC-11-03 主流程（演示路径第 7～9 步）：C 提 10.00 → 冻结、可提 2.00、建审批单、E-29 已提交 → F1 领取、核对一致 → 通过：佣金钱包 2.00 / 冻结 0、主钱包 +10.00、两条流水、E-29 已到你的钱包")
  void mainPath() {
    CommissionWithdrawalRepo.Row r = submit("10.00");
    assertThat(r.status()).isEqualTo("PENDING");
    assertThat(r.txNo()).startsWith("CWD-");
    assertThat(commission()).containsExactly(new BigDecimal("12.00"), new BigDecimal("10.00"), new BigDecimal("0.00"));
    assertThat(jdbc.queryForMap("SELECT type, status, wallet_kind FROM fund_tx WHERE id = ?", r.id()))
        .containsEntry("type", "COMMISSION_WITHDRAW").containsEntry("wallet_kind", "COMMISSION");
    assertThat(jdbc.queryForObject("SELECT status FROM approval WHERE id = ?", String.class, approvalOf(r))).isEqualTo("PENDING");
    assertThat(notices("E-29")).hasSize(1).first().asString().contains("10.00");

    claim(f1, r);
    // 审批页：本次金额、余额和冻结、按日汇总、重算一致、没有红条
    Map<String, Object> page = review.review(r.id(), day.plusDays(1));
    assertThat(page).containsEntry("amount", "10.00").containsEntry("balance", "12.00").containsEntry("frozen", "10.00").containsEntry("itemCount", 2);
    assertThat((List<?>) page.get("byDay")).hasSize(1);
    assertThat((Map<String, Object>) page.get("recompute")).containsEntry("status", "SAME").containsEntry("booked", "12.00").containsEntry("recomputed", "12.00");
    assertThat((List<?>) page.get("red")).isEmpty();

    approve(f1, r, null);
    assertThat(status(r)).isEqualTo("DONE");
    assertThat(commission()).containsExactly(new BigDecimal("2.00"), new BigDecimal("0.00"), new BigDecimal("0.00"));
    assertThat(main()[0]).isEqualByComparingTo("10.00");
    assertThat(jdbc.queryForList("SELECT CONCAT(w.kind, ':', l.kind, ':', l.delta) FROM wallet_ledger l JOIN wallet w ON w.id = l.wallet_id WHERE l.fund_tx_id = ?"
        + " AND l.kind <> 'FREEZE' ORDER BY l.id", String.class, r.id())).containsExactly("COMMISSION:SETTLE:-10.00", "MAIN:CREDIT:10.00");
    assertThat(notices("E-29")).hasSize(2).last().asString().contains("已到你的钱包").doesNotContain("欠款");
  }

  @Test
  @DisplayName("AC-11-02 驳回：原因必填，解冻、可提回到 12.00，C 收到带原因的站内信 + 邮件")
  void reject() {
    CommissionWithdrawalRepo.Row r = submit("10.00");
    claim(f1, r);
    tx(() -> center.reject(f1, approvalOf(r), "核对中"));
    assertThat(status(r)).isEqualTo("REJECTED");
    assertThat(commission()).containsExactly(new BigDecimal("12.00"), new BigDecimal("0.00"), new BigDecimal("0.00"));
    assertThat(notices("E-29")).last().asString().contains("核对中");
    String email = jdbc.queryForObject("SELECT email FROM customer WHERE id = ?", String.class, w.cCust);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox WHERE to_addr = ? AND body LIKE '%核对中%'", email)).isEqualTo(1);
  }

  @Test
  @DisplayName("AC-11-10、11：可提 12.00 时提 12.01 被拦、12.00 能提；已有 10.00 在审（可提 2.00）再提 2.01 被拦、2.00 能提，冻结 12.00，两张都要审")
  void overAvailable() {
    assertThat(code(() -> submit("12.01"))).isEqualTo("COMMISSION_OVER_AVAILABLE");
    CommissionWithdrawalRepo.Row a = submit("10.00");
    assertThat(code(() -> submit("2.01"))).isEqualTo("COMMISSION_OVER_AVAILABLE");
    CommissionWithdrawalRepo.Row b = submit("2.00");
    assertThat(commission()).containsExactly(new BigDecimal("12.00"), new BigDecimal("12.00"), new BigDecimal("0.00"));
    assertThat(count("SELECT COUNT(*) FROM approval WHERE type = 'CWD' AND ref_id IN (?, ?) AND status = 'PENDING'", String.valueOf(a.id()), String.valueOf(b.id())))
        .isEqualTo(2);
    assertThat(code(() -> submit("0.01"))).isEqualTo("COMMISSION_OVER_AVAILABLE");
  }

  @Test
  @DisplayName("AC-11-52 主钱包欠款 3.00：通过 → 主钱包先还欠款，余额 7.00、欠款 0，多一条还欠款流水；站内信写\"已归还欠款 3.00\"")
  void mainWalletDebt() {
    CommissionWithdrawalRepo.Row r = submit("10.00");
    jdbc.update("UPDATE wallet SET debt = 3.00 WHERE customer_id = ? AND kind = 'MAIN' AND balance = 0 AND frozen = 0", w.cCust);
    claim(f1, r);
    approve(f1, r, null);
    assertThat(main()).containsExactly(new BigDecimal("7.00"), new BigDecimal("0.00"), new BigDecimal("0.00"));
    assertThat(commission()[0]).isEqualByComparingTo("2.00");
    assertThat(jdbc.queryForList("SELECT CONCAT(w.kind, ':', l.kind) FROM wallet_ledger l JOIN wallet w ON w.id = l.wallet_id WHERE l.fund_tx_id = ? AND l.kind <> 'FREEZE'"
        + " ORDER BY l.id", String.class, r.id())).containsExactly("COMMISSION:SETTLE", "MAIN:REPAY", "MAIN:CREDIT");
    assertThat(notices("E-29")).last().asString().contains("已归还欠款 3.00");
  }

  @Test
  @DisplayName("AC-11-53 撤回：没人领取时能撤，解冻；领取后撤回被拒\"财务已在处理\"，门户撤回按钮灰")
  void cancel() {
    CommissionWithdrawalRepo.Row a = submit("10.00");
    assertThat(service.cancellable(a)).isTrue();
    service.cancel(w.cCust, a.requestId(), "127.0.0.1");
    assertThat(status(a)).isEqualTo("WITHDRAWN");
    assertThat(commission()[1]).isEqualByComparingTo("0.00");
    CommissionWithdrawalRepo.Row b = submit("10.00");
    claim(f1, b);
    assertThat(service.cancellable(b)).isFalse();
    assertThatThrownBy(() -> service.cancel(w.cCust, b.requestId(), "127.0.0.1")).isInstanceOf(BizException.class).hasMessageContaining("财务已在处理");
    assertThat(status(b)).isEqualTo("PENDING");
    assertThat(commission()[1]).isEqualByComparingTo("10.00");
  }

  @Test
  @DisplayName("AC-11-54 财务 F1 本人也是这位 IB：不能领取自己的提佣单；F2 能领")
  void cannotReviewSelf() {
    CommissionWithdrawalRepo.Row r = submit("5.00");
    Reviewer self = finance("F1-IB", w.cCust);
    assertThat(code(() -> claim(self, r))).isEqualTo("SELF_CUSTOMER");
    claim(f2, r);
    assertThat(jdbc.queryForObject("SELECT claimed_by FROM approval WHERE id = ?", Long.class, approvalOf(r))).isEqualTo(f2.staffId());
  }

  @Test
  @DisplayName("AC-11-12（重算部分）：一条明细记账 6.50、重算 6.00 → 页面\"差 0.50\"红条；不写说明点通过 409 APPROVE_NOTE_REQUIRED、什么都不改，写了说明才过")
  void redBarNeedsNote() {
    long item = jdbc.queryForObject("SELECT MIN(id) FROM commission_item WHERE ib_id = ? AND server_day = ?", Long.class, w.c, java.sql.Date.valueOf(day));
    jdbc.update("UPDATE commission_item SET amount = 6.50 WHERE id = ?", item);
    CommissionWithdrawalRepo.Row r = submit("10.00");
    claim(f1, r);
    Map<String, Object> page = review.review(r.id(), day.plusDays(1));
    assertThat((Map<String, Object>) page.get("recompute")).containsEntry("status", "DIFF").containsEntry("diff", "0.50");
    assertThat((List<String>) page.get("red")).containsExactly("RECOMPUTE");
    assertThat(code(() -> approve(f1, r, null))).isEqualTo("APPROVE_NOTE_REQUIRED");
    assertThat(status(r)).isEqualTo("PENDING");
    assertThat(commission()[1]).isEqualByComparingTo("10.00");
    approve(f1, r, "已和运营核对，差额另行调账");
    assertThat(status(r)).isEqualTo("DONE");
    assertThat(jdbc.queryForObject("SELECT result_reason FROM approval WHERE id = ?", String.class, approvalOf(r))).contains("另行调账");
  }

  @Test
  @DisplayName("AC-11-65 / AC-38-06 持仓 < 60 秒按笔数：开仓 10 秒后平的 1 笔、2 分钟 / 100 秒 / 5 分钟的 3 笔、开仓不在成交副本里的 1 笔 → 25%（1 / 4 笔），不标红")
  void shortHoldRatio() {
    List<CommissionCalcMt5Fake.Deal> closes = new ArrayList<>();
    for (int i = 0; i < 5; i++) closes.add(out(w.budi, clock.instant().minusSeconds(200 - i * 10L), w.eur, 10_000));
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    long[] held = {10, 120, 100, 300};
    for (int i = 0; i < 4; i++) openFor(closes.get(i), held[i]);
    LocalDate d2 = ServerTime.serverDay(closes.get(0).time());
    clock.set(ServerTime.toUtc(d2.plusDays(1).atTime(0, 20), ServerTime.Pass.FIRST));
    assertThat(settle.settle(d2).outcome()).isEqualTo(SettlementOps.Outcome.DONE);
    CommissionWithdrawalRepo.Row r = submit("10.00");
    Map<String, Object> an = (Map<String, Object>) review.review(r.id(), d2.plusDays(1)).get("anomalies");
    assertThat((Map<String, Object>) an.get("shortHold")).containsEntry("short", 1).containsEntry("total", 4).containsEntry("pct", 25).containsEntry("red", false);
  }

  /** 给这笔平仓补一笔开仓成交（同一持仓、早 seconds 秒；只追加进成交副本，不进待算） */
  void openFor(CommissionCalcMt5Fake.Deal close, long seconds) {
    Instant t = close.time().minusSeconds(seconds);
    jdbc.update("INSERT INTO deal_copy (deal, login, position_id, symbol, action, entry, volume_raw, volume_closed_raw, time_server, time_utc, server_offset, server_day,"
        + " symbol_group, seen_after_mt5_utc, raw_json) VALUES (?, ?, ?, ?, 0, 0, 10000, 0, ?, ?, 2, ?, 'Forex\\\\Major', ?, JSON_OBJECT())", next(), close.login(),
        close.deal(), close.symbol(), ServerTime.toWall(t), LocalDateTime.ofInstant(t, ZoneOffset.UTC), java.sql.Date.valueOf(ServerTime.serverDay(t)),
        LocalDateTime.ofInstant(t, ZoneOffset.UTC));
  }

  // ------------------------------------------------------------------ 只能一个（契约 G 的三条；闸门 + data_lock_waits）

  @Test
  @DisplayName("AC-11-59 真并发：C 的 10.00、2.00 两张，F1、F2 各领一张同时通过 → 都完成，佣金钱包 0 / 冻结 0，主钱包 +12.00，流水 4 条")
  void twoApprovalsAtOnce() throws Exception {
    CommissionWithdrawalRepo.Row a = submit("10.00");
    CommissionWithdrawalRepo.Row b = submit("2.00");
    claim(f1, a);
    claim(f2, b);
    List<Future<String>> fs;
    try (Gate g = Gate.wallets(env, w.cCust)) {
      fs = List.of(pool.submit(call(() -> code(() -> approve(f1, a, null)))), pool.submit(call(() -> code(() -> approve(f2, b, null)))));
      g.await(2, fs);
    }
    assertThat(List.of(fs.get(0).get(20, TimeUnit.SECONDS), fs.get(1).get(20, TimeUnit.SECONDS))).containsExactly("OK", "OK");
    assertThat(status(a)).isEqualTo("DONE");
    assertThat(status(b)).isEqualTo("DONE");
    assertThat(commission()).containsExactly(new BigDecimal("0.00"), new BigDecimal("0.00"), new BigDecimal("0.00"));
    assertThat(main()[0]).isEqualByComparingTo("12.00");
    assertThat(count("SELECT COUNT(*) FROM wallet_ledger WHERE fund_tx_id IN (?, ?) AND kind IN ('SETTLE', 'CREDIT')", a.id(), b.id())).isEqualTo(4);
  }

  @Test
  @DisplayName("契约 G 真并发：IB 撤回和财务领取同时 → 只一个成功（另一个 409），钱和单子状态对得上")
  void cancelVsClaim() throws Exception {
    CommissionWithdrawalRepo.Row r = submit("10.00");
    List<Future<String>> fs;
    try (Gate g = Gate.wallets(env, w.cCust)) {
      fs = List.of(pool.submit(call(() -> code(() -> service.cancel(w.cCust, r.requestId(), "127.0.0.1")))), pool.submit(call(() -> code(() -> claim(f1, r)))));
      g.await(2, fs);
    }
    List<String> got = List.of(fs.get(0).get(20, TimeUnit.SECONDS), fs.get(1).get(20, TimeUnit.SECONDS));
    assertThat(got).containsOnlyOnce("OK");
    if ("OK".equals(got.get(0))) {
      assertThat(status(r)).isEqualTo("WITHDRAWN");
      assertThat(commission()[1]).isEqualByComparingTo("0.00");
    } else {
      assertThat(status(r)).isEqualTo("PENDING");
      assertThat(jdbc.queryForObject("SELECT status FROM approval WHERE id = ?", String.class, approvalOf(r))).isEqualTo("CLAIMED");
      assertThat(commission()[1]).isEqualByComparingTo("10.00");
    }
  }

  @Test
  @DisplayName("契约 G 真并发：同一请求编号双击（两个请求同时提交）→ 只有一张提佣单、只冻结一次，两个请求拿回同一张")
  void doubleClick() throws Exception {
    String rid = "rq-" + next();
    List<Future<Long>> fs;
    try (Gate g = Gate.wallets(env, w.cCust)) {
      Callable<Long> one = () -> service.submit(w.cCust, new BigDecimal("10.00"), rid, "127.0.0.1").id();
      fs = List.of(pool.submit(one), pool.submit(one));
      g.await(2, fs);
    }
    assertThat(fs.get(0).get(20, TimeUnit.SECONDS)).isEqualTo(fs.get(1).get(20, TimeUnit.SECONDS));
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'COMMISSION_WITHDRAW' AND request_id = ?", w.cCust, rid)).isEqualTo(1);
    assertThat(commission()[1]).isEqualByComparingTo("10.00");
  }

  static <T> Callable<T> call(Supplier<T> s) {
    return s::get;
  }

  /** 闸门：另开一条连接（迁移账号，能读 data_lock_waits）锁住这位客户的两只钱包，等应用里的请求排到锁上再放开 */
  static final class Gate implements AutoCloseable {
    final Environment env;
    final Connection conn;

    private Gate(Environment env, Connection conn) {
      this.env = env;
      this.conn = conn;
    }

    static Connection connect(Environment env) throws SQLException {
      return DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
          env.getProperty("spring.flyway.password", ""));
    }

    static Gate wallets(Environment env, long customer) throws SQLException {
      Connection c = connect(env);
      c.setAutoCommit(false);
      try (PreparedStatement ps = c.prepareStatement("SELECT id FROM wallet WHERE customer_id = ? ORDER BY id FOR UPDATE")) {
        ps.setLong(1, customer);
        ps.executeQuery().close();
      }
      return new Gate(env, c);
    }

    /** 在等锁的事务数（任何锁：闸门的钱包行，或者排在前一个请求刚插入的唯一键后面） */
    long waiting() throws SQLException {
      try (Connection c = connect(env); Statement st = c.createStatement();
          ResultSet rs = st.executeQuery("SELECT COUNT(DISTINCT REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits")) {
        rs.next();
        return rs.getLong(1);
      }
    }

    /** 等到 n 个请求都在等锁；有请求没排队就做完了或 20 秒没到位 → 失败（没排上队就测不出并发） */
    void await(int n, List<? extends Future<?>> tasks) throws Exception {
      long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
      while (true) {
        if (waiting() >= n) return;
        for (Future<?> f : tasks) if (f.isDone()) throw new AssertionError("有请求没在锁上排队就做完了：" + f.get());
        if (System.nanoTime() > end) throw new AssertionError("20 秒内没有 " + n + " 个请求在等锁（现在 " + waiting() + " 个）");
        Thread.sleep(20);
      }
    }

    @Override
    public void close() throws SQLException {
      try {
        conn.rollback();
      } finally {
        conn.close();
      }
    }
  }
}
