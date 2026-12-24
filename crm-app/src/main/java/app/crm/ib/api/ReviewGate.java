package app.crm.ib.api;

/**
 * 在审登记的闸门行 {@code review_scope_gate}（V62，id = 1 那一行）：碰 {@code review_scope}、{@code ib_plan_binding}、{@code chain_quota_version}、
 * {@code account_attr_log} 的间隙（会锁间隙的加锁读、改行）之前先按主键锁这一行，持到事务结束，这些事务排成一队
 * （crm-gap-insert-legacy#3，LockOrder 规则 19）。{@link ReviewScopeOps#register}、{@link ReviewScopeOps#probe}、{@link ReviewScopeOps#lock} 里面已经拿了；
 * 不走这三个的路径（IB 申请通过 / 驳回 / 撤回没选上级时、账号归属变更）调 {@link #enter}。
 * 契约 H 的 {@link ReviewScopeOps} 原样不改，所以单独一个接口（实现是同一个类）。
 */
public interface ReviewGate {
  /**
   * 在调用方事务里锁闸门行（没有事务抛 {@link org.springframework.transaction.IllegalTransactionStateException}）；同一事务里再调无副作用。
   * 层序和在审登记同层：在客户行、IB 节点之后，「版本」「账号」之前。等锁超时 / 死锁 → 409 {@link ReviewScopeOps#STRUCTURE_BUSY}
   */
  void enter();
}
