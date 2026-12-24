package app.crm.funds.contract;

import static app.crm.funds.api.WithdrawalSuspendOps.DEBT;
import static app.crm.funds.api.WithdrawalSuspendOps.RESTORE_DIFF;
import static app.crm.funds.api.WithdrawalSuspendOps.REVERSAL;
import static app.crm.funds.api.WithdrawalSuspendOps.RISK;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.funds.api.WithdrawalPayoutOps;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.IllegalTransactionStateException;

/**
 * 契约 D：待付款挂起、有欠款不放款、撤回和自动再发只成功一个（第 4 批 B4-6；说明书 05 的 R-05-10、R-05-20，04 的 R-04-13；
 * 技术方案 5.5 续第 18～36 行及第 45～50 行的测试；AC-05-61、71、77、78、79）。我方写，外包原样放进仓库、不许改。
 * 共同前置：主钱包 1,000.00，出金 100.00 TRC20；"待付款"是审批通过后 TopUP 回"商户余额不足"（白名单）造出来的，之后 TopUP 恢复正常。
 * 每个用例结束时单子都不停在"待付款"（撤回、付款中或终态），不给别的用例留下会被自动再发的单。
 */
class WithdrawalSuspendContractTest extends WithdrawalSuspendContractSupport {
  static final int ROUNDS = 5;
  /** 并发用例每轮 8 个线程：闸门用例 = 测试线程（先到的那一个）+ 7 个对手；随机用例 = 8 个对手 */
  static final int THREADS = 8;

  // ------------------------------------------------------------------ ① 撤回和自动再发只成功一个（AC-05-79）

  @Test
  @DisplayName("契约 D-1a AC-05-79 撤回先到：客户撤回拿着锁还没提交时，4 个「解除风控 + 自动再发」、3 个撤回排上队；5 轮——已撤回、解冻 100.00 一次，"
      + "后到的撤回都是「状态已变化」、解除都落空，TopUP 受理 0 笔，之后再跑自动再发也不发（单号作废，AC-05-61）")
  void d1aWithdrawFirst() throws Exception {
    for (int round = 1; round <= ROUNDS; round++) {
      String at = "第 " + round + " 轮";
      long c = customer("1000.00");
      WithdrawalPayoutOps.View v = suspendedWaiting(c, "100.00", RISK);
      ExecutorService pool = Executors.newFixedThreadPool(THREADS - 1);
      List<Future<String>> others = new ArrayList<>();
      String first;
      try {
        first = txc(() -> {
          String mine = tryWithdraw(c, v.id());
          List<Callable<String>> tasks = new ArrayList<>();
          for (int i = 0; i < 4; i++) tasks.add(() -> releaseThenResend(v.id(), RISK));
          for (int i = 0; i < 3; i++) tasks.add(() -> tryWithdraw(c, v.id()));
          others.addAll(start(pool, tasks));
          awaitQueued(THREADS - 1, others);
          return mine;
        });
      } finally {
        pool.shutdown();
      }
      List<String> out = collect(others);

      assertThat(first).as(at + "：先到的撤回成功").isEqualTo("WITHDRAWN");
      assertThat(out).as(at + "：后到的解除都落空、撤回都是状态已变化")
          .containsExactlyInAnyOrder("NOT_REMOVED", "NOT_REMOVED", "NOT_REMOVED", "NOT_REMOVED", "STATE_CHANGED", "STATE_CHANGED", "STATE_CHANGED");
      assertWithdrawnOnce(c, v, at);
    }
  }

