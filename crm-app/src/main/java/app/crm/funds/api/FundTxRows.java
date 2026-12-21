package app.crm.funds.api;

import app.crm.funds.internal.FundTxServiceImpl;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * 别的模块自己加锁读 {@code fund_tx} 时用的列和映射（第 5 批 B5-4：提佣单的锁方法写死在 {@code rebate.internal.CommissionWithdrawalRepo#lockForUpdate}）。
 * 锁住的那一行原样映射成 {@link FundTx}，交给 {@link FundTxService#transitionLocked} 改状态，不用锁后再普通读（LockOrder 规则 8）。
 * 列名要带表别名 {@code f}（{@code FOR UPDATE OF f}）。
 */
public final class FundTxRows {
  /** 全部列（和 FundTxService 自己读的是同一份） */
  public static final String COLS = FundTxServiceImpl.COLS;

  private FundTxRows() {}

  public static FundTx map(ResultSet rs, int rowNum) throws SQLException {
    return FundTxServiceImpl.mapRow(rs, rowNum);
  }
}
