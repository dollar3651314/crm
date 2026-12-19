package app.crm.funds.api;

/**
 * 资金单状态。存款只有"已到账"；划转、互转子单有"处理中 → 状态不明 → 待人工"三态；
 * 互转父单由两张子单决定（技术方案 5.1、说明书 04 的 4.3、06 的 6.3）。
 */
public enum FundTxStatus {
  /** 入金：已到账（唯一状态；冲正是加标记，不是改状态，说明书 04 的 4.3） */
  RECEIVED,
  /** 待发：钱包→MT5 / MT5→钱包建单后、发送前（B3-5） */
  PENDING,
  PROCESSING,
  DONE,
  FAILED,
  /** 失败·单号作废（钱包→MT5 专用；R-06-08 时还能改判完成） */
  FAILED_VOID,
  /** 出金：审批通过、已发 TopUP，等待付款结果（第 4 批 B4-1） */
  PAYING,
  /** 出金：发了 TopUP 但没拿到确定回应 / 回调与查询不一致（第 4 批 B4-1） */
  PAYOUT_UNKNOWN,
  /** 出金：审批驳回（钱已解冻） */
  REJECTED,
  /** 出金：客户在待审批 / 审核中撤回（钱已解冻） */
  WITHDRAWN,
  /** 状态不明（MT5 超时） */
  UNKNOWN,
  /** 待人工（状态不明查不清） */
  MANUAL,
  /** 互转父单：第一段完成、第二段失败，钱留在钱包 */
  PARTIAL,
  /** 互转父单：第一段完成时钱先还了欠款，第二段没发 */
  PARTIAL_DEBT_REPAID
}
