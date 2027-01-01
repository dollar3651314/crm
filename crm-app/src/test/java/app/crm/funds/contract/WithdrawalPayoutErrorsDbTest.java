package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.Reviewer;
import app.crm.funds.api.WithdrawalPayoutOps;
import app.crm.funds.withdraw.WithdrawalPayoutService;
import app.crm.home.api.TodoSource;
import app.crm.payment.fake.FakeTopUp;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** B4-5：出金付款异常的用户可见行为；默认 TG-1 未上线（人工核对路径）。 */
class WithdrawalPayoutErrorsDbTest extends WithdrawalPayoutContractSupport {
  @Autowired
  app.crm.funds.withdraw.WithdrawalRepo waitingRepo;
  @Autowired
  WithdrawalPayoutService svc;

  @Autowired
  List<TodoSource> todos;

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

  private AdminContext admin() {
    return new AdminContext(1, "财务", "finance@example.test", "sa", Set.of("KH-17", "ZJ-05"), "127.0.0.1", null, false, "ALL");
  }

  private void setUnknownAt(long id, LocalDateTime at) {
    jdbc.update("UPDATE fund_tx SET unknown_at_utc=? WHERE id=?", at, id);
  }

  @Test
  @DisplayName("AC-05-03 TopUP 拒绝：再查一次确认后自动退回钱包，客户收到邮件和站内信，没有结算")
  void rejectedRefundsAndNotifies() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = paying(c, "100.00");
    FakeTopUp.Callback rejected = TOPUP.moveWithdrawal(v.payoutNo(), "rejected", null, "risk");
    deliver(rejected);

    WithdrawalPayoutOps.View after = ops.get(v.id());
    assertThat(after.status()).isEqualTo("REFUNDED");
    assertWallet(c, "1000.00", "0.00");
    assertThat(ledgerKinds(c)).containsExactly("CREDIT", "FREEZE", "UNFREEZE");
    assertThat(counting.unfreezesOf(c)).isEqualTo(1);
    assertThat(counting.settlesOf(c)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id=? AND title_zh='出金已退回钱包'", Long.class, c))
        .isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind='CUST_WITHDRAW_REJECTED'", Long.class))
        .isGreaterThanOrEqualTo(1);
  }

