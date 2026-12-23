package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.funds.api.WithdrawalPayoutOps;
import app.crm.funds.api.WithdrawalSuspendOps;
import app.crm.funds.withdraw.WithdrawalPayoutService;
import app.crm.payment.fake.FakeTopUp;
import app.crm.risk.internal.RiskRestrictionService;
import java.math.BigDecimal;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** B4-6：7 条 AC 的接口级用例（TopUP 用假服务，金额/状态按需求原文）。 */
class WithdrawalSuspendAcDbTest extends WithdrawalSuspendContractSupport {
  @Autowired
  WithdrawalPayoutService svc;
  @Autowired
  RiskRestrictionService risk;

  private AdminContext admin() {
    return new AdminContext(1, "财务", "finance@example.test", "sa", Set.of("KH-17", "ZJ-05"), "127.0.0.1", null, false, "ALL");
  }

  private long restrict(long customerId) {
    String no = jdbc.queryForObject("SELECT customer_no FROM customer WHERE id=?", String.class, customerId);
    return ((Number) risk.add(admin(), no, "WITHDRAWAL", "风控 R1", true).get("id")).longValue();
  }

  private void unrestrict(long restrictionId) {
    risk.release(admin(), restrictionId, "WITHDRAWAL", "R1 解除", true);
  }

  private WithdrawalPayoutOps.View approve(long customerId, String amount) {
    WithdrawalPayoutOps.View v = ops.submit(customerId, "TRC20", TRON_ADDRESS, m(amount), rid());
    long aid = ops.approvalId(v.id());
    Reviewer r = reviewer();
    tx(() -> center.claim(r, aid));
    tx(() -> {
      center.approve(r, aid);
      return null;
    });
    return ops.get(v.id());
  }

  @Test
  @DisplayName("AC-05-61 待付款挂起中客户撤回：已撤回、只解冻一次、单号作废，恢复后不再发")
  void ac0561WithdrawWhileSuspended() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = waitPayment(c, "1000.00");
    long r = restrict(c);
    assertSuspended(v.id(), WithdrawalSuspendOps.RISK);

    assertThat(tryWithdraw(c, v.id())).isEqualTo(WITHDRAWN);
    assertThat(ops.get(v.id()).status()).isEqualTo(WITHDRAWN);
    assertWallet(c, "1000.00", "0.00", "0.00");
    assertThat(counting.unfreezesOf(c)).isEqualTo(1);
    assertThat(accepted(v)).isZero();

