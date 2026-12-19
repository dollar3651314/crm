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
}
