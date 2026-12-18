package app.crm.approval.api;

import app.crm.common.error.BizException;

/**
 * 领取已过 30 分钟（AC-16-54、说明书 16.7"已被释放，请重新领取"）。抛出前审批中心已在同一个事务里把单子放回待领取、记了"释放"审计；
 * 调用方的事务要 {@code noRollbackFor = ClaimExpiredException.class}，这一步才留得下来（单子在待领取，不依赖定时任务有没有跑过）。
 * 没提交的意见（驳回原因）不保存（R-16-02）。
 */
public class ClaimExpiredException extends BizException {
  public ClaimExpiredException() {
    super(409, "CLAIM_EXPIRED", "已被释放，请重新领取");
  }
}
