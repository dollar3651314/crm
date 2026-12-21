package app.crm.funds.internal;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.funds.api.FundTxStatus;
import app.crm.funds.api.FundTxType;
import app.crm.funds.api.FundsHealth;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * B6-7（技术方案 7.5"冻结状态清单代码里一处定义、测试覆盖；新增会冻钱的状态必须加进这张清单"）：
 * 正式代码里调 {@code .freeze(} 冻钱的地方只有下面这几处，每一处冻的单子类型都在 {@link FundsHealth#FROZEN} 里有规则。
 * 新加了冻钱的地方，这里会报出文件名：先在 FROZEN 里加规则（哪种单子、哪些状态还冻着），再把文件登记到 {@link #SITES}。
 * 各类单子在真实流程里冻着 / 放掉时核对得上，由各自的用例断言（CommissionFreezeDbTest AC-11-62、TransferDbTest 标失败、AccountTransferDbTest AC-06-54、
 * WithdrawalPayoutErrorsDbTest AC-05-04 / AC-05-10）。
 */
class FrozenRulesTest {
  /** 调 freeze 的文件（相对 src/main/java/app/crm）→ 它冻的单子类型 */
  static final Map<String, FundTxType> SITES = Map.of(
      "funds/withdraw/WithdrawalPayoutService.java", FundTxType.WITHDRAW,
      "funds/transfer/TransferService.java", FundTxType.WALLET_TO_MT5,
      "funds/transfer/AccountTransferService.java", FundTxType.TRANSFER_CHILD,
      "rebate/internal/CommissionWithdrawalService.java", FundTxType.COMMISSION_WITHDRAW);

  @Test
  @DisplayName("调 freeze 的地方都登记了、每一处的单子类型在 FundsHealth.FROZEN 里都有规则；规则里没有已经解冻的终态")
  void everyFreezeSiteHasARule() throws IOException {
    Path root = Path.of("src/main/java/app/crm");
    Set<String> found = new TreeSet<>();
    try (Stream<Path> files = Files.walk(root)) {
      for (Path p : files.filter(f -> f.toString().endsWith(".java")).toList()) {
        String rel = root.relativize(p).toString().replace('\\', '/');
        if (rel.equals("funds/api/WalletOps.java") || rel.equals("funds/internal/WalletOpsImpl.java")) continue;
        String code = Files.readString(p);
        if (code.contains(".freeze(")) found.add(rel);
      }
    }
    assertThat(found).as("调 .freeze( 的文件；多出来的先在 FundsHealth.FROZEN 加规则再登记进 SITES").isEqualTo(new TreeSet<>(SITES.keySet()));
    Set<FundTxType> ruled = FundsHealth.FROZEN.stream().map(FundsHealth.FrozenRule::type).collect(Collectors.toSet());
    assertThat(ruled).containsAll(SITES.values());
    for (FundsHealth.FrozenRule r : FundsHealth.FROZEN) {
      assertThat(r.statuses()).as(r.type() + " 的冻结状态里不能有终态（已解冻 / 已结算）")
          .doesNotContain(FundTxStatus.DONE, FundTxStatus.REJECTED, FundTxStatus.WITHDRAWN, FundTxStatus.REFUNDED, FundTxStatus.FAILED_VOID);
    }
  }
}
