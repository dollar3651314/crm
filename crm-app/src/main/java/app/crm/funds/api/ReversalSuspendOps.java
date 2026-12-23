package app.crm.funds.api;

/** B4-6：入金冲正回调在同一事务里挂起客户待审批 / 待付款出金的端口（payment 只依赖 funds.api）。 */
public interface ReversalSuspendOps {
  /**
   * 必须在调用方事务里调，<b>调用方必须已先锁住这个客户行</b>（rule15-fix：调用方锁客户行后先锁入金单，这里再锁客户行会违反全局锁顺序；
   * arch 检查 CallerLocksCustomerTest 要求调用方在同一方法里先调 {@code Customers#lockForUpdate}）。钱包锁由本方法拿；返回这次新挂上的原因数。
   */
  int addReversalForCustomer(long customerId);
}
