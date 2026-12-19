package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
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
  @DisplayName("AC-05-52 单笔上限 50,000、每日上限 100,000：超单笔 / 超当天都拦，边界值放行")
  void perTxAndDailyLimits() {
    setParam("withdraw.rate-per-minute", "10");
    long c = customer("200000.00");
    assertThatThrownBy(() -> ops.submit(c, "TRC20", TRON_ADDRESS, m("50000.01"), rid()))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.getMessage()).contains("单笔最多");
        });
    assertThat(ops.submit(c, "TRC20", TRON_ADDRESS, m("50000.00"), rid()).amount()).isEqualByComparingTo("50000.00");
    assertThat(ops.submit(c, "TRC20", TRON_ADDRESS, m("50000.00"), rid()).amount()).isEqualByComparingTo("50000.00");
    assertThatThrownBy(() -> ops.submit(c, "TRC20", TRON_ADDRESS, m("1.00"), rid()))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.getMessage()).contains("今日最多");
        });
  }

  @Test
  @DisplayName("AC-05-59 可用余额不足：余额 100，提交 200 被拦，不建单不冻结")
  void insufficient() {
    long c = customer("100.00");
    assertThatThrownBy(() -> ops.submit(c, "TRC20", TRON_ADDRESS, m("200.00"), rid()))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.getMessage()).contains("可用余额不足");
        });
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE type='WITHDRAW' AND customer_id=?", Integer.class, c)).isZero();
  }

  @Test
  @DisplayName("AC-05-62 欠款：有欠款先拦，提示“请先处理欠款”")
  void debt() {
    long c = customer("0.00");
    jdbc.update("UPDATE wallet SET debt=300.00 WHERE customer_id=? AND kind='MAIN'", c);
    assertThatThrownBy(() -> ops.submit(c, "TRC20", TRON_ADDRESS, m("100.00"), rid()))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.getMessage()).isEqualTo("请先处理欠款");
        });
  }

  @Test
  @DisplayName("AC-05-63 补单入账 24 小时内不能出金：真入金异常发起补差 → 审批入账 → 提交被拦 → 拨过 24 小时后放行")
  void makeupHold() {
    long c = customer("0.00");
    long fundTx = realMakeup(c, "500.00");
    assertThat(jdbc.queryForObject("SELECT makeup FROM fund_tx WHERE id=?", Integer.class, fundTx)).isEqualTo(1);
    approveAdjustment(fundTx);
    assertThat(jdbc.queryForObject("SELECT balance FROM wallet WHERE customer_id=? AND kind='MAIN'", BigDecimal.class, c))
        .isEqualByComparingTo("500.00");

    assertThatThrownBy(() -> ops.submit(c, "TRC20", TRON_ADDRESS, m("100.00"), rid()))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.getMessage()).contains("其中 500.00 为补单入账").contains("起可提");
        });

    clock.advance(Duration.ofHours(25));
    assertThat(ops.submit(c, "TRC20", TRON_ADDRESS, m("100.00"), rid()).amount()).isEqualByComparingTo("100.00");
  }

  @Test
  @DisplayName("AC-05-67 补单 1,000 先还欠款 300：只算 CREDIT 700，受限 700，提交 700 提示其中 700 为补单入账")
  void makeupAfterDebtRepay() {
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
          assertThat(e.getMessage()).contains("其中 700.00 为补单入账");
        });
  }

  @Test
  @DisplayName("AC-05-68 出金设置默认值：开关开、下限 10、单笔 50,000、每日 100,000、补单 24 小时、每分钟 3 次")
  void defaults() {
    WithdrawSettings.Snapshot s = settings.snapshot();
    assertThat(s.enabled()).isTrue();
    assertThat(s.min()).isEqualByComparingTo("10.00");
    assertThat(s.maxPerTx()).isEqualByComparingTo("50000.00");
    assertThat(s.maxPerDay()).isEqualByComparingTo("100000.00");
    assertThat(s.makeupHoldHours()).isEqualTo(24);
    assertThat(s.ratePerMinute()).isEqualTo(3);
  }

  @Test
  @DisplayName("AC-05-69 改设置立即生效：单笔上限改成 100 后 101 被拦、100 放行；改设置要原因")
  void settingsApplyImmediately() {
    settings.update(true, m("10.00"), m("100.00"), m("1000.00"), 24, 3, "调低单笔上限", 1L, "测试", "127.0.0.1");
    long c = customer("1000.00");
    assertThatThrownBy(() -> ops.submit(c, "TRC20", TRON_ADDRESS, m("100.01"), rid()))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.getMessage()).contains("单笔最多 100.00"));
    assertThat(ops.submit(c, "TRC20", TRON_ADDRESS, m("100.00"), rid()).amount()).isEqualByComparingTo("100.00");
    assertThatThrownBy(() -> settings.update(false, m("10.00"), m("100.00"), m("1000.00"), 24, 3, " ", 1L, "测试", "127.0.0.1"))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.status()).isEqualTo(400));
  }

  @Test
  @DisplayName("AC-05-70 出金开关关：提交返回 503 WITHDRAW_DISABLED，不建单")
  void switchOff() {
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
  @DisplayName("AC-05-72 / AC-05-73 每分钟 3 次：前 3 次放行，第 4 次 429；同一请求编号重复提交不计数、原样返回")
  void rateLimitAndReplay() {
    long c = customer("1000.00");
    String first = rid();
    WithdrawalPayoutOps.View a = ops.submit(c, "TRC20", TRON_ADDRESS, m("10.00"), first);
    assertThat(ops.submit(c, "TRC20", TRON_ADDRESS, m("11.00"), rid()).amount()).isEqualByComparingTo("11.00");
    assertThat(ops.submit(c, "TRC20", TRON_ADDRESS, m("12.00"), rid()).amount()).isEqualByComparingTo("12.00");
    assertThatThrownBy(() -> ops.submit(c, "TRC20", TRON_ADDRESS, m("13.00"), rid()))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(429);
          assertThat(e.code()).isEqualTo("WITHDRAW_RATE_LIMITED");
        });
    assertThat(ops.submit(c, "TRC20", TRON_ADDRESS, m("10.00"), first).id()).isEqualTo(a.id());
    assertThatThrownBy(() -> ops.submit(c, "TRC20", TRON_ADDRESS, m("14.00"), rid()))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.status()).isEqualTo(429));
  }

  @Test
  @DisplayName("AC-05-08 出金结果不明：付款中被 TopUP 回 rejected 记 PAYOUT_UNKNOWN，门户状态文案为结果不明")
  void unknownResult() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = ops.submit(c, "TRC20", TRON_ADDRESS, m("100.00"), rid());
    jdbc.update("UPDATE fund_tx SET status='PAYING' WHERE id=?", v.id());
    payouts.applyPayout(v.id(), "rejected", null, "审核拒绝");
    assertThat(ops.get(v.id()).status()).isEqualTo(WithdrawalPayoutOps.PAYOUT_UNKNOWN);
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
