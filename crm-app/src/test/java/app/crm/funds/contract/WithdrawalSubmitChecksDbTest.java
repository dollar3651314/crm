package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.funds.api.AdjustmentOps;
import app.crm.funds.api.WithdrawalPayoutOps;
import app.crm.funds.withdraw.WithdrawSettings;
import app.crm.funds.withdraw.WithdrawalPayoutService;
import app.crm.payment.deposit.DepositExceptionService;
import app.crm.testsupport.MutableClock;
import app.crm.testsupport.TestClockConfig;
import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;

/** 第 4 批 B4-4：提交前拦截、限流、补单 24 小时（AC-05-08/52/59/62/63/67/68/69/70/72/73）。 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-withdrawal-b44")
@Import(TestClockConfig.class)
class WithdrawalSubmitChecksDbTest extends WithdrawalPayoutContractSupport {
  private static final Instant T0 = Instant.parse("2026-12-19T00:00:00Z");

  @Autowired MutableClock clock;
  @Autowired WithdrawSettings settings;
  @Autowired DepositExceptionService depositExceptions;
  @Autowired WithdrawalPayoutService payouts;
  @Autowired AdjustmentOps adjustments;

  @BeforeEach
  void reset() {
    clock.set(T0);
    resetSettings();
  }

  @AfterEach
  void restore() {
    resetSettings();
  }

  private void resetSettings() {
    setParam("withdraw.enabled", "1");
    setParam("withdraw.min", "10.00");
    setParam("withdraw.max-per-tx", "50000.00");
    setParam("withdraw.max-per-day", "100000.00");
    setParam("withdraw.makeup-hold-hours", "24");
    setParam("withdraw.rate-per-minute", "3");
  }

  private void setParam(String key, String value) {
    jdbc.update("UPDATE sys_param SET param_value=? WHERE param_key=?", value, key);
  }

  @Test
  @DisplayName("AC-05-52 单笔上限 50,000、每日上限 100,000：超单笔 / 超当天都拦，提示当天剩余，边界值放行")
  void perTxAndDailyLimits() {
    setParam("withdraw.rate-per-minute", "10");
    long c = customer("200000.00");
    assertThatThrownBy(() -> ops.submit(c, "TRC20", TRON_ADDRESS, m("50000.01"), rid()))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.getMessage()).contains("单笔最多 50000.00");
        });
    assertThat(ops.submit(c, "TRC20", TRON_ADDRESS, m("50000.00"), rid()).amount()).isEqualByComparingTo("50000.00");
    assertThat(ops.submit(c, "TRC20", TRON_ADDRESS, m("45000.00"), rid()).amount()).isEqualByComparingTo("45000.00");
    assertThatThrownBy(() -> ops.submit(c, "TRC20", TRON_ADDRESS, m("6000.00"), rid()))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.getMessage()).isEqualTo("今日最多 100000.00 USDT，已提交 95000.00，剩余 5000.00 USDT");
        });
    // 当天累计正好 100,000 放行，下一笔才拦
    long d = customer("200000.00");
    assertThat(ops.submit(d, "TRC20", TRON_ADDRESS, m("50000.00"), rid()).amount()).isEqualByComparingTo("50000.00");
    assertThat(ops.submit(d, "TRC20", TRON_ADDRESS, m("50000.00"), rid()).amount()).isEqualByComparingTo("50000.00");
    assertThatThrownBy(() -> ops.submit(d, "TRC20", TRON_ADDRESS, m("1.00"), rid()))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.getMessage()).contains("剩余 0.00"));
  }

  @Test
  @DisplayName("B4-5 当天累计：已退回钱包的不占额度，退回后再提 6,000 能提交")
  void refundedDoesNotCountTowardDailyLimit() {
    setParam("withdraw.rate-per-minute", "10");
    long c = customer("200000.00");
    WithdrawalPayoutOps.View first = ops.submit(c, "TRC20", TRON_ADDRESS, m("50000.00"), rid());
    WithdrawalPayoutOps.View second = ops.submit(c, "TRC20", TRON_ADDRESS, m("45000.00"), rid());
    assertThat(first.amount()).isEqualByComparingTo("50000.00");
    assertThat(second.amount()).isEqualByComparingTo("45000.00");

    // 45,000 那张已退回钱包：当天累计只算 50,000，再提 6,000 不超 100,000。
    jdbc.update("UPDATE fund_tx SET status='REFUNDED' WHERE id=? AND type='WITHDRAW'", second.id());
    assertThat(ops.submit(c, "TRC20", TRON_ADDRESS, m("6000.00"), rid()).amount()).isEqualByComparingTo("6000.00");
  }

  @Test
  @DisplayName("AC-05-59 已有一张 6,000 在审、可用 4,000：4,000.01 提示可用余额不足，4,000 放行")
  void insufficient() {
    setParam("withdraw.rate-per-minute", "10");
    long c = customer("10000.00");
    assertThat(ops.submit(c, "TRC20", TRON_ADDRESS, m("6000.00"), rid()).amount()).isEqualByComparingTo("6000.00");
    assertThatThrownBy(() -> ops.submit(c, "TRC20", TRON_ADDRESS, m("4000.01"), rid()))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.getMessage()).isEqualTo("可用余额不足");
        });
    assertThat(ops.submit(c, "TRC20", TRON_ADDRESS, m("4000.00"), rid()).amount()).isEqualByComparingTo("4000.00");
    assertThat(jdbc.queryForObject("SELECT frozen FROM wallet WHERE customer_id=? AND kind='MAIN'", BigDecimal.class, c))
        .isEqualByComparingTo("10000.00");
  }

  @Test
  @DisplayName("AC-05-62 欠款 70、可用 0：提交 10 先提示“请先处理欠款”")
  void debt() {
    long c = customer("0.00");
    jdbc.update("UPDATE wallet SET debt=70.00 WHERE customer_id=? AND kind='MAIN'", c);
    assertThatThrownBy(() -> ops.submit(c, "TRC20", TRON_ADDRESS, m("10.00"), rid()))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.getMessage()).isEqualTo("请先处理欠款");
        });
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE type='WITHDRAW' AND customer_id=?", Integer.class, c)).isZero();
  }

  @Test
  @DisplayName("AC-05-63 补单 24 小时：10 点入账，12 点最多可提 9,000；次日 09:59:59 仍受限，10:00:00 放行")
  void makeupHold() {
    setParam("withdraw.rate-per-minute", "10");
    clock.set(Instant.parse("2026-12-09T10:00:00Z"));
    long c = customer("9000.00");
    long fundTx = realMakeup(c, "1000.00");
    assertThat(jdbc.queryForObject("SELECT makeup FROM fund_tx WHERE id=?", Integer.class, fundTx)).isEqualTo(1);
    approveAdjustment(fundTx);
    assertThat(jdbc.queryForObject("SELECT balance FROM wallet WHERE customer_id=? AND kind='MAIN'", BigDecimal.class, c))
        .isEqualByComparingTo("10000.00");

    clock.set(Instant.parse("2026-12-09T12:00:00Z"));
    assertThatThrownBy(() -> ops.submit(c, "TRC20", TRON_ADDRESS, m("9000.01"), rid()))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.getMessage()).isEqualTo("其中 1000.00 为补单入账，2026-12-10 10:00:00 起可提");
        });
    assertThat(ops.submit(c, "TRC20", TRON_ADDRESS, m("9000.00"), rid()).amount()).isEqualByComparingTo("9000.00");

    clock.set(Instant.parse("2026-12-10T09:59:59Z"));
    assertThatThrownBy(() -> ops.submit(c, "TRC20", TRON_ADDRESS, m("1000.00"), rid()))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.getMessage()).contains("其中 1000.00 为补单入账");
        });

    clock.set(Instant.parse("2026-12-10T10:00:00Z"));
    assertThat(ops.submit(c, "TRC20", TRON_ADDRESS, m("1000.00"), rid()).amount()).isEqualByComparingTo("1000.00");
  }

  @Test
  @DisplayName("AC-05-67 补单 1,000 先还欠款 300：只算 CREDIT 700，受限 700，提交 700 提示其中 700 为补单入账")
  void makeupAfterDebtRepay() {
    setParam("withdraw.rate-per-minute", "10");
    clock.set(Instant.parse("2026-12-09T10:00:00Z"));
    long c = customer("0.00");
    jdbc.update("UPDATE wallet SET debt=300.00 WHERE customer_id=? AND kind='MAIN'", c);
    long fundTx = realMakeup(c, "1000.00");
    approveAdjustment(fundTx);
    assertThat(jdbc.queryForObject("SELECT balance FROM wallet WHERE customer_id=? AND kind='MAIN'", BigDecimal.class, c))
        .isEqualByComparingTo("700.00");
    assertThat(jdbc.queryForObject("SELECT COALESCE(SUM(delta),0) FROM wallet_ledger WHERE wallet_id=? AND kind='CREDIT'"
        + " AND fund_tx_id=?", BigDecimal.class, walletId(c), fundTx)).isEqualByComparingTo("700.00");

    assertThatThrownBy(() -> ops.submit(c, "TRC20", TRON_ADDRESS, m("700.00"), rid()))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.getMessage()).isEqualTo("其中 700.00 为补单入账，2026-12-10 10:00:00 起可提");
        });
  }

  @Test
  @DisplayName("AC-05-69 提交 100 冻结后补单 50：审批通过时 150 − 50 ≥ 100，出金正常通过")
  void approvalPassesAfterMakeup() {
    setParam("withdraw.rate-per-minute", "10");
    long c = customer("100.00");
    WithdrawalPayoutOps.View v = ops.submit(c, "TRC20", TRON_ADDRESS, m("100.00"), rid());
    long adj = realMakeup(c, "50.00");
    approveAdjustment(adj);
    clock.set(Instant.now());
    approveWithdrawal(v.id());
    assertThat(ops.get(v.id()).status()).isEqualTo(WithdrawalPayoutOps.PAYING);
  }

  @Test
  @DisplayName("AC-05-70 补单 50、正常 100；提 100 后扣回 50：审批先被拦，满 24 小时后重新领取通过")
  void approvalRejectsAfterMakeupClawback() {
    setParam("withdraw.rate-per-minute", "10");
    Instant now = Instant.now();
    clock.set(now.minus(Duration.ofHours(25)));
    long c = customer("100.00");
    long makeup = realMakeup(c, "50.00");
    approveAdjustment(makeup);
    clock.set(now.minus(Duration.ofHours(24)));
    WithdrawalPayoutOps.View v = ops.submit(c, "TRC20", TRON_ADDRESS, m("100.00"), rid());
    long subtract = adjustments.createForCustomer(financeCtx(), c, app.crm.funds.api.AdjustmentOps.SUBTRACT,
        m("50.00"), app.crm.funds.api.AdjustmentOps.NORMAL, null, "扣回补单");
    approveAdjustment(subtract);
    assertThat(jdbc.queryForObject("SELECT balance FROM wallet WHERE customer_id=? AND kind='MAIN'", BigDecimal.class, c))
        .isEqualByComparingTo("100.00");

    long aid = ops.approvalId(v.id());
    Reviewer r = withdrawalReviewer();
    assertThatThrownBy(() -> tx(() -> { center.claim(r, aid); center.approve(r, aid); return null; }))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.code()).isEqualTo("HANDLER_REJECTED");
          assertThat(e.getMessage()).contains("补单入账未满 24 小时，可出金额不足");
        });

    clock.set(Instant.now());
    tx(() -> { center.claim(r, aid); center.approve(r, aid); return null; });
    assertThat(ops.get(v.id()).status()).isEqualTo(WithdrawalPayoutOps.PAYING);
  }

  @Test
  @DisplayName("AC-05-72 每分钟 3 次：失败和重复请求都计数；10:00:40 第 4 次被拦，10:01:00 新窗口放行")
  void rateLimitAndReplay() {
    clock.set(Instant.parse("2026-12-09T10:00:05Z"));
    long c = customer("500.00");
    assertThatThrownBy(() -> ops.submit(c, "TRC20", TRON_ADDRESS, m("900.00"), rid()))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.getMessage()).isEqualTo("可用余额不足"));
    String same = rid();
    WithdrawalPayoutOps.View a = ops.submit(c, "TRC20", TRON_ADDRESS, m("10.00"), same);
    assertThat(ops.submit(c, "TRC20", TRON_ADDRESS, m("10.00"), same).id()).isEqualTo(a.id());
    assertThat(ops.submit(c, "TRC20", TRON_ADDRESS, m("10.00"), rid()).amount()).isEqualByComparingTo("10.00");
    clock.set(Instant.parse("2026-12-09T10:00:40Z"));
    assertThatThrownBy(() -> ops.submit(c, "TRC20", TRON_ADDRESS, m("10.00"), rid()))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(429);
          assertThat(e.code()).isEqualTo("WITHDRAW_RATE_LIMITED");
          assertThat(e.getMessage()).isEqualTo("操作太频繁，请 1 分钟后再试");
        });
    assertThat(jdbc.queryForObject("SELECT frozen FROM wallet WHERE customer_id=? AND kind='MAIN'", BigDecimal.class, c))
        .isEqualByComparingTo("20.00");
    clock.set(Instant.parse("2026-12-09T10:01:00Z"));
    assertThat(ops.submit(c, "TRC20", TRON_ADDRESS, m("10.00"), rid()).amount()).isEqualByComparingTo("10.00");
  }

  @Test
  @DisplayName("默认设置：开关开、下限 10、单笔 50,000、每日 100,000、补单 24 小时、每分钟 3 次")
  void defaultSettingsKept() {
    WithdrawSettings.Snapshot s = settings.snapshot();
    assertThat(s.enabled()).isTrue();
    assertThat(s.min()).isEqualByComparingTo("10.00");
    assertThat(s.maxPerTx()).isEqualByComparingTo("50000.00");
    assertThat(s.maxPerDay()).isEqualByComparingTo("100000.00");
    assertThat(s.makeupHoldHours()).isEqualTo(24);
    assertThat(s.ratePerMinute()).isEqualTo(3);
  }

  @Test
  @DisplayName("改设置立即生效：单笔上限改成 100 后 101 被拦、100 放行；改设置要原因")
  void settingsApplyImmediatelyKept() {
    settings.update(true, m("10.00"), m("100.00"), m("1000.00"), 24, 3, "调低单笔上限", 1L, "测试", "127.0.0.1");
    long c = customer("1000.00");
    assertThatThrownBy(() -> ops.submit(c, "TRC20", TRON_ADDRESS, m("100.01"), rid()))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.getMessage()).contains("单笔最多 100.00"));
    assertThat(ops.submit(c, "TRC20", TRON_ADDRESS, m("100.00"), rid()).amount()).isEqualByComparingTo("100.00");
    assertThatThrownBy(() -> settings.update(false, m("10.00"), m("100.00"), m("1000.00"), 24, 3, " ", 1L, "测试", "127.0.0.1"))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.status()).isEqualTo(400));
  }

  @Test
  @DisplayName("出金开关关：提交返回 503 WITHDRAW_DISABLED，不建单")
  void switchOffKept() {
    setParam("withdraw.enabled", "0");
    long c = customer("1000.00");
    assertThatThrownBy(() -> ops.submit(c, "TRC20", TRON_ADDRESS, m("100.00"), rid()))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(503);
          assertThat(e.code()).isEqualTo("WITHDRAW_DISABLED");
        });
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE type='WITHDRAW' AND customer_id=?", Integer.class, c)).isZero();
  }

  @Test
  @DisplayName("付款中被 TopUP 回 rejected 记 PAYOUT_UNKNOWN，门户状态文案为结果不明")
  void payoutUnknownStatusKept() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = ops.submit(c, "TRC20", TRON_ADDRESS, m("100.00"), rid());
    jdbc.update("UPDATE fund_tx SET status='PAYING' WHERE id=?", v.id());
    payouts.applyPayout(v.id(), "rejected", null, "审核拒绝");
    assertThat(ops.get(v.id()).status()).isEqualTo(WithdrawalPayoutOps.PAYOUT_UNKNOWN);
  }

  private AdminContext financeCtx() {
    Reviewer r = reviewer();
    return new AdminContext(r.staffId(), "财务调账", r.emailLc(), "fin", Set.of("ZJ-07"), "127.0.0.1", "x", false, "ALL");
  }

  private Reviewer withdrawalReviewer() {
    Reviewer r = reviewer();
    return new Reviewer(r.staffId(), "出金审批", r.emailLc(), false, Set.of(Reviewer.VIEW_PERM, "SP-05"), null, "127.0.0.1");
  }

  private void approveWithdrawal(long fundTxId) {
    long aid = ops.approvalId(fundTxId);
    Reviewer r = withdrawalReviewer();
    tx(() -> {
      center.claim(r, aid);
      center.approve(r, aid);
      return null;
    });
  }

  // ---------------------------------------------------------------- 真入金异常补差

  private long realMakeup(long customerId, String amount) {
    Reviewer staff = reviewer();
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at)"
        + " SELECT ?, ?, ?, id, 'ACTIVE', ?, ? FROM role ORDER BY id LIMIT 1",
        "fin" + UUID.randomUUID() + "@example.test", "fin" + UUID.randomUUID() + "@example.test", "财务补差",
        "$2a$10$abcdefghijklmnopqrstuv", LocalDateTime.now());
    long staffId = jdbc.queryForObject("SELECT MAX(id) FROM staff", Long.class);
    String event = "b44-" + UUID.randomUUID();
    KeyHolder keys = new GeneratedKeyHolder();
    jdbc.update(con -> {
      PreparedStatement ps = con.prepareStatement("INSERT INTO provider_callback (provider, event_id, callback_type,"
          + " verify_result, handle_result, customer_id, paid_amount, raw_body, received_at_utc, finance_status, claimed_by)"
          + " VALUES ('TOPUP', ?, 'deposit', 'VALID', 'DIFFERENT_AMOUNT', ?, ?, '{}', ?, 'CLAIMED', ?)",
          Statement.RETURN_GENERATED_KEYS);
      ps.setString(1, event);
      ps.setLong(2, customerId);
      ps.setBigDecimal(3, m(amount));
      ps.setObject(4, LocalDateTime.now());
      ps.setLong(5, staffId);
      return ps;
    }, keys);
    long cbId = keys.getKey().longValue();
    AdminContext fin = new AdminContext(staffId, "财务补差", "fin-b44@example.test", "fin", Set.of("ZJ-08"),
        "127.0.0.1", "x", false, "ALL");
    return depositExceptions.createAdjustment(fin, cbId, "TopUP 核实 " + amount);
  }

  private void approveAdjustment(long fundTxId) {
    long aid = jdbc.queryForObject("SELECT id FROM approval WHERE type='ADJUSTMENT' AND ref_id=?",
        Long.class, String.valueOf(fundTxId));
    Reviewer staff = reviewer();
    Reviewer fin = new Reviewer(staff.staffId(), "财务审批", staff.emailLc(), false,
        Set.of(Reviewer.VIEW_PERM, "ZJ-08"), null, "127.0.0.1");
    tx(() -> {
      center.claim(fin, aid);
      center.approve(fin, aid);
      return null;
    });
  }
}
