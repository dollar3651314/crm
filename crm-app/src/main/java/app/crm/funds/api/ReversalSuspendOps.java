package app.crm.funds.api;

/** B4-6：入金冲正回调在同一事务里挂起客户待审批 / 待付款出金的端口（payment 只依赖 funds.api）。 */
public interface ReversalSuspendOps {
  /** 钱包锁已由调用方或本方法拿；返回这次新挂上的原因数。 */
  int addReversalForCustomer(long customerId);
}