    unrestrict(r);
    svc.resendRound();
    assertThat(accepted(v)).as("单号作废，恢复后不再发").isZero();
    assertThat(ops.get(v.id()).status()).isEqualTo(WITHDRAWN);
    assertThat(activePayoutSuspendRows(v.id())).isZero();
  }

  @Test
  @DisplayName("AC-05-71 审批阶段风控 + 冲正：两个原因都在；风控解除仍挂起；撤冲正后才回待领取")
  void ac0571ApprovalStageTwoReasons() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = ops.submit(c, "TRC20", TRON_ADDRESS, m("60.00"), rid());
    long r = restrict(c);
    assertThat(approvalStatus(ops.approvalId(v.id()))).isEqualTo("SUSPENDED");

    assertThat(tx(() -> suspend.add(v.id(), WithdrawalSuspendOps.REVERSAL, SYSTEM))).isTrue();
    assertThat(suspend.activeReasons(v.id())).containsExactlyInAnyOrder(WithdrawalSuspendOps.RISK, WithdrawalSuspendOps.REVERSAL);

    unrestrict(r);
    assertThat(approvalStatus(ops.approvalId(v.id()))).isEqualTo("SUSPENDED");
    assertThat(suspend.activeReasons(v.id())).containsExactly(WithdrawalSuspendOps.REVERSAL);

    assertThat(tx(() -> suspend.remove(v.id(), WithdrawalSuspendOps.REVERSAL, SYSTEM))).isTrue();
    assertThat(approvalStatus(ops.approvalId(v.id()))).isEqualTo("PENDING");
    assertThat(suspend.activeReasons(v.id())).isEmpty();

    Reviewer reviewer = reviewer();
    tx(() -> center.claim(reviewer, ops.approvalId(v.id())));
    assertThat(approvalStatus(ops.approvalId(v.id()))).isEqualTo("CLAIMED");
  }

  @Test
  @DisplayName("AC-05-76 有欠款不放款：审批被拦、单子留在审核中；入金还清后再审批通过")
  void ac0576DebtBlocksApproval() {
    long c = customer("50.00");
    WithdrawalPayoutOps.View v = ops.submit(c, "TRC20", TRON_ADDRESS, m("50.00"), rid());
    long aid = ops.approvalId(v.id());
    claw(c, "70.00");
    assertWallet(c, "50.00", "50.00", "70.00");

    Reviewer r = reviewer();
    tx(() -> center.claim(r, aid));
    assertThatThrownBy(() -> tx(() -> {
      center.approve(r, aid);
      return null;
    })).isInstanceOfSatisfying(BizException.class, e -> {
      assertThat(e.status()).isEqualTo(409);
      // ApprovalCenter 统一把业务处理器的拒绝包成 HANDLER_REJECTED；原文案仍在 message 里。
      assertThat(e.code()).isEqualTo("HANDLER_REJECTED");
      assertThat(e.getMessage()).contains("客户有欠款 70.00，请先处理");
    });
    assertThat(ops.get(v.id()).status()).isEqualTo("PENDING");
    assertThat(approvalStatus(aid)).isEqualTo("CLAIMED");

    txLocked(c, () -> wallet.credit(c, MAIN, m("70.00"), null));
    assertWallet(c, "50.00", "50.00", "0.00");
    tx(() -> {
      center.approve(r, aid);
      return null;
    });
    assertThat(ops.get(v.id()).status()).isEqualTo("PAYING");
    assertThat(accepted(v)).isEqualTo(1);
    deliver(TOPUP.moveWithdrawal(ops.get(v.id()).payoutNo(), "completed", "0xac0576", null));
    assertThat(ops.get(v.id()).status()).isEqualTo("DONE");
  }

  @Test
  @DisplayName("AC-05-77 待付款风控挂起：挂起期间 0 次请求；解除后同一单号自动再发并完成，全程无“已挂起”字样")
  void ac0577RiskReleaseResendsSameRef() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = waitPayment(c, "100.00");
    long r = restrict(c);
    assertSuspended(v.id(), WithdrawalSuspendOps.RISK);
    assertThat(accepted(v)).as("挂起期间 TopUP 收到 0 次请求").isZero();
    assertThat(ops.get(v.id()).status()).isEqualTo(WAIT_PAYMENT);

    unrestrict(r);
    assertThat(suspend.activeReasons(v.id())).isEmpty();
    svc.resendRound();
    WithdrawalPayoutOps.View sent = ops.get(v.id());
    assertThat(sent.status()).isEqualTo("PAYING");
    assertThat(sent.payoutNo()).isNotNull();
    assertThat(accepted(v)).as("同一单号只发一笔").isEqualTo(1);

    deliver(TOPUP.moveWithdrawal(sent.payoutNo(), "completed", "0xac0577", null));
    assertThat(ops.get(v.id()).status()).isEqualTo("DONE");
    assertThat(accepted(v)).isEqualTo(1);
    assertThat(counting.settlesOf(c)).isEqualTo(1);
  }

  @Test
  @DisplayName("AC-05-78 待付款欠款：发前查到欠款挂起、不发；还清后自动撤原因，同一单号发出并完成（按 Q2 B 用 insufficient_balance 代替暂停打款）")
  void ac0578DebtSuspendsBeforeSend() {
    long c = customer("100.00");
    WithdrawalPayoutOps.View v = waitPayment(c, "100.00");
    claw(c, "30.00");
    assertWallet(c, "100.00", "100.00", "30.00");

    svc.resendRound();
    assertSuspended(v.id(), WithdrawalSuspendOps.DEBT);
    assertThat(accepted(v)).as("有欠款不发").isZero();

    txLocked(c, () -> wallet.credit(c, MAIN, m("30.00"), null));
    assertThat(suspend.activeReasons(v.id())).as("欠款还到 0，DEBT 自动撤掉").isEmpty();
    svc.resendRound();
    WithdrawalPayoutOps.View sent = ops.get(v.id());
    assertThat(sent.status()).isEqualTo("PAYING");
    assertThat(accepted(v)).isEqualTo(1);
    deliver(TOPUP.moveWithdrawal(sent.payoutNo(), "completed", "0xac0578", null));
    assertThat(ops.get(v.id()).status()).isEqualTo("DONE");
  }

  @Test
  @DisplayName("AC-05-79 撤回与解除只成功一个：撤回先到不再发；解除先到回待付款并发出，撤回提示状态已变化")
  void ac0579WithdrawAndReleaseRace() {
    long c1 = customer("1000.00");
    WithdrawalPayoutOps.View v1 = waitPayment(c1, "100.00");
    long r1 = restrict(c1);
    assertThat(tryWithdraw(c1, v1.id())).isEqualTo(WITHDRAWN);
    unrestrict(r1);
    svc.resendRound();
    assertThat(accepted(v1)).isZero();
    assertWallet(c1, "1000.00", "0.00", "0.00");

    long c2 = customer("1000.00");
    WithdrawalPayoutOps.View v2 = waitPayment(c2, "100.00");
    long r2 = restrict(c2);
    unrestrict(r2);
    svc.resendRound();
    assertThat(ops.get(v2.id()).status()).isEqualTo("PAYING");
    assertThat(tryWithdraw(c2, v2.id())).isEqualTo("STATE_CHANGED");
    assertThat(counting.unfreezesOf(c2)).isZero();
    assertThat(accepted(v2)).isEqualTo(1);
    assertWallet(c2, "1000.00", "100.00", "0.00");
  }

}