  @Test
  @DisplayName("AC-05-04 超时进入状态不明 → 财务待办 +1；财务核对后可手动退回，客户收到站内信 + 邮件（crm-a-batch#1#12 补邮件，资金记录不另加行）")
  void timeoutManualRefund() {
    long c = customer("1000.00");
    TOPUP.loseWithdrawReply = true;
    WithdrawalPayoutOps.View v = approve(c, "100.00");
    assertThat(v.status()).isEqualTo("PAYOUT_UNKNOWN");
    assertThat(v.payoutNo()).isNull();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE id=? AND unknown_at_utc IS NOT NULL", Long.class, v.id()))
        .isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE type='WITHDRAW' AND customer_id=? AND status='PAYOUT_UNKNOWN'", Long.class, c))
        .isEqualTo(1);
    TodoSource todo = todos.stream().filter(t -> t.source().equals("WITHDRAW_FINANCE")).findFirst().orElseThrow();
    assertThat(todo.items(admin())).hasSize(1);
    // B6-7：状态不明的出金算"还冻着钱"（钱包核对对得上），也算进出金付款异常积压（运行监控）
    assertThat(health.checkCustomer(c).mismatches()).isEmpty();
    assertThat(health.payoutBacklog().count()).isGreaterThanOrEqualTo(1);

    // 1 小时：未满 24 小时，按钮不可用
    setUnknownAt(v.id(), LocalDateTime.now(ZoneOffset.UTC).minusHours(1));
    @SuppressWarnings("unchecked")
    Map<String, Object> blocked = svc.adminDetail(v.id(), admin());
    assertThat(blocked.get("refundable")).isEqualTo(false);
    // crm-regression-fix-a#1：不再回写死的 riskHints（五个固定词）；风险标记只看按这笔单算的 riskFlags（第一次出金到新地址、不到 5000）
    assertThat(blocked).doesNotContainKey("riskHints");
    assertThat(String.valueOf(blocked.get("riskFlags"))).contains("FIRST_WITHDRAWAL", "NEW_ADDRESS").doesNotContain("LARGE");

    setUnknownAt(v.id(), LocalDateTime.now(ZoneOffset.UTC).minusHours(25));
    @SuppressWarnings("unchecked")
    Map<String, Object> ready = svc.adminDetail(v.id(), admin());
    assertThat(ready.get("refundable")).isEqualTo(true);
    assertThat(ready.get("needManualCheck")).isEqualTo(true);

    String sqlMails = "SELECT COUNT(*) FROM mail_outbox WHERE kind=? AND to_addr=(SELECT email FROM customer WHERE id=?)";
    long fundRows = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id=?", Long.class, c);
    assertThat(jdbc.queryForObject(sqlMails, Long.class, "CUST_WITHDRAW_REFUNDED", c)).as("退回前没有").isZero();
    Map<String, Object> refunded = svc.refund(v.id(), "TopUP 后台确认失败", "截图 #1", admin());
    assertThat(refunded.get("status")).isEqualTo("REFUNDED");
    assertWallet(c, "1000.00", "0.00");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id=? AND title_zh='出金已退回钱包'", Long.class, c))
        .isEqualTo(1);
    // crm-a-batch#1#12：财务手工退回给客户发一封邮件（标题"未通过"口径、金额 USDT、写财务填的原因）；不用旧的 CUST_WITHDRAW_REJECTED（种子还是 USD）
    assertThat(jdbc.queryForObject(sqlMails, Long.class, "CUST_WITHDRAW_REFUNDED", c)).isEqualTo(1);
    assertThat(jdbc.queryForObject(sqlMails, Long.class, "CUST_WITHDRAW_REJECTED", c)).isZero();
    Map<String, Object> mail = jdbc.queryForMap("SELECT subject, body FROM mail_outbox WHERE kind='CUST_WITHDRAW_REFUNDED' AND to_addr=(SELECT email FROM customer WHERE id=?)", c);
    assertThat((String) mail.get("subject")).contains("100.00 USDT");
    assertThat(((String) mail.get("subject")).contains("【crm】出金未通过：100.00 USDT 已退回钱包")
        || ((String) mail.get("subject")).contains("Withdrawal rejected — 100.00 USDT refunded to wallet")).as("标题：" + mail.get("subject")).isTrue();
    assertThat((String) mail.get("body")).contains("TopUP 后台确认失败").contains("100.00 USDT").doesNotContain("USD ").doesNotContain("USD）")
        .doesNotContain("截图 #1");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id=?", Long.class, c)).as("资金记录不另加一行（Amos 定）").isEqualTo(fundRows);
    assertThat(health.checkCustomer(c).mismatches()).as("B6-7：退回后不再冻结，钱包核对对得上").isEmpty();
  }

  @org.springframework.beans.factory.annotation.Autowired
  app.crm.funds.api.FundsHealth health;

  @Test
  @DisplayName("AC-05-10 余额不足：先待付款不建单，恢复后同一单号自动重发，最终只完成一笔")
  void waitPaymentRetrySameRef() {
    long c = customer("1000.00");
    TOPUP.available = new BigDecimal("50.00");
    WithdrawalPayoutOps.View v = approve(c, "100.00");
    assertThat(v.status()).isEqualTo("WAIT_PAYMENT");
    assertThat(v.payoutNo()).isNull();
    assertThat(TOPUP.created.get()).isZero();
    assertWallet(c, "1000.00", "100.00");
    assertThat(health.checkCustomer(c).mismatches()).as("B6-7：待付款的出金算还冻着钱").isEmpty();

    TOPUP.available = new BigDecimal("100000.00");
    // #145 审查：全库口径也要对上——重发一轮建的付款笔数 = 调用前库里能重发的待付款单数，不多发也不漏发；
    // 单数直接调重发用的同一个查询（WithdrawalRepo.waitPaymentIds，同样的一轮上限 200），不另抄一份 SQL（#145 复审 🟡3）
    long waitingBefore = waitingRepo.waitPaymentIds(200).size();
    int createdBefore = TOPUP.created.get();
    assertThat(svc.retryWaiting()).isGreaterThanOrEqualTo(1);
    assertThat((long) (TOPUP.created.get() - createdBefore)).as("重发一轮建的付款笔数 = 调用前库里待付款单数 %d", waitingBefore).isEqualTo(waitingBefore);
    WithdrawalPayoutOps.View sent = ops.get(v.id());
    assertThat(sent.status()).isEqualTo("PAYING");
    assertThat(sent.payoutNo()).isNotNull();
    assertThat(topupPayouts(v.txNo())).isEqualTo(1);

    FakeTopUp.Callback done = TOPUP.moveWithdrawal(sent.payoutNo(), "completed", "0xac0510", null);
    deliver(done);
    assertThat(ops.get(v.id()).status()).isEqualTo("DONE");
    // 只数本单的付款（crm-leftover-rows#2）：retryWaiting() 重发全库的待付款，测试类按字母序跑后排在前面的 WithdrawalN13DbTest
    // 留下的 4 张待付款（客户有只增的钱包流水，删不掉，进了存量名单）也会被一起发出去，全局的 TOPUP.created 1 → 5（CI d927d91）
    assertThat(topupPayouts(v.txNo())).as("本单从头到尾只建了一笔付款").isEqualTo(1);
    List<String> mine = jdbc.queryForList("SELECT tx_no FROM fund_tx WHERE customer_id = ? AND type = 'WITHDRAW'", String.class, c);
    assertThat(TOPUP.withdrawals.values().stream().filter(w -> mine.contains(w.merchantRef)).count()).as("这位客户从头到尾只建了一笔付款（按客户数）").isEqualTo(1);
    assertThat(counting.settlesOf(c)).isEqualTo(1);
    assertThat(health.checkCustomer(c).mismatches()).as("B6-7：付完结算后钱包核对对得上").isEmpty();
  }