  @Test
  @DisplayName("契约 D-1b AC-05-79 解除先到：解除风控拿着锁还没提交时，4 个撤回、3 个自动再发排上队；5 轮——付款中、TopUP 受理 1 笔（merchant_ref = 单号），"
      + "没有解冻，撤回全是「状态已变化」")
  void d1bReleaseFirst() throws Exception {
    for (int round = 1; round <= ROUNDS; round++) {
      String at = "第 " + round + " 轮";
      long c = customer("1000.00");
      WithdrawalPayoutOps.View v = suspendedWaiting(c, "100.00", RISK);
      ExecutorService pool = Executors.newFixedThreadPool(THREADS - 1);
      List<Future<String>> others = new ArrayList<>();
      boolean removed;
      try {
        removed = txc(() -> {
          boolean mine = suspend.remove(v.id(), RISK, SYSTEM);
          List<Callable<String>> tasks = new ArrayList<>();
          for (int i = 0; i < 4; i++) tasks.add(() -> tryWithdraw(c, v.id()));
          for (int i = 0; i < 3; i++) tasks.add(() -> {
            suspend.resendRound();
            return "RESEND";
          });
          others.addAll(start(pool, tasks));
          awaitQueued(THREADS - 1, others);
          return mine;
        });
      } finally {
        pool.shutdown();
      }
      List<String> out = collect(others);
      suspend.resendRound(); // 下一轮定时任务（对手那几轮可能在解除提交前就扫完了，这张单留给下一轮）

      assertThat(removed).as(at + "：先到的解除成功").isTrue();
      assertThat(out).as(at + "：撤回全是状态已变化")
          .containsExactlyInAnyOrder("STATE_CHANGED", "STATE_CHANGED", "STATE_CHANGED", "STATE_CHANGED", "RESEND", "RESEND", "RESEND");
      assertPaidOnce(c, v, at);
    }
  }

  @Test
  @DisplayName("契约 D-1c AC-05-79 同时到：4 个撤回 + 4 个「解除风控 + 自动再发」闸门后同时放开，5 轮——每轮恰好一边成功：要么已撤回、解冻一次、TopUP 0 笔，"
      + "要么付款中、TopUP 1 笔、没有解冻；不会既解冻又付款")
  void d1cRandomRace() throws Exception {
    for (int round = 1; round <= ROUNDS; round++) {
      String at = "第 " + round + " 轮";
      long c = customer("1000.00");
      WithdrawalPayoutOps.View v = suspendedWaiting(c, "100.00", RISK);
      List<Callable<String>> tasks = new ArrayList<>();
      for (int i = 0; i < THREADS / 2; i++) tasks.add(() -> tryWithdraw(c, v.id()));
      for (int i = 0; i < THREADS / 2; i++) tasks.add(() -> releaseThenResend(v.id(), RISK));
      Collections.shuffle(tasks);
      List<String> out = raceAll(tasks);
      suspend.resendRound();

      long withdrawn = out.stream().filter("WITHDRAWN"::equals).count();
      long removed = out.stream().filter("REMOVED"::equals).count();
      assertThat(withdrawn + removed).as(at + "：撤回成功和解除成功加起来恰好 1 个（" + out + "）").isEqualTo(1);
      if (withdrawn == 1) {
        assertThat(out).as(at).filteredOn("STATE_CHANGED"::equals).hasSize(THREADS / 2 - 1);
        assertWithdrawnOnce(c, v, at + "（撤回赢）");
      } else {
        assertThat(out).as(at).filteredOn("STATE_CHANGED"::equals).hasSize(THREADS / 2);
        assertPaidOnce(c, v, at + "（解除赢）");
      }
    }
  }

  private void assertWithdrawnOnce(long c, WithdrawalPayoutOps.View v, String at) {
    assertThat(ops.get(v.id()).status()).as(at + "：已撤回").isEqualTo(WITHDRAWN);
    assertThat(suspend.activeReasons(v.id())).as(at + "：挂起原因一起关掉").isEmpty();
    assertThat(activePayoutSuspendRows(v.id())).as(at + "：payout_suspend 没有没撤的行").isZero();
    assertThat(counting.unfreezesOf(c)).as(at + "：解冻只一次").isEqualTo(1);
    assertThat(counting.settlesOf(c)).as(at + "：没有结算").isZero();
    assertWallet(c, "1000.00", "0.00", "0.00");
    assertLedgerChain(c);
    assertThat(accepted(v)).as(at + "：TopUP 受理 0 笔").isZero();
    suspend.resendRound();
    assertThat(accepted(v)).as(at + "：单号作废，之后自动再发也不发").isZero();
    assertThat(ops.get(v.id()).status()).as(at + "：仍是已撤回").isEqualTo(WITHDRAWN);
  }

