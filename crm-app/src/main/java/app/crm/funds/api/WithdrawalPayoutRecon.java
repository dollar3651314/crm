package app.crm.funds.api;

import java.time.LocalDate;
import java.util.List;

/**
 * 第 6 批 B6-5 出金付款状态对账（R-13-03 付款状态、R-13-07；技术方案 7.6）：夜间链第 ③ 步经 {@code ReconOps.runTopUpPayouts(D)} 调。
 * 实现 {@code app.crm.funds.withdraw.WithdrawalPayoutReconService}：D 日有动静（D 日内更新过）的出金单和所有付款状态不明的单，逐笔用出金查询同一个
 * TopUP 接口查；有付款编号按编号查，没有的 TG-1 上线后按单号查，TG-1 没上线就不判、算"没覆盖"（任务书 -6 Q6 默认 A）。
 * TopUP 已付款时锁住出金单再判、记差异（和退回钱包同一把锁串行）；差异由这里记，调用方只汇总。
 */
public interface WithdrawalPayoutRecon {
  /** 记下（或只更新）的一条差异 */
  record Found(String type, String txNo, long customerId, boolean fresh) {}

  /**
   * @param checked 查成功、判过的单数
   * @param candidates 应判的单数（checked + 没覆盖的）
   * @param matched 一致（或还在处理中不判）的单数
   * @param found 记下的差异
   */
  record Day(int checked, int candidates, int matched, List<Found> found) {}

  Day reconcile(LocalDate serverDay);
}