  @Test
  @DisplayName("AC-05-11 TopUP 审核中：仍是付款中，不回退，查询完成后正常结算")
  void reviewingStaysPaying() {
    long c = customer("1000.00");
    TOPUP.reviewThreshold = new BigDecimal("100.00");
    WithdrawalPayoutOps.View v = paying(c, "100.00");
    assertThat(v.status()).isEqualTo("PAYING");
    assertThat(jdbc.queryForObject("SELECT payout_state FROM fund_tx WHERE id=?", String.class, v.id())).isEqualTo("REVIEWING");

    FakeTopUp.Callback done = TOPUP.moveWithdrawal(v.payoutNo(), "completed", "0xac0511", null);
    deliver(done);
    assertThat(ops.get(v.id()).status()).isEqualTo("DONE");
    assertWallet(c, "900.00", "0.00");
  }

  @Test
  @DisplayName("AC-05-12 付款中/状态不明：每轮都重新查询；查回 completed 后结算一次并记哈希，不重发")
  void queryUntilCompletedOnce() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = paying(c, "100.00");
    String txid = "0xac0512";
    TOPUP.moveWithdrawal(v.payoutNo(), "completed", txid, null);

    assertThat(ops.queryRound()).isGreaterThanOrEqualTo(1);
    ops.queryRound();
    ops.queryRound();
    WithdrawalPayoutOps.View after = ops.get(v.id());
    assertThat(after.status()).isEqualTo("DONE");
    assertThat(after.txHash()).isEqualTo(txid);
    assertThat(counting.settlesOf(c)).isEqualTo(1);
    assertThat(topupPayouts(v.txNo())).isEqualTo(1);
    assertWallet(c, "900.00", "0.00");
  }

  @Test
  @DisplayName("AC-05-13 c / AC-05-65 超时/5xx/4xx：状态不明，24 小时内不能退；满 24 小时且人工核对后可退")
  void unknownRefundGate() {
    long c = customer("1000.00");
    TOPUP.loseWithdrawReply = true;
    WithdrawalPayoutOps.View v = approve(c, "100.00");
    assertThat(v.status()).isEqualTo("PAYOUT_UNKNOWN");

    setUnknownAt(v.id(), LocalDateTime.now(ZoneOffset.UTC).minusHours(2));
    assertThat(svc.adminDetail(v.id(), admin()).get("refundable")).isEqualTo(false);
    blockedEach(c, v.id());

    setUnknownAt(v.id(), LocalDateTime.now(ZoneOffset.UTC).minusHours(25));
    assertThat(svc.adminDetail(v.id(), admin()).get("refundable")).isEqualTo(true);
    assertThat(svc.adminDetail(v.id(), admin()).get("needManualCheck")).isEqualTo(true);

    // 没附核对结果不能退
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> svc.refund(v.id(), "核实失败", null, admin()))
        .hasMessageContaining("核对结果");
    svc.refund(v.id(), "核实失败", "TopUP 后台截图", admin());
    assertThat(ops.get(v.id()).status()).isEqualTo("REFUNDED");
    assertWallet(c, "1000.00", "0.00");
    assertThat(jdbc.queryForObject("SELECT after_json FROM audit_log WHERE object_type='fund_tx' AND action='出金退回钱包' AND object_id=?", String.class, String.valueOf(v.id())))
        .contains("TopUP 后台截图");
  }

  @Test
  @DisplayName("AC-05-66 回调拒绝但查询仍在处理：不退回、不改状态，进财务待办")
  void rejectedButQueryProcessing() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = paying(c, "100.00");
    FakeTopUp.Callback rejected = TOPUP.moveWithdrawal(v.payoutNo(), "rejected", null, "risk");
    TOPUP.withdrawals.get(v.payoutNo()).status = "approved";
    deliver(rejected);

    WithdrawalPayoutOps.View after = ops.get(v.id());
    assertThat(after.status()).isIn("PAYING", "PAYOUT_UNKNOWN");
    assertThat(counting.unfreezesOf(c)).isZero();
    assertWallet(c, "1000.00", "100.00");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE id=? AND payout_state='REJECTED_UNCONFIRMED'", Long.class, v.id()))
        .isEqualTo(1);
  }

  /**
   * #327 审查 crm-review#57 🟡3：出金"不能退回"的每个原因码（PAID_DIFF 在 TopUpPayoutReconTest）都断言——详情回的码、退回 409 的 extra.reason，
   * 且被拒时不改单、钱包不动、不记审计。同一张状态不明的单（进来时未满 24 小时）改字段逐个造，最后改回原样
   */
  private void blockedEach(long c, long id) {
    Map<String, Object> orig = jdbc.queryForMap("SELECT status, payout_state, unknown_at_utc, payout_mismatch FROM fund_tx WHERE id=?", id);
    String[][] cases = {
        {"UNDER_24H", null},
        {"UNKNOWN_AT_MISSING", "UPDATE fund_tx SET unknown_at_utc=NULL WHERE id=?"},
        {"BAD_STATUS", "UPDATE fund_tx SET status='PAYING', payout_state=NULL WHERE id=?"},
        {"WAIT_PAYMENT", "UPDATE fund_tx SET status='WAIT_PAYMENT' WHERE id=?"},
        {"REJECTED_UNCONFIRMED", "UPDATE fund_tx SET payout_state='REJECTED_UNCONFIRMED' WHERE id=?"},
        {"DONE", "UPDATE fund_tx SET status='DONE' WHERE id=?"},
        {"REFUNDED", "UPDATE fund_tx SET status='REFUNDED' WHERE id=?"},
        {"MISMATCH", "UPDATE fund_tx SET payout_mismatch=1 WHERE id=?"},
    };
    long audits = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type='fund_tx' AND object_id=?", Long.class, String.valueOf(id));
    try {
      for (String[] k : cases) {
        jdbc.update("UPDATE fund_tx SET status=?, payout_state=?, unknown_at_utc=?, payout_mismatch=? WHERE id=?",
            orig.get("status"), orig.get("payout_state"), orig.get("unknown_at_utc"), orig.get("payout_mismatch"), id);
        if (k[1] != null) jdbc.update(k[1], id);
        String st = jdbc.queryForObject("SELECT status FROM fund_tx WHERE id=?", String.class, id);
        Map<String, Object> det = svc.adminDetail(id, admin());
        assertThat(det.get("refundable")).as(k[0]).isEqualTo(false);
        assertThat(det.get("refundBlockedCode")).as(k[0]).isEqualTo(k[0]);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> svc.refund(id, "核实失败", "TopUP 后台截图", admin()))
            .as(k[0]).isInstanceOfSatisfying(app.crm.common.error.BizException.class, e -> {
              assertThat(e.status()).isEqualTo(409);
              assertThat(e.code()).isEqualTo("WITHDRAW_REFUND_BLOCKED");
              assertThat(e.extra().get("reason")).isEqualTo(k[0]);
              assertThat(e.extra()).doesNotContainKey("diff");
            });
        assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id=?", String.class, id)).as(k[0] + " 不改单").isEqualTo(st);
        assertWallet(c, "1000.00", "100.00");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type='fund_tx' AND object_id=?", Long.class, String.valueOf(id)))
            .as(k[0] + " 不记审计").isEqualTo(audits);
      }
    } finally {
      jdbc.update("UPDATE fund_tx SET status=?, payout_state=?, unknown_at_utc=?, payout_mismatch=? WHERE id=?",
          orig.get("status"), orig.get("payout_state"), orig.get("unknown_at_utc"), orig.get("payout_mismatch"), id);
    }
  }
}
