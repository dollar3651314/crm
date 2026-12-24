package app.crm.funds.contract;

import static app.crm.funds.api.Wallets.MAIN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.error.BizException;
import app.crm.funds.api.WalletOps;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

/** 契约 A：事务规矩（WalletOps 文档第 1～3 条）。我方写，外包原样放进仓库、不许改。 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-wallet-a-tx")
@ActiveProfiles("test")
class WalletOpsTxContractTest extends WalletContractSupport {

  @Test
  @DisplayName("不在事务里调用 → IllegalTransactionStateException，钱包和流水都不变（六个改钱的函数都一样）")
  void mustRunInCallerTransaction() {
    long c = newCustomer();
    tx(() -> ops.credit(c, MAIN, m("100.00"), null));
    assertThatThrownBy(() -> ops.credit(c, MAIN, m("1.00"), null)).isInstanceOf(IllegalTransactionStateException.class);
    assertThatThrownBy(() -> ops.freeze(c, MAIN, m("1.00"), null)).isInstanceOf(IllegalTransactionStateException.class);
    assertThatThrownBy(() -> ops.unfreeze(c, MAIN, m("1.00"), null)).isInstanceOf(IllegalTransactionStateException.class);
    assertThatThrownBy(() -> ops.settleFrozen(c, MAIN, m("1.00"), null)).isInstanceOf(IllegalTransactionStateException.class);
    assertThatThrownBy(() -> ops.claw(c, MAIN, m("1.00"), null)).isInstanceOf(IllegalTransactionStateException.class);
    assertThatThrownBy(() -> ops.debit(c, MAIN, m("1.00"), null)).isInstanceOf(IllegalTransactionStateException.class);
    assertWallet(c, MAIN, "100.00", "0.00", "0.00");
    assertThat(ledgerKinds(c, MAIN)).containsExactly("CREDIT");
  }

  @Test
  @DisplayName("调用方回滚：钱包和流水一起回滚")
  void callerRollbackUndoesEverything() {
    long c = newCustomer();
    tx(() -> ops.credit(c, MAIN, m("100.00"), null));
    assertThatThrownBy(() -> tx(() -> {
      ops.credit(c, MAIN, m("50.00"), null);
      ops.freeze(c, MAIN, m("20.00"), null);
      throw new IllegalStateException("调用方自己出错");
    })).isInstanceOf(IllegalStateException.class);
    assertWallet(c, MAIN, "100.00", "0.00", "0.00");
    assertThat(ledgerKinds(c, MAIN)).containsExactly("CREDIT");
  }

  @Test
  @DisplayName("业务拒绝不把调用方事务标成只能回滚：先 credit、再 freeze 被拒，接住后提交，credit 照样生效（测试 🔴4）")
  void bizRefusalDoesNotPoisonCallerTransaction() {
    long c = customerWithDebt(); // balance 30、frozen 30、debt 130：可用 0
    int before = ledger(c, MAIN).size();
    String refused = new TransactionTemplate(txm).execute(s -> {
      customers.lockForUpdate(c); // #177 方向 B：调用方事务先锁客户行（还欠款写站内信）
      ops.credit(c, MAIN, m("100.00"), null); // 全部还欠款：debt 30，可用仍是 0
      try {
        ops.freeze(c, MAIN, m("100.00"), null);
        return "没拒绝";
      } catch (BizException e) {
        assertThat(s.isRollbackOnly()).as("业务拒绝后调用方事务不应被标成只能回滚").isFalse();
        return e.code();
      }
    });
    assertThat(refused).isEqualTo(WalletOps.AVAILABLE_INSUFFICIENT);
    assertWallet(c, MAIN, "30.00", "30.00", "30.00");
    assertThat(ledgerKinds(c, MAIN).subList(before, ledger(c, MAIN).size())).as("被拒的 freeze 不写流水").containsExactly("REPAY");
    assertLedgerChain(c, MAIN);
  }

  @Test
  @DisplayName("同一事务里连续调用看得到自己前面的改动；read 读到本事务的最新值")
  void sameTransactionSeesOwnChanges() {
    long c = newCustomer();
    WalletOps.State s = tx(() -> {
      ops.credit(c, MAIN, m("10.00"), null);
      WalletOps.State mid = ops.read(c, MAIN);
      assertThat(mid.balance()).isEqualByComparingTo("10.00");
      ops.freeze(c, MAIN, m("10.00"), null);
      return ops.settleFrozen(c, MAIN, m("4.00"), null);
    });
    assertState(s, "6.00", "6.00", "0.00", "0.00", "0.00");
    assertLedgerChain(c, MAIN);
  }
}
