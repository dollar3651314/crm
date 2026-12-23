package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.funds.adjustment.AdjustmentCommitted;
import app.crm.funds.adjustment.AdjustmentReversalListener;
import app.crm.funds.api.WithdrawalPayoutOps;
import app.crm.funds.api.WithdrawalSuspendOps;
import app.crm.funds.withdraw.WithdrawalPayoutService;
import app.crm.funds.withdraw.WithdrawalRepo;
import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** B4-6 Q-D4 / Q-D5 的专项场景；Q-D6 的“撤原因失败”单测在同包 AdjustmentReversalFailureTest。 */
class WithdrawalSuspendQdDbTest extends WithdrawalSuspendContractSupport {
  @Autowired
  WithdrawalPayoutService svc;
  @Autowired
  AdjustmentReversalListener listener;
  @Autowired
  WithdrawalRepo wrepo;

  private long openReversal(long customerId, String ref) {
    jdbc.update("INSERT INTO recon_diff (server_day, party, diff_type, ref_no, customer_id, crm_amount, status,"
            + " found_at_utc, last_seen_at_utc, seen_count) VALUES (CURRENT_DATE,'TOPUP','TOPUP_REVERSED',?,?,?,'OPEN',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3),1)",
        ref, customerId, new BigDecimal("30.00"));
    return jdbc.queryForObject("SELECT id FROM recon_diff WHERE diff_type='TOPUP_REVERSED' AND ref_no=?", Long.class, ref);
  }

  private void done(long diffId) {
    jdbc.update("UPDATE recon_diff SET status='DONE' WHERE id=?", diffId);
  }

  @Test
  @DisplayName("Q-D4 付款中被冲正、白名单挡回待付款：重发前查到未扣回冲正，挂 REVERSAL 不发；扣回后同一单号再发")
  void qd4ReversalBlocksResendAfterWhitelist() {
    // 只让本用例的单进入本轮；其他用例遗留的待付款单先移出队列，避免 200 条上限把本单挤掉。
    jdbc.update("UPDATE fund_tx SET status='PAYOUT_UNKNOWN' WHERE type='WITHDRAW' AND status='WAIT_PAYMENT'");
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = waitPayment(c, "100.00");
    svc.resendRound();
    WithdrawalPayoutOps.View paying = ops.get(v.id());
    assertThat(paying.status()).isEqualTo(WithdrawalPayoutOps.PAYING);
    assertThat(accepted(v)).isEqualTo(1);

    long diff = openReversal(c, "QD4-" + v.txNo());
    assertThat(jdbc.queryForObject("SELECT customer_id FROM fund_tx WHERE id=?", Long.class, v.id())).isEqualTo(c);
    assertThat(jdbc.queryForObject("SELECT customer_id FROM recon_diff WHERE id=?", Long.class, diff)).isEqualTo(c);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM recon_diff WHERE customer_id=? AND diff_type='TOPUP_REVERSED' AND status<>'DONE'", Long.class, c)).isEqualTo(1);
    // 模拟 TopUP 白名单把正在付款的单挡回待付款（状态机和 B4-5 的挡回路径一致）。
    jdbc.update("UPDATE fund_tx SET status='WAIT_PAYMENT' WHERE id=?", v.id());
    assertThat(ops.get(v.id()).status()).isEqualTo(WAIT_PAYMENT);
    assertThat(wrepo.waitPaymentIds(200)).contains(v.id());
    long before = accepted(v);
    svc.resendRound();
    assertThat(suspend.activeReasons(v.id())).as("未扣回冲正，重发前挂 REVERSAL").contains(WithdrawalSuspendOps.REVERSAL);
    assertThat(accepted(v)).as("未扣回冲正，不能重发").isEqualTo(before);

    done(diff);
    listener.on(new AdjustmentCommitted(c));
    svc.resendRound();
    assertThat(ops.get(v.id()).status()).isEqualTo(WithdrawalPayoutOps.PAYING);
    assertThat(accepted(v)).as("同一单号总共只发 1 笔").isEqualTo(1);
    deliver(TOPUP.moveWithdrawal(ops.get(v.id()).payoutNo(), "completed", "0xqd4", null));
    assertThat(ops.get(v.id()).status()).isEqualTo("DONE");
  }

