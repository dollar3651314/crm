package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.Reviewer;
import app.crm.funds.api.WithdrawalPayoutOps;
import app.crm.funds.withdraw.WithdrawalPayoutService;
import app.crm.payment.fake.FakeTopUp;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/** B4-5：TG-1 上线后的 24 小时门禁、按商户单号查回、409 重复单核对。 */
@SpringBootTest(properties = {
    "crm.withdraw.payout-query-ms=3600000", "crm.withdraw.payout-query-initial-delay-ms=3600000",
    "crm.payment.topup.tg1=true",
    "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-withdrawal-payout-tg1"})
class WithdrawalPayoutTg1DbTest extends WithdrawalPayoutContractSupport {
  @Autowired
  WithdrawalPayoutService svc;

  @BeforeEach
  void tg1() {
    TOPUP.tg1 = true;
  }

  private WithdrawalPayoutOps.View approve(long customerId, String amount) {
    TOPUP.tg1 = true;
    return approve(ops.submit(customerId, "TRC20", TRON_ADDRESS, m(amount), rid()));
  }

  private WithdrawalPayoutOps.View approve(WithdrawalPayoutOps.View pending) {
    long aid = ops.approvalId(pending.id());
    Reviewer r = reviewer();
    tx(() -> center.claim(r, aid));
    tx(() -> {
      center.approve(r, aid);
      return null;
    });
    return ops.get(pending.id());
  }

  private AdminContext admin() {
    return new AdminContext(1, "财务", "finance@example.test", "sa", Set.of("KH-17", "ZJ-05"), "127.0.0.1", null, false, "ALL");
  }

  private WithdrawalPayoutOps.View unknownNoPayout(long c) {
    TOPUP.loseWithdrawReply = true;
    WithdrawalPayoutOps.View v = approve(c, "100.00");
    assertThat(v.status()).isEqualTo("PAYOUT_UNKNOWN");
    assertThat(v.payoutNo()).isNull();
    return v;
  }

  @Test
  @DisplayName("AC-05-04 TG-1 上线：超时后回终态关闭，财务可点退回；退回只走站内信")
  void timeoutThenClosedRefund() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = unknownNoPayout(c);
    FakeTopUp.Withdrawal tu = TOPUP.byMerchantRef(v.txNo()).orElseThrow();
    TOPUP.moveWithdrawal(tu.no, "cancelled", null, "closed");

    assertThat(svc.queryRound()).isGreaterThanOrEqualTo(1);
    @SuppressWarnings("unchecked")
    Map<String, Object> detail = svc.adminDetail(v.id(), admin());
    assertThat(detail.get("status")).isEqualTo("PAYOUT_UNKNOWN");
    assertThat(detail.get("refundable")).isEqualTo(true);

    svc.refund(v.id(), "TopUP 已关闭", null, admin());
    assertThat(ops.get(v.id()).status()).isEqualTo("REFUNDED");
    assertWallet(c, "1000.00", "0.00");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id=? AND title_zh='出金已退回钱包'", Long.class, c))
        .isEqualTo(1);
  }

  @Test
  @DisplayName("AC-05-13 a TopUP 终态失败：不自动退款，财务可立即点退回")
  void failedTerminalRefundable() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = paying(c, "100.00");
    FakeTopUp.Callback failed = TOPUP.moveWithdrawal(v.payoutNo(), "failed", null, "failed");
    deliver(failed);

    WithdrawalPayoutOps.View after = ops.get(v.id());
    assertThat(after.status()).isEqualTo("PAYOUT_UNKNOWN");
    assertWallet(c, "1000.00", "100.00");
    assertThat(counting.unfreezesOf(c)).isZero();
    @SuppressWarnings("unchecked")
    Map<String, Object> detail = svc.adminDetail(v.id(), admin());
    assertThat(detail.get("payoutState")).isEqualTo("FAILED");
    assertThat(detail.get("refundable")).isEqualTo(true);
  }

  @Test
  @DisplayName("AC-05-13 b TG-1 上线：状态不明未满 24 小时不能退，满 24 小时可退")
  void twentyFourHourGate() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = unknownNoPayout(c);

    LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
    jdbc.update("UPDATE fund_tx SET unknown_at_utc=? WHERE id=?", now.minusSeconds(86390), v.id());
    assertThat(svc.adminDetail(v.id(), admin()).get("refundable")).isEqualTo(false);

    jdbc.update("UPDATE fund_tx SET unknown_at_utc=? WHERE id=?", now.minusSeconds(86400), v.id());
    assertThat(svc.adminDetail(v.id(), admin()).get("refundable")).isEqualTo(true);
    assertThat(svc.adminDetail(v.id(), admin()).get("needManualCheck")).isEqualTo(false);
  }

  @Test
  @DisplayName("AC-05-13 a 409 查回金额/地址/链一致：认回原单，可继续查询")
  void duplicateSamePaymentAdopted() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View pending = ops.submit(c, "TRC20", TRON_ADDRESS, m("100.00"), rid());
    FakeTopUp.Withdrawal existing = TOPUP.addWithdrawal("tron", TRON_ADDRESS, m("100.00"), pending.txNo());
    assertThat(TOPUP.byMerchantRef(pending.txNo())).isPresent();

    WithdrawalPayoutOps.View v = approve(pending);
    assertThat(v.status()).isEqualTo("PAYING");
    assertThat(v.payoutNo()).isEqualTo(existing.no);
    assertThat(topupPayouts(v.txNo())).isEqualTo(1);
  }

  @Test
  @DisplayName("AC-05-13 a 409 查回金额对不上：标查回对不上，禁止退回")
  void duplicateMismatchBlocksRefund() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View pending = ops.submit(c, "TRC20", TRON_ADDRESS, m("100.00"), rid());
    TOPUP.addWithdrawal("tron", TRON_ADDRESS, m("99.00"), pending.txNo());

    WithdrawalPayoutOps.View v = approve(pending);
    assertThat(v.status()).isEqualTo("PAYOUT_UNKNOWN");
    assertThat(jdbc.queryForObject("SELECT payout_mismatch FROM fund_tx WHERE id=?", Boolean.class, v.id())).isTrue();
    @SuppressWarnings("unchecked")
    Map<String, Object> detail = svc.adminDetail(v.id(), admin());
    assertThat(detail.get("refundable")).isEqualTo(false);
    assertThat(String.valueOf(detail.get("refundBlockedReason"))).contains("对不上");
    assertThat(detail.get("refundBlockedCode")).as("crm-batch-b#1：原因码").isEqualTo("MISMATCH");
    assertThat(detail.get("refundBlockedDiff")).isNull();
  }
}