  private void assertPaidOnce(long c, WithdrawalPayoutOps.View v, String at) {
    WithdrawalPayoutOps.View after = ops.get(v.id());
    assertThat(after.status()).as(at + "：付款中").isEqualTo(WithdrawalPayoutOps.PAYING);
    assertThat(accepted(v)).as(at + "：TopUP 只受理 1 笔").isEqualTo(1);
    assertThat(after.payoutNo()).as(at + "：记了这一笔的付款编号").isNotNull();
    assertThat(TOPUP.withdrawals.get(after.payoutNo()).merchantRef).as(at + "：同一单号（Q5 A）").isEqualTo(v.txNo());
    assertThat(suspend.activeReasons(v.id())).as(at + "：没有原因").isEmpty();
    assertThat(counting.unfreezesOf(c)).as(at + "：没有解冻").isZero();
    assertWallet(c, "1000.00", "100.00", "0.00");
    assertLedgerChain(c);
    suspend.resendRound();
    assertThat(accepted(v)).as(at + "：再跑自动再发也不重发").isEqualTo(1);
  }

  // ------------------------------------------------------------------ ② 几个原因：撤一个不放行，全撤才回到待付款并自动再发

  @Test
  @DisplayName("契约 D-2 AC-05-71、77 待付款挂「风控」「冲正」两个原因：挂起期间自动再发 TopUP 0 笔；撤风控后仍挂着冲正、仍不发；"
      + "全撤 → 仍是待付款、不用再审批，自动再发用同一单号发出 1 笔；撤 = 写 removed_at_utc 不删行")
  void d2AllReasonsMustBeRemoved() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = suspendedWaiting(c, "100.00", RISK);
    long aid = ops.approvalId(v.id());
    assertThat(tx(() -> suspend.add(v.id(), REVERSAL, SYSTEM))).as("再加冲正").isTrue();
    assertSuspended(v.id(), RISK, REVERSAL);

    suspend.resendRound();
    assertThat(accepted(v)).as("挂起期间 TopUP 收到 0 次（AC-05-77）").isZero();

    assertThat(tx(() -> suspend.remove(v.id(), RISK, SYSTEM))).as("撤风控").isTrue();
    assertSuspended(v.id(), REVERSAL);
    assertThat(tx(() -> suspend.remove(v.id(), RISK, SYSTEM))).as("风控已经撤过：返回 false、不抛").isFalse();
    suspend.resendRound();
    assertThat(accepted(v)).as("还挂着冲正：仍不发（AC-05-71）").isZero();
    assertThat(ops.get(v.id()).status()).isEqualTo(WAIT_PAYMENT);

    assertThat(tx(() -> suspend.remove(v.id(), REVERSAL, SYSTEM))).as("撤冲正").isTrue();
    assertThat(suspend.activeReasons(v.id())).as("全撤完").isEmpty();
    assertThat(ops.get(v.id()).status()).as("回到挂起前那一步：待付款").isEqualTo(WAIT_PAYMENT);
    assertThat(approvalStatus(aid)).as("不用再审批：审批单仍是已通过").isEqualTo("APPROVED");
    assertThat(activePayoutSuspendRows(v.id())).isZero();
    assertThat(removedPayoutSuspendRows(v.id())).as("两行都留着、写了撤的时间").isEqualTo(2);

