package app.crm.funds.contract;

import static app.crm.funds.api.Wallets.COMMISSION;
import static app.crm.funds.api.Wallets.MAIN;
import static org.assertj.core.api.Assertions.assertThat;

import app.crm.funds.api.WalletOps;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/** 契约 A：六个函数的每个分支（技术方案 5.3）。我方写，外包原样放进仓库、不许改。 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-wallet-a")
@ActiveProfiles("test")
class WalletOpsContractTest extends WalletContractSupport {

  @Test
  @DisplayName("credit 没有欠款：全进余额，一条 CREDIT")
  void creditNoDebt() {
    long c = newCustomer();
    WalletOps.State s = tx(() -> ops.credit(c, MAIN, m("100.00"), null));
    assertState(s, "100.00", "0.00", "0.00", "0.00", "0.00");
    assertWallet(c, MAIN, "100.00", "0.00", "0.00");
    assertThat(ledgerKinds(c, MAIN)).containsExactly("CREDIT");
    assertLedgerChain(c, MAIN);
  }

  @Test
  @DisplayName("credit 有欠款且不够还：全部还欠款，一条 REPAY，不写 CREDIT")
  void creditRepaysPart() {
    long c = customerWithDebt();
    int before = ledger(c, MAIN).size();
    WalletOps.State s = txLocked(c, () -> ops.credit(c, MAIN, m("50.00"), null));
    assertState(s, "30.00", "30.00", "80.00", "50.00", "0.00");
    assertWallet(c, MAIN, "30.00", "30.00", "80.00");
    assertThat(ledgerKinds(c, MAIN).subList(before, ledger(c, MAIN).size())).containsExactly("REPAY");
    assertLedgerChain(c, MAIN);
  }

  @Test
  @DisplayName("credit 有欠款且够还：先还清（REPAY），余下进余额（CREDIT）")
  void creditRepaysAllThenCredits() {
    long c = customerWithDebt();
    int before = ledger(c, MAIN).size();
    WalletOps.State s = txLocked(c, () -> ops.credit(c, MAIN, m("200.00"), null));
    assertState(s, "100.00", "30.00", "0.00", "130.00", "0.00");
    assertWallet(c, MAIN, "100.00", "30.00", "0.00");
    assertThat(ledgerKinds(c, MAIN).subList(before, ledger(c, MAIN).size())).containsExactly("REPAY", "CREDIT");
    assertLedgerChain(c, MAIN);
  }

  @Test
  @DisplayName("credit 刚好还清欠款：只写 REPAY，余额不变")
  void creditExactlyRepays() {
    long c = customerWithDebt();
    WalletOps.State s = txLocked(c, () -> ops.credit(c, MAIN, m("130.00"), null));
    assertState(s, "30.00", "30.00", "0.00", "130.00", "0.00");
    assertThat(ledgerKinds(c, MAIN).getLast()).isEqualTo("REPAY");
    assertLedgerChain(c, MAIN);
  }

  @Test
  @DisplayName("freeze：可用够才冻；等于可用可以，多 0.01 拒绝且不写流水")
  void freezeBoundary() {
    long c = newCustomer();
    tx(() -> ops.credit(c, MAIN, m("100.00"), null));
    assertThat(call(() -> ops.freeze(c, MAIN, m("100.01"), null))).isEqualTo(WalletOps.AVAILABLE_INSUFFICIENT);
    assertWallet(c, MAIN, "100.00", "0.00", "0.00");
    assertThat(ledgerKinds(c, MAIN)).containsExactly("CREDIT");
    WalletOps.State s = tx(() -> ops.freeze(c, MAIN, m("100.00"), null));
    assertState(s, "100.00", "100.00", "0.00", "0.00", "0.00");
    assertThat(s.available()).isEqualByComparingTo("0.00");
    assertThat(ledgerKinds(c, MAIN)).containsExactly("CREDIT", "FREEZE");
    assertThat(call(() -> ops.freeze(c, MAIN, m("0.01"), null))).isEqualTo(WalletOps.AVAILABLE_INSUFFICIENT);
    assertLedgerChain(c, MAIN);
  }

  @Test
  @DisplayName("unfreeze 没有欠款：冻结减少，回到可用；超过冻结拒绝")
  void unfreezeNoDebt() {
    long c = newCustomer();
    tx(() -> {
      ops.credit(c, MAIN, m("100.00"), null);
      return ops.freeze(c, MAIN, m("60.00"), null);
    });
    assertThat(call(() -> ops.unfreeze(c, MAIN, m("60.01"), null))).isEqualTo(WalletOps.FROZEN_INSUFFICIENT);
    WalletOps.State s = tx(() -> ops.unfreeze(c, MAIN, m("60.00"), null));
    assertState(s, "100.00", "0.00", "0.00", "0.00", "0.00");
    assertThat(ledgerKinds(c, MAIN)).containsExactly("CREDIT", "FREEZE", "UNFREEZE");
    assertLedgerChain(c, MAIN);
  }

  @Test
  @DisplayName("unfreeze 有欠款：解冻的钱先还欠款（UNFREEZE + REPAY）")
  void unfreezeRepaysDebt() {
    long c = customerWithDebt();
    int before = ledger(c, MAIN).size();
    WalletOps.State s = txLocked(c, () -> ops.unfreeze(c, MAIN, m("30.00"), null));
    assertState(s, "0.00", "0.00", "100.00", "30.00", "0.00");
    assertWallet(c, MAIN, "0.00", "0.00", "100.00");
    assertThat(ledgerKinds(c, MAIN).subList(before, ledger(c, MAIN).size())).containsExactly("UNFREEZE", "REPAY");
    assertLedgerChain(c, MAIN);
  }

  @Test
  @DisplayName("settleFrozen：冻结和余额一起减；超过冻结拒绝")
  void settleFrozen() {
    long c = newCustomer();
    tx(() -> {
      ops.credit(c, MAIN, m("100.00"), null);
      return ops.freeze(c, MAIN, m("40.00"), null);
    });
    assertThat(call(() -> ops.settleFrozen(c, MAIN, m("40.01"), null))).isEqualTo(WalletOps.FROZEN_INSUFFICIENT);
    WalletOps.State s = tx(() -> ops.settleFrozen(c, MAIN, m("40.00"), null));
    assertState(s, "60.00", "0.00", "0.00", "0.00", "0.00");
    assertThat(ledgerKinds(c, MAIN)).containsExactly("CREDIT", "FREEZE", "SETTLE");
    assertLedgerChain(c, MAIN);
  }

  @Test
  @DisplayName("claw 可用够：只扣可用，不记欠款")
  void clawWithinAvailable() {
    long c = newCustomer();
    tx(() -> ops.credit(c, MAIN, m("100.00"), null));
    WalletOps.State s = tx(() -> ops.claw(c, MAIN, m("100.00"), null));
    assertState(s, "0.00", "0.00", "0.00", "0.00", "0.00");
    assertThat(ledgerKinds(c, MAIN)).containsExactly("CREDIT", "CLAWBACK");
    assertLedgerChain(c, MAIN);
  }

  @Test
  @DisplayName("claw 可用不够：扣到可用为 0，余下记欠款，冻结不动")
  void clawCreatesDebt() {
    long c = customerWithDebt(); // 这一步本身就是：入 100、冻 30、扣回 200
    WalletOps.State s = tx(() -> ops.claw(c, MAIN, m("5.00"), null));
    assertState(s, "30.00", "30.00", "135.00", "0.00", "5.00");
    assertThat(ledgerKinds(c, MAIN)).containsExactly("CREDIT", "FREEZE", "CLAWBACK", "CLAWBACK");
    assertLedgerChain(c, MAIN);
  }

  @Test
  @DisplayName("debit：可用够才扣，等于可用可以；冻结的钱不能扣")
  void debitBoundary() {
    long c = newCustomer();
    tx(() -> {
      ops.credit(c, MAIN, m("100.00"), null);
      return ops.freeze(c, MAIN, m("30.00"), null);
    });
    assertThat(call(() -> ops.debit(c, MAIN, m("70.01"), null))).isEqualTo(WalletOps.AVAILABLE_INSUFFICIENT);
    WalletOps.State s = tx(() -> ops.debit(c, MAIN, m("70.00"), null));
    assertState(s, "30.00", "30.00", "0.00", "0.00", "0.00");
    assertThat(ledgerKinds(c, MAIN)).containsExactly("CREDIT", "FREEZE", "DEBIT");
    assertLedgerChain(c, MAIN);
  }

  @Test
  @DisplayName("金额：空、0、负数、三位小数都拒绝（AMOUNT_INVALID），0.01 可以；六个函数一样")
  void amountValidation() {
    long c = newCustomer();
    tx(() -> ops.credit(c, MAIN, m("10.00"), null));
    for (String bad : new String[] {null, "0", "0.00", "-0.01", "0.001", "1.005"}) {
      java.math.BigDecimal a = bad == null ? null : m(bad);
      assertThat(call(() -> ops.credit(c, MAIN, a, null))).as("credit " + bad).isEqualTo(WalletOps.AMOUNT_INVALID);
      assertThat(call(() -> ops.freeze(c, MAIN, a, null))).as("freeze " + bad).isEqualTo(WalletOps.AMOUNT_INVALID);
      assertThat(call(() -> ops.unfreeze(c, MAIN, a, null))).as("unfreeze " + bad).isEqualTo(WalletOps.AMOUNT_INVALID);
      assertThat(call(() -> ops.settleFrozen(c, MAIN, a, null))).as("settleFrozen " + bad).isEqualTo(WalletOps.AMOUNT_INVALID);
      assertThat(call(() -> ops.claw(c, MAIN, a, null))).as("claw " + bad).isEqualTo(WalletOps.AMOUNT_INVALID);
      assertThat(call(() -> ops.debit(c, MAIN, a, null))).as("debit " + bad).isEqualTo(WalletOps.AMOUNT_INVALID);
    }
    assertWallet(c, MAIN, "10.00", "0.00", "0.00");
    assertThat(ledgerKinds(c, MAIN)).containsExactly("CREDIT");
    tx(() -> ops.credit(c, MAIN, m("0.01"), null));
    assertWallet(c, MAIN, "10.01", "0.00", "0.00");
  }

  @Test
  @DisplayName("钱包不存在：客户没建钱包、kind 不对 → WALLET_NOT_FOUND")
  void walletNotFound() {
    long c = newCustomer();
    assertThat(call(() -> ops.credit(c, "OTHER", m("1.00"), null))).isEqualTo(WalletOps.WALLET_NOT_FOUND);
    assertThat(call(() -> ops.credit(Long.MAX_VALUE, MAIN, m("1.00"), null))).isEqualTo(WalletOps.WALLET_NOT_FOUND);
  }

  @Test
  @DisplayName("佣金钱包和主钱包互不影响；read 读当前值")
  void commissionWalletSeparate() {
    long c = newCustomer();
    tx(() -> {
      ops.credit(c, COMMISSION, m("12.34"), null);
      return ops.credit(c, MAIN, m("1.00"), null);
    });
    assertWallet(c, COMMISSION, "12.34", "0.00", "0.00");
    assertWallet(c, MAIN, "1.00", "0.00", "0.00");
    assertState(ops.read(c, COMMISSION), "12.34", "0.00", "0.00", "0.00", "0.00");
    assertThat(ledgerKinds(c, COMMISSION)).containsExactly("CREDIT");
    assertLedgerChain(c, COMMISSION);
  }

  @Test
  @DisplayName("流水的 fund_tx_id 可空（不传时为空）")
  void ledgerKeepsFundTxId() {
    long c = newCustomer();
    tx(() -> ops.credit(c, MAIN, m("1.00"), null));
    assertThat(ledger(c, MAIN).getLast().get("fund_tx_id")).isNull();
  }
}
