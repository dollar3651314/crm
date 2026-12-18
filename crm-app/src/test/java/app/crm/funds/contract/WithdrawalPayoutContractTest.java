package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.funds.api.WithdrawalPayoutOps;
import app.crm.payment.fake.FakeTopUp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/**
 * 契约 C：出金付款（第 4 批 B4-1；说明书 05 的 R-05-05、R-05-12、R-05-13、R-05-14，AC-05-01、AC-16-01；技术方案 5.5"回调和查询走同一个函数"
 * 及第 36 行的测试"同一笔'已付'的回调和查询并发 10 次 → settleFrozen 只 1 次、流水 1 条；回调说拒绝但查询说处理中 → 不退回"）。
 * 我方写，外包原样放进仓库、不许改。共同前置：主钱包 1,000.00，出金 100.00 TRC20，审批通过后付款中。
 * 定时查询在这套上下文里调成 1 小时，用例自己调 {@link WithdrawalPayoutOps#queryRound}。
 */
@SpringBootTest(properties = {
    "crm.withdraw.payout-query-ms=3600000", "crm.withdraw.payout-query-initial-delay-ms=3600000",
    "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-withdrawal-payout-c"})
@ActiveProfiles("test")
@Import(WithdrawalPayoutContractSupport.Config.class)
class WithdrawalPayoutContractTest extends WithdrawalPayoutContractSupport {
  static final int ROUNDS = 5;
  static final int CALLBACKS = 5;
  static final int QUERIES = 5;

  @Test
  @DisplayName("契约 C-1 提交 → 通过 → 付款中：冻结 100.00（余额 1,000.00 不变），TopUP 那边只有一笔、merchant_ref = 单号，钱还没结算")
  void c1SubmitApprovePaying() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = paying(c, "100.00");

    assertThat(v.customerId()).isEqualTo(c);
    assertThat(v.amount()).isEqualByComparingTo("100.00");
    assertThat(v.chain()).isEqualTo("TRC20");
    assertThat(v.address()).isEqualTo(TRON_ADDRESS);
    assertThat(v.txHash()).as("没完成，没有交易哈希").isNull();
    assertWallet(c, "1000.00", "100.00");
    assertThat(ledgerKinds(c)).as("流水：入金、冻结").containsExactly("CREDIT", "FREEZE");
    assertThat(topupPayouts(v.txNo())).as("TopUP 只有一笔").isEqualTo(1);
    assertThat(counting.settlesOf(c)).isZero();
    assertLedgerChain(c);
  }

  @Test
  @DisplayName("契约 C-2 同一笔「已付」：回调 5 个 + 查询 5 个同时到，5 轮——每轮只结算一次（settleFrozen 1 次、SETTLE 流水 1 条），已完成、记交易哈希，余额 900.00、冻结 0")
  void c2PaidCallbackAndQueryRaceSettleOnce() throws Exception {
    for (int round = 0; round < ROUNDS; round++) {
      long c = customer("1000.00");
      WithdrawalPayoutOps.View v = paying(c, "100.00");
      String txid = "0xc2" + round + Long.toHexString(System.nanoTime());
      FakeTopUp.Callback paid = TOPUP.moveWithdrawal(v.payoutNo(), "completed", txid, null);

      List<Runnable> tasks = new ArrayList<>();
      for (int i = 0; i < CALLBACKS; i++) tasks.add(() -> deliver(paid));
      for (int i = 0; i < QUERIES; i++) tasks.add(ops::queryRound);
      Collections.shuffle(tasks);
      race(tasks);

      String at = "第 " + (round + 1) + " 轮";
      WithdrawalPayoutOps.View after = ops.get(v.id());
      assertThat(after.status()).as(at + "：已完成").isEqualTo(WithdrawalPayoutOps.DONE);
      assertThat(after.txHash()).as(at + "：记交易哈希").isEqualTo(txid);
      assertThat(counting.settlesOf(c)).as(at + "：settleFrozen 只调一次").isEqualTo(1);
      assertThat(counting.unfreezesOf(c)).as(at + "：没有解冻").isZero();
      assertThat(ledgerKinds(c)).as(at + "：流水 入金、冻结、结算各一条").containsExactly("CREDIT", "FREEZE", "SETTLE");
      assertWallet(c, "900.00", "0.00");
      assertLedgerChain(c);
      assertThat(topupPayouts(v.txNo())).as(at + "：不重发").isEqualTo(1);
    }
  }

  @Test
  @DisplayName("契约 C-3 回调丢了：只靠定时查询也能完成（W⑯-1、AC-16-01 的「回调或查询」）；再查几轮不重复结算")
  void c3QueryAloneCompletesOnce() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = paying(c, "100.00");
    String txid = "0xc3" + Long.toHexString(System.nanoTime());
    TOPUP.moveWithdrawal(v.payoutNo(), "completed", txid, null);

    assertThat(ops.queryRound()).as("第一轮把这张改成已完成").isGreaterThanOrEqualTo(1);
    for (int i = 0; i < 3; i++) ops.queryRound();

    WithdrawalPayoutOps.View after = ops.get(v.id());
    assertThat(after.status()).isEqualTo(WithdrawalPayoutOps.DONE);
    assertThat(after.txHash()).isEqualTo(txid);
    assertThat(counting.settlesOf(c)).isEqualTo(1);
    assertThat(ledgerKinds(c)).containsExactly("CREDIT", "FREEZE", "SETTLE");
    assertWallet(c, "900.00", "0.00");
    assertLedgerChain(c);
  }

  @Test
  @DisplayName("契约 C-4 回调说「审核拒绝」、TopUP 查回来还在处理：回调 5 个 + 查询 5 个同时到，5 轮——一分钱都不退（不 unfreeze、冻结仍 100.00），单子仍是付款中或付款状态不明")
  void c4RejectedCallbackButQueryProcessingNoRefund() throws Exception {
    for (int round = 0; round < ROUNDS; round++) {
      long c = customer("1000.00");
      WithdrawalPayoutOps.View v = paying(c, "100.00");
      FakeTopUp.Callback rejected = TOPUP.moveWithdrawal(v.payoutNo(), "rejected", null, "risk");
      // TopUP 那边其实还在处理（回调和查询不一致）：只改测试手柄上的状态，假 TopUP 的代码没动
      TOPUP.withdrawals.get(v.payoutNo()).status = "approved";

      List<Runnable> tasks = new ArrayList<>();
      for (int i = 0; i < CALLBACKS; i++) tasks.add(() -> deliver(rejected));
      for (int i = 0; i < QUERIES; i++) tasks.add(ops::queryRound);
      Collections.shuffle(tasks);
      race(tasks);

      String at = "第 " + (round + 1) + " 轮";
      WithdrawalPayoutOps.View after = ops.get(v.id());
      assertThat(after.status()).as(at + "：没退回、没完成").isIn(WithdrawalPayoutOps.PAYING, WithdrawalPayoutOps.PAYOUT_UNKNOWN);
      assertThat(counting.unfreezesOf(c)).as(at + "：不 unfreeze").isZero();
      assertThat(counting.settlesOf(c)).as(at + "：也不结算").isZero();
      assertThat(ledgerKinds(c)).as(at + "：流水只有入金、冻结").containsExactly("CREDIT", "FREEZE");
      assertWallet(c, "1000.00", "100.00");
      assertLedgerChain(c);
      assertThat(topupPayouts(v.txNo())).as(at + "：不重发").isEqualTo(1);
    }
  }
}