    suspend.resendRound();
    assertPaidOnce(c, v, "全撤以后");
    assertThat(counting.settlesOf(c)).isZero();
  }

  // ------------------------------------------------------------------ ③ 欠款：发前查、还到 0 的同一事务撤

  @Test
  @DisplayName("契约 D-3a AC-05-78 待付款重发前查到欠款 50.00 → 挂起「欠款」、TopUP 0 笔；入账 30.00（欠款 20.00）不撤；"
      + "入账 20.00 还到 0 的同一事务里原因已撤（事务回滚则原因还在）；之后自动再发同一单号发出 1 笔")
  void d3aDebtClearedInSameTransaction() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = waitPayment(c, "100.00");
    claw(c, "950.00"); // 可用 900.00 全扣，欠款 50.00；余额 100.00 = 冻结 100.00
    assertWallet(c, "100.00", "100.00", "50.00");

    suspend.resendRound();
    assertSuspended(v.id(), DEBT);
    assertThat(accepted(v)).as("有欠款不放款（R-05-20）：TopUP 0 笔").isZero();

    txLocked(c, () -> wallet.credit(c, MAIN, m("30.00"), null));
    assertWallet(c, "100.00", "100.00", "20.00");
    assertSuspended(v.id(), DEBT);

    assertThatThrownBy(() -> txLocked(c, () -> {
      wallet.credit(c, MAIN, m("20.00"), null);
      assertThat(suspend.activeReasons(v.id())).as("欠款还到 0 的同一事务里，欠款原因已撤").isEmpty();
      throw new IllegalStateException("回滚这个事务");
    })).hasMessage("回滚这个事务");
    assertWallet(c, "100.00", "100.00", "20.00");
    assertSuspended(v.id(), DEBT);

    txLocked(c, () -> wallet.credit(c, MAIN, m("20.00"), null));
    assertWallet(c, "100.00", "100.00", "0.00");
    assertThat(suspend.activeReasons(v.id())).as("欠款还清，原因由系统撤掉").isEmpty();
    assertThat(ops.get(v.id()).status()).isEqualTo(WAIT_PAYMENT);
    assertLedgerChain(c);

    suspend.resendRound();
    WithdrawalPayoutOps.View after = ops.get(v.id());
    assertThat(after.status()).isEqualTo(WithdrawalPayoutOps.PAYING);
    assertThat(accepted(v)).as("同一单号发出 1 笔").isEqualTo(1);
    assertThat(TOPUP.withdrawals.get(after.payoutNo()).merchantRef).isEqualTo(v.txNo());
    assertThat(counting.unfreezesOf(c)).isZero();
  }

  @Test
  @DisplayName("契约 D-3b 两张待付款都因欠款 50.00 挂起；客户撤回其中一张，解冻的 100.00 先还欠款到 0，同一事务撤掉另一张的「欠款」→ 自动再发只发另一张")
  void d3bDebtClearedByWithdrawUnfreeze() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View x = waitPayment(c, "100.00");
    WithdrawalPayoutOps.View y = waitPayment(c, "100.00");
    claw(c, "850.00"); // 可用 800.00 全扣，欠款 50.00；余额 200.00 = 冻结 200.00
    assertWallet(c, "200.00", "200.00", "50.00");

    suspend.resendRound();
    assertSuspended(x.id(), DEBT);
    assertSuspended(y.id(), DEBT);
    assertThat(accepted(x) + accepted(y)).isZero();

    assertThat(tryWithdraw(c, x.id())).isEqualTo("WITHDRAWN");
    assertWallet(c, "150.00", "100.00", "0.00");
    assertThat(suspend.activeReasons(x.id())).isEmpty();
    assertThat(suspend.activeReasons(y.id())).as("欠款还到 0（撤回解冻还的），另一张的欠款原因同一事务撤掉").isEmpty();
    assertLedgerChain(c);

    suspend.resendRound();
    assertThat(ops.get(x.id()).status()).isEqualTo(WITHDRAWN);
    assertThat(accepted(x)).as("撤回的不发").isZero();
    assertThat(ops.get(y.id()).status()).isEqualTo(WithdrawalPayoutOps.PAYING);
    assertThat(accepted(y)).as("另一张同一单号发出 1 笔").isEqualTo(1);
    assertThat(counting.unfreezesOf(c)).as("只有撤回那一次解冻").isEqualTo(1);
  }

  // ------------------------------------------------------------------ ④ 付款中、付款状态不明不挂起（R-05-10）

  @Test
  @DisplayName("契约 D-4 R-05-10 付款中、付款状态不明的单不挂起（add 返回 false、不写原因，客户也撤不了）；按客户加风控只挂待付款那一张；"
      + "付款中那张照常完成、只结算一次；解除后待付款那张自动再发")
  void d4PayingAndUnknownNotSuspended() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View p = paying(c, "100.00");
    TOPUP.loseWithdrawReply = true;
    WithdrawalPayoutOps.View u;
    try {
      u = ops.submit(c, "TRC20", TRON_ADDRESS, m("100.00"), rid());
      long aid = ops.approvalId(u.id());
      Reviewer r = reviewer();
      tx(() -> center.claim(r, aid));
      tx(() -> {
        center.approve(r, aid);
        return null;
      });
    } finally {
      TOPUP.loseWithdrawReply = false;
    }
    long uid = u.id();
    assertThat(ops.get(uid).status()).as("前置：TopUP 收下了、回应丢了 → 付款状态不明（B4-5）").isEqualTo(WithdrawalPayoutOps.PAYOUT_UNKNOWN);
    WithdrawalPayoutOps.View w = waitPayment(c, "100.00");
    assertWallet(c, "1000.00", "300.00", "0.00");

    assertThat(tx(() -> suspend.add(p.id(), RISK, SYSTEM))).as("付款中不挂起").isFalse();
    assertThat(tx(() -> suspend.add(uid, RISK, SYSTEM))).as("付款状态不明不挂起").isFalse();
    assertThat(suspend.activeReasons(p.id())).isEmpty();
    assertThat(suspend.activeReasons(uid)).isEmpty();
    assertThat(txLocked(c, () -> suspend.addForCustomer(c, RISK, SYSTEM))).as("按客户加：只有待付款那张").isEqualTo(1);
    assertSuspended(w.id(), RISK);
    assertThat(ops.get(p.id()).status()).isEqualTo(WithdrawalPayoutOps.PAYING);
    assertThat(ops.get(uid).status()).isEqualTo(WithdrawalPayoutOps.PAYOUT_UNKNOWN);

    assertThat(tryWithdraw(c, p.id())).as("付款中撤不了").isEqualTo("STATE_CHANGED");
    assertThat(tryWithdraw(c, uid)).as("付款状态不明撤不了").isEqualTo("STATE_CHANGED");
    assertThat(counting.unfreezesOf(c)).isZero();

    TOPUP.moveWithdrawal(p.payoutNo(), "completed", "0xd4" + Long.toHexString(System.nanoTime()), null);
    ops.queryRound();
    assertThat(ops.get(p.id()).status()).as("付款中那张照常走完").isEqualTo(WithdrawalPayoutOps.DONE);
    assertThat(counting.settlesOf(c)).isEqualTo(1);

    assertThat(txLocked(c, () -> suspend.removeForCustomer(c, RISK, SYSTEM))).as("解除：撤掉 1 张").isEqualTo(1);
    suspend.resendRound();
    assertThat(ops.get(w.id()).status()).isEqualTo(WithdrawalPayoutOps.PAYING);
    assertThat(accepted(w)).isEqualTo(1);
    assertThat(ops.get(uid).status()).as("付款状态不明那张不受影响").isEqualTo(WithdrawalPayoutOps.PAYOUT_UNKNOWN);
    assertWallet(c, "900.00", "200.00", "0.00");
    assertLedgerChain(c);
  }

  // ------------------------------------------------------------------ 审批阶段同一对函数（技术方案第 21～22、47 行）

  @Test
  @DisplayName("契约 D-5 AC-05-71 审核中被冲正：add 记进审批中心（审批单已挂起、领取被释放、通过不了）；再加风控是两个原因；撤一个仍挂起，"
      + "两个都撤（remove 两张表都撤）回到待领取、要重新领取，通过后付款中；审批阶段不写 payout_suspend")
  void d5ApprovalPhaseUsesApprovalSuspend() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = ops.submit(c, "TRC20", TRON_ADDRESS, m("100.00"), rid());
    long aid = ops.approvalId(v.id());
    Reviewer r = reviewer();
    tx(() -> center.claim(r, aid));

    assertThat(tx(() -> suspend.add(v.id(), REVERSAL, SYSTEM))).isTrue();
    assertThat(approvalStatus(aid)).as("审批单已挂起").isEqualTo("SUSPENDED");
    assertThat(jdbc.queryForObject("SELECT claimed_by FROM approval WHERE id = ?", Long.class, aid)).as("领取被释放").isNull();
    assertThat(suspend.activeReasons(v.id())).containsExactly(REVERSAL);
    assertThat(ops.get(v.id()).status()).as("出金单仍是待审批").isEqualTo("PENDING");
    assertThatThrownBy(() -> tx(() -> {
      center.approve(r, aid);
      return null;
    })).isInstanceOfSatisfying(BizException.class, e -> assertThat(e.status()).isEqualTo(409));

    assertThat(tx(() -> suspend.add(v.id(), RISK, SYSTEM))).isTrue();
    assertThat(suspend.activeReasons(v.id())).containsExactlyInAnyOrder(REVERSAL, RISK);
    assertThat(tx(() -> suspend.remove(v.id(), RISK, SYSTEM))).isTrue();
    assertThat(approvalStatus(aid)).as("还剩冲正：仍已挂起").isEqualTo("SUSPENDED");
    assertThat(tx(() -> suspend.remove(v.id(), REVERSAL, SYSTEM))).isTrue();
    assertThat(suspend.activeReasons(v.id())).isEmpty();
    assertThat(approvalStatus(aid)).as("全撤：回到待领取、要重新领取").isEqualTo("PENDING");
    assertThat(activePayoutSuspendRows(v.id()) + removedPayoutSuspendRows(v.id())).as("审批阶段的原因不写 payout_suspend").isZero();

    tx(() -> center.claim(r, aid));
    tx(() -> {
      center.approve(r, aid);
      return null;
    });
    assertThat(ops.get(v.id()).status()).isEqualTo(WithdrawalPayoutOps.PAYING);
    assertThat(accepted(v)).isEqualTo(1);
  }

  @Test
  @DisplayName("回归（#165 复审 🟡1）：客户撤回待审出金，调用方不包事务直接调 withdrawByCustomer → 撤回成功、审批单已撤回、冻结回 0（以前要求事务的方法在事务外被调，门户回 500）")
  void withdrawPendingWithoutCallerTx() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = ops.submit(c, "TRC20", TRON_ADDRESS, m("100.00"), rid());
    long aid = ops.approvalId(v.id());
    assertThat(ops.get(v.id()).status()).isEqualTo("PENDING");
    assertWallet(c, "1000.00", "100.00", "0.00");
    WithdrawalPayoutOps.View after = suspend.withdrawByCustomer(c, v.id(), IP);
    assertThat(after.status()).as("撤回成功").isEqualTo(WITHDRAWN);
    assertThat(approvalStatus(aid)).as("审批单已撤回").isEqualTo("WITHDRAWN");
    assertWallet(c, "1000.00", "0.00", "0.00");
    assertLedgerChain(c);
  }

  // ------------------------------------------------------------------ 规矩：事务、原因、谁能撤

  @Test
  @DisplayName("契约 D-6 加 / 撤原因不在事务里 → IllegalTransactionStateException、什么都不写；原因不认识 → 400、第 4 个原因「恢复后差异」能加能撤（B7-5）；没挂起的待付款撤不了（状态已变化）、"
      + "别人的单 404；之后照常自动再发")
  void d6Rules() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = waitPayment(c, "100.00");

    assertThatThrownBy(() -> suspend.add(v.id(), RISK, SYSTEM)).isInstanceOf(IllegalTransactionStateException.class);
    assertThatThrownBy(() -> suspend.addForCustomer(c, RISK, SYSTEM)).isInstanceOf(IllegalTransactionStateException.class);
    assertThat(suspend.activeReasons(v.id())).as("没写进去").isEmpty();
    assertThat(activePayoutSuspendRows(v.id())).isZero();
    assertThatThrownBy(() -> tx(() -> suspend.add(v.id(), "OTHER", SYSTEM)))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(400);
          assertThat(e.code()).isEqualTo("REASON_INVALID");
        });
    assertThat(suspend.activeReasons(v.id())).isEmpty();
    // 第 7 批 B7-5：第 4 个原因"恢复后差异"认得（风控那条在后面照旧）
    assertThat(tx(() -> suspend.add(v.id(), RESTORE_DIFF, SYSTEM))).as("恢复后差异").isTrue();
    assertSuspended(v.id(), RESTORE_DIFF);
    assertThat(tx(() -> suspend.remove(v.id(), RESTORE_DIFF, SYSTEM))).isTrue();
    assertThat(suspend.activeReasons(v.id())).isEmpty();

    assertThat(tryWithdraw(c, v.id())).as("待付款没挂起不能撤回（05 状态机「不允许」）").isEqualTo("STATE_CHANGED");
    long other = customer("0.00");
    assertThatThrownBy(() -> suspend.withdrawByCustomer(other, v.id(), IP))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(404);
          assertThat(e.code()).isEqualTo("WITHDRAWAL_NOT_FOUND");
        });
    assertThat(counting.unfreezesOf(c)).isZero();
    assertThat(ops.get(v.id()).status()).isEqualTo(WAIT_PAYMENT);

    assertThat(tx(() -> suspend.add(v.id(), RISK, SYSTEM))).isTrue();
    assertThatThrownBy(() -> suspend.remove(v.id(), RISK, SYSTEM)).isInstanceOf(IllegalTransactionStateException.class);
    assertThatThrownBy(() -> suspend.removeForCustomer(c, RISK, SYSTEM)).isInstanceOf(IllegalTransactionStateException.class);
    assertSuspended(v.id(), RISK);
    assertThat(tx(() -> suspend.remove(v.id(), RISK, SYSTEM))).isTrue();

    suspend.resendRound();
    assertThat(ops.get(v.id()).status()).isEqualTo(WithdrawalPayoutOps.PAYING);
    assertThat(accepted(v)).isEqualTo(1);
  }
}
