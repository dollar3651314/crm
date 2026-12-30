package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.error.BizException;
import app.crm.funds.api.WithdrawalPayoutOps;
import app.crm.funds.api.WithdrawalSuspendOps;
import app.crm.payment.fake.FakeTopUp;
import java.math.BigDecimal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/** B4-6 AC-05-80：TG-1 上线后，撤回前按单号查到已有付款。 */
@SpringBootTest(properties = {
    "crm.withdraw.payout-query-ms=3600000", "crm.withdraw.payout-query-initial-delay-ms=3600000",
    "crm.payment.topup.tg1=true",
    "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-withdrawal-suspend-tg1"})
class WithdrawalSuspendTg1AcDbTest extends WithdrawalSuspendContractSupport {
  @BeforeEach
  void tg1() {
    TOPUP.tg1 = true;
  }

  @Test
  @DisplayName("AC-05-80 TG-1 查到已有付款：不让撤，状态转付款不明、冻结不变，进财务待办")
  void ac0580Tg1ExistingPaymentBlocksWithdraw() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = waitPayment(c, "100.00");
    assertThat(tx(() -> suspend.add(v.id(), WithdrawalSuspendOps.RISK, SYSTEM))).isTrue();
    assertSuspended(v.id(), WithdrawalSuspendOps.RISK);

    FakeTopUp.Withdrawal existing = TOPUP.addWithdrawal("tron", TRON_ADDRESS, new BigDecimal("100.00"), v.txNo());
    assertThat(existing).isNotNull();

    assertThatThrownBy(() -> suspend.withdrawByCustomer(c, v.id(), IP))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.code()).isEqualTo(WithdrawalSuspendOps.STATE_CHANGED);
          assertThat(e.getMessage()).contains("状态已变化");
        });
    assertThat(ops.get(v.id()).status()).as("查到已有付款，转付款不明").isEqualTo("PAYOUT_UNKNOWN");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE id=? AND status='PAYOUT_UNKNOWN'", Long.class, v.id())).isEqualTo(1);
    assertWallet(c, "1000.00", "100.00", "0.00");
    // 财务在后台看得到这句说明：不露内部编号（crm-regression-fix-b 🟡15，原来写"TG-1 查到…"）
    assertThat(jdbc.queryForObject("SELECT reason FROM fund_tx WHERE id=?", String.class, v.id())).contains("TopUP 查到已有付款").doesNotContain("TG-1");
    assertThat(counting.unfreezesOf(c)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE id=? AND unknown_at_utc IS NOT NULL", Long.class, v.id())).isEqualTo(1);
  }
}
