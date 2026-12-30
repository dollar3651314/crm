package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.funds.api.WithdrawalPayoutOps;
import app.crm.funds.withdraw.WithdrawalApprovalHandler;
import app.crm.payment.fake.FakeTopUp;
import java.math.BigDecimal;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/** 第 4 批 B4-1 的 AC 用例（契约 C 之外的验收点）：审批类型、两位小数、门户提交 → 审批 → 回调 → 通知。 */
@SpringBootTest(properties = {
    "crm.withdraw.payout-query-ms=3600000", "crm.withdraw.payout-query-initial-delay-ms=3600000",
    "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-withdrawal-b4"})
@ActiveProfiles("test")
@Import(WithdrawalPayoutContractSupport.Config.class)
class WithdrawalB4DbTest extends WithdrawalPayoutContractSupport {
  @Test
  @DisplayName("AC-16-01 出金审批类型：WITHDRAW、审核权限 SP-05、时限 1440 分钟、启用")
  void approvalType() {
    Map<String, Object> row = jdbc.queryForMap("SELECT review_perm, deadline_minutes, enabled FROM approval_type WHERE type='WITHDRAW'");
    assertThat(row.get("review_perm")).isEqualTo("SP-05");
    assertThat(((Number) row.get("deadline_minutes")).intValue()).isEqualTo(1440);
    assertThat(row.get("enabled")).isEqualTo(true);
  }