  @Test
  @DisplayName("Q-D5 两笔冲正两张扣回：第一张后仍挂、不发；第二张后才撤 REVERSAL，同一单号只发 1 笔")
  void qd5TwoReversalsOnlyClearAfterBothDone() {
    jdbc.update("UPDATE fund_tx SET status='PAYOUT_UNKNOWN' WHERE type='WITHDRAW' AND status='WAIT_PAYMENT'");
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = waitPayment(c, "100.00");
    tx(() -> suspend.add(v.id(), WithdrawalSuspendOps.REVERSAL, SYSTEM));
    long d1 = openReversal(c, "QD5-1-" + v.txNo());
    long d2 = openReversal(c, "QD5-2-" + v.txNo());

    done(d1);
    listener.on(new AdjustmentCommitted(c));
    assertThat(suspend.activeReasons(v.id())).as("还有一张冲正没扣回，保持挂起").contains(WithdrawalSuspendOps.REVERSAL);
    svc.resendRound();
    assertThat(accepted(v)).isZero();

    done(d2);
    listener.on(new AdjustmentCommitted(c));
    assertThat(suspend.activeReasons(v.id())).isEmpty();
    svc.resendRound();
    assertThat(ops.get(v.id()).status()).isEqualTo(WithdrawalPayoutOps.PAYING);
    assertThat(accepted(v)).isEqualTo(1);
    deliver(TOPUP.moveWithdrawal(ops.get(v.id()).payoutNo(), "completed", "0xqd5", null));
    assertThat(ops.get(v.id()).status()).isEqualTo("DONE");
  }

  @Test
  @DisplayName("rule15-fix #7 闸门：扣回监听器在排队时，另一个事务（模拟入金冲正）锁住客户行和钱包、插一条没扣回的冲正差异、给待审出金挂上\"冲正\"后提交；"
      + "监听器锁后读到这条新差异，不撤刚挂上的\"冲正\"（改前：锁前普通读数到 0，锁后把它撤了，钱还没扣回出金就能放行）")
  void rule15ListenerSeesReversalCommittedWhileQueued() throws Exception {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = ops.submit(c, "TRC20", TRON_ADDRESS, m("100.00"), rid());
    long aid = ops.approvalId(v.id());
    String ref = "R15-7-" + v.txNo();
    WalletGate gate = WalletGate.open(env, conn -> {
      try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM customer WHERE id=? FOR UPDATE")) {
        ps.setLong(1, c);
        ps.executeQuery().close();
      }
      try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM wallet WHERE customer_id=? AND kind='MAIN' FOR UPDATE")) {
        ps.setLong(1, c);
        ps.executeQuery().close();
      }
      try (PreparedStatement ps = conn.prepareStatement("INSERT INTO recon_diff (server_day, party, diff_type, ref_no, customer_id, crm_amount, status,"
          + " found_at_utc, last_seen_at_utc, seen_count) VALUES (CURRENT_DATE,'TOPUP','TOPUP_REVERSED',?,?,30.00,'OPEN',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3),1)")) {
        ps.setString(1, ref);
        ps.setLong(2, c);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement("INSERT INTO approval_suspend (approval_id, reason, code, added_at_utc, added_by)"
          + " VALUES (?, '入金冲正', 'REVERSAL', UTC_TIMESTAMP(3), '系统')")) {
        ps.setLong(1, aid);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement("UPDATE approval SET status='SUSPENDED' WHERE id=?")) {
        ps.setLong(1, aid);
        ps.executeUpdate();
      }
    });
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try (gate) {
      Future<?> f = pool.submit(() -> listener.on(new AdjustmentCommitted(c)));
      gate.await(1, List.of(f));
      gate.commit();
      f.get(30, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
    assertThat(center.activeCodesForWithdrawal(v.id())).as("冲正还没扣回，\"冲正\"挂起不能被撤").contains(WithdrawalSuspendOps.REVERSAL);

    // 对照：扣回之后（差异已处理）再来一次，才撤
    done(jdbc.queryForObject("SELECT id FROM recon_diff WHERE diff_type='TOPUP_REVERSED' AND ref_no=?", Long.class, ref));
    listener.on(new AdjustmentCommitted(c));
    assertThat(center.activeCodesForWithdrawal(v.id())).doesNotContain(WithdrawalSuspendOps.REVERSAL);
  }
}
