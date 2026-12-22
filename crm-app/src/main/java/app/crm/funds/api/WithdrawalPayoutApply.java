package app.crm.funds.api;

/**
 * 第 4 批 B4-1：出金回调和每 5 分钟查询共用的入口（payment 模块只依赖 funds 的 api 包）。
 * 实现是 {@code app.crm.funds.withdraw.WithdrawalPayoutService}；回调按 TopUP 的 withdrawal_no 找单，再交给同一个 apply。
 */
public interface WithdrawalPayoutApply {
  record Target(long id, long customerId, String chain, String address) {}

  /** 按 TopUP 付款编号找；没有返回 null */
  Target byPayoutNo(String payoutNo);

  /** 同一个函数处理回调和查询；返回 true = 这次推进了状态。找不到返回 false。 */
  boolean apply(String payoutNo, String topUpStatus, String txid, String reason);

  /**
   * 第 7 批 B7-2（R-43-02）：这张出金是不是恢复数据后的"待财务确认"，或恢复数据待确认期间还没到终态（#150 🟡②）——是的话 {@link #apply} 什么都不改，回调入口只记一行 {@code RESTORE_HELD}，
   * 留给核对页（B7-3）看 TopUP 说了什么。
   */
  boolean heldForRestore(String payoutNo);
}