  @Test
  @DisplayName("AC-34-54 出金金额最多两位小数：100.000 被拒、100.00 可提交，冻结金额 100.00")
  void amountTwoDecimals() {
    long c = customer("1000.00");
    assertThatThrownBy(() -> ops.submit(c, "TRC20", TRON_ADDRESS, new BigDecimal("100.000"), rid()))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.status()).isEqualTo(400));
    WithdrawalPayoutOps.View v = ops.submit(c, "TRC20", TRON_ADDRESS, new BigDecimal("100.00"), rid());
    assertThat(v.amount()).isEqualByComparingTo("100.00");
    assertWallet(c, "1000.00", "100.00");
  }

  @Test
  @DisplayName("AC-05-02 / AC-05-55 / AC-05-56 审批通过直接付款中：冻结 1,000.00；首次出金不二审")
  void directPaying() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = paying(c, "1000.00");
    assertThat(v.status()).isEqualTo("PAYING");
    assertWallet(c, "1000.00", "1000.00");
  }

  @Test
  @DisplayName("AC-05-57 4,999.99 和 5,000.00 都直接付款中；5,000.00 的审批 payload 带 LARGE")
  void largeFlag() {
    long c = customer("20000.00");
    WithdrawalPayoutOps.View a = paying(c, "4999.99");
    WithdrawalPayoutOps.View b = paying(c, "5000.00");
    assertThat(a.status()).isEqualTo("PAYING");
    assertThat(b.status()).isEqualTo("PAYING");
    String payload = jdbc.queryForObject("SELECT payload_json FROM approval WHERE type='WITHDRAW' AND ref_id=? ORDER BY id DESC LIMIT 1",
        String.class, String.valueOf(b.id()));
    assertThat(payload).contains("LARGE");
  }

  @Test
  @DisplayName("AC-31-03 没有出金审批权限的员工直接调通过：拒绝，出金单仍待审批")
  void noPermissionCannotApprove() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = ops.submit(c, "TRC20", TRON_ADDRESS, new BigDecimal("100.00"), rid());
    long aid = ops.approvalId(v.id());
    Reviewer ok = reviewer();
    tx(() -> center.claim(ok, aid));
    Reviewer noPerm = new Reviewer(ok.staffId() + 1000, "无权限", "noperm" + System.nanoTime() + "@example.test", false,
        java.util.Set.of(Reviewer.VIEW_PERM), null, "127.0.0.1");
    assertThatThrownBy(() -> tx(() -> { center.approve(noPerm, aid); return null; })).isInstanceOf(BizException.class);
    assertThat(ops.get(v.id()).status()).isEqualTo("PENDING");
  }

  @Test
  @DisplayName("AC-05-64 审批人是出金客户本人：拒绝自审")
  void selfCustomerCannotApprove() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = ops.submit(c, "TRC20", TRON_ADDRESS, new BigDecimal("100.00"), rid());
    long aid = ops.approvalId(v.id());
    Reviewer ok = reviewer();
    tx(() -> center.claim(ok, aid));
    Reviewer self = new Reviewer(ok.staffId() + 2000, "客户本人", "self" + System.nanoTime() + "@example.test", false,
        java.util.Set.of(Reviewer.VIEW_PERM, "SP-05"), c, "127.0.0.1");
    assertThatThrownBy(() -> tx(() -> { center.approve(self, aid); return null; })).isInstanceOf(BizException.class)
        .hasMessageContaining("自己");
    assertThat(ops.get(v.id()).status()).isEqualTo("PENDING");
  }

  @Test
  @DisplayName("AC-05-07 / AC-05-09 待审批可撤回、审批驳回解冻：已拒绝 / 已撤回，钱包回到 1000.00、冻结 0")
  void rejectAndWithdraw() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View a = ops.submit(c, "TRC20", TRON_ADDRESS, new BigDecimal("100.00"), rid());
    long aid = ops.approvalId(a.id());
    Reviewer r1 = reviewer();
    tx(() -> center.claim(r1, aid));
    tx(() -> { center.reject(r1, aid, "资料需要补充"); return null; });
    assertThat(ops.get(a.id()).status()).isEqualTo("REJECTED");
    assertWallet(c, "1000.00", "0.00");
    // #265 审查 🟡5：驳回站内信统一说"已驳回"，不写"未通过"
    assertThat(jdbc.queryForObject("SELECT CONCAT(title_zh, '|', body_zh) FROM customer_notice WHERE customer_id=? AND event='E-14' ORDER BY id DESC LIMIT 1",
        String.class, c)).isEqualTo("出金已驳回|你的出金申请已驳回：资料需要补充。冻结金额已退回钱包。");

    WithdrawalPayoutOps.View b = ops.submit(c, "TRC20", TRON_ADDRESS, new BigDecimal("100.00"), rid());
    tx(() -> { center.withdrawByCustomer(WithdrawalApprovalHandler.TYPE, String.valueOf(b.id()), c,
        new app.crm.common.audit.Audit.Actor(app.crm.common.audit.Audit.ActorType.CUSTOMER, c, "出金契约"), "127.0.0.1"); return null; });
    assertThat(ops.get(b.id()).status()).isEqualTo("WITHDRAWN");
    assertWallet(c, "1000.00", "0.00");
  }

  @Test
  @DisplayName("AC-16-02 出金审批单关联客户：ref_id = 出金单 id、发起人是客户、风险标记五项在 payload 里")
  void approvalLinksCustomer() {
    long c = customer("10000.00");
    WithdrawalPayoutOps.View v = ops.submit(c, "TRC20", TRON_ADDRESS, new BigDecimal("6000.00"), rid());
    long aid = ops.approvalId(v.id());
    Map<String, Object> row = jdbc.queryForMap("SELECT type, ref_id, initiator_type, initiator_id, payload_json FROM approval WHERE id=?", aid);
    assertThat(row.get("type")).isEqualTo("WITHDRAW");
    assertThat(row.get("ref_id")).isEqualTo(String.valueOf(v.id()));
    assertThat(row.get("initiator_type")).isEqualTo("CUSTOMER");
    assertThat(((Number) row.get("initiator_id")).longValue()).isEqualTo(c);
    assertThat((String) row.get("payload_json")).contains("FIRST_WITHDRAWAL", "LARGE", "NEW_ADDRESS");
  }

  @Test
  @DisplayName("AC-05-01 门户提交 → 审批 → 假 TopUP → 回调：余额 900.00、冻结 0、已完成、哈希、站内信 + 邮件；AC-36-06 通知地址打码")
  void portalToApprovalToCallback() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = ops.submit(c, "TRC20", TRON_ADDRESS, new BigDecimal("100.00"), rid());
    assertThat(v.status()).isEqualTo("PENDING");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM approval WHERE type='WITHDRAW' AND ref_id=?", Integer.class,
        String.valueOf(v.id()))).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM wallet_ledger WHERE wallet_id=? AND kind='FREEZE'", Integer.class,
        walletId(c))).isEqualTo(1);

    long aid = ops.approvalId(v.id());
    Reviewer r = reviewer();
    tx(() -> center.claim(r, aid));
    tx(() -> { center.approve(r, aid); return null; });
    v = ops.get(v.id());
    assertThat(v.status()).isEqualTo(WithdrawalPayoutOps.PAYING);
    assertThat(v.payoutNo()).isNotBlank();

    FakeTopUp.Callback cb = TOPUP.moveWithdrawal(v.payoutNo(), "completed", "0xabc123", null);
    deliver(cb);
    v = ops.get(v.id());
    assertThat(v.status()).isEqualTo(WithdrawalPayoutOps.DONE);
    assertThat(v.txHash()).isEqualTo("0xabc123");
    assertWallet(c, "900.00", "0.00");
    String body = jdbc.queryForObject("SELECT body_zh FROM customer_notice WHERE customer_id=? ORDER BY id DESC LIMIT 1", String.class, c);
    assertThat(body).contains("付款完成").contains("Tvd9ER…eSZv").doesNotContain(TRON_ADDRESS);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM wallet_ledger WHERE wallet_id=? AND kind='SETTLE'", Integer.class, walletId(c))).isEqualTo(1);
    String email = jdbc.queryForObject("SELECT email FROM customer WHERE id=?", String.class, c);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE to_addr=? AND kind='CUST_WITHDRAW_SUBMITTED'", Integer.class, email))
        .isEqualTo(1);
    Map<String, Object> mail = jdbc.queryForMap("SELECT subject, body FROM mail_outbox WHERE to_addr=? AND kind='CUST_WITHDRAW_COMPLETED'"
        + " ORDER BY id DESC LIMIT 1", email);
    assertThat((String) mail.get("subject")).contains("出金完成");
    assertThat((String) mail.get("body")).contains("100.00", "TRC20", "Tvd9ER…eSZv").doesNotContain(TRON_ADDRESS);
  }
}
