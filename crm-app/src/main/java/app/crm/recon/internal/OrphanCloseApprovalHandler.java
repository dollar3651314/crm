package app.crm.recon.internal;

import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalTypeHandler;
import app.crm.approval.api.Reviewer;
import java.util.List;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/**
 * 认不出客户的孤儿付款"核实后标已处理"的复核（第 7 批 B7-5 #161 复审；已定：Amos 12-23，管理员（超管）一人可完成）：一人提交（{@link ReconDiffService#close}），
 * 另一位有 ZJ-06 的同事在审批中心通过才算已处理；驳回 / 撤回退回待处理。审批中心自己拦"不能审自己发起的单"。
 * 不实现 lockSubject：差异的状态只靠条件更新把关（提交时"差异条件更新 → 建审批单"；通过 / 驳回时审批单锁住后条件更新差异，和调账通过改差异同一个写法）。没有客户（认不出才走这里）。
 */
@Component
class OrphanCloseApprovalHandler implements ApprovalTypeHandler {
  static final String TYPE = "ORPHAN_CLOSE";
  private final ReconDiffService diffs;

  OrphanCloseApprovalHandler(@Lazy ReconDiffService diffs) {
    this.diffs = diffs;
  }

  @Override
  public String type() {
    return TYPE;
  }

  /** 认不出客户才走这里：没有涉及的客户 */
  @Override
  public List<Long> involvedCustomers(Approval a) {
    return List.of();
  }

  @Override
  public void onApproved(Approval a, Reviewer by, Object subject) {
    // 不在这里锁差异行（recon_diff 不在全局锁顺序里）：finishCloseReview 是条件更新（只改还在等复核的），改不到抛 409、整个审批事务回滚
    diffs.finishCloseReview(Long.parseLong(a.refId()), by.staffId(), by.name());
  }

  @Override
  public void onRejected(Approval a, Reviewer by, String reason, Object subject) {
    diffs.reopenCloseReview(Long.parseLong(a.refId()));
  }

  @Override
  public void onWithdrawn(Approval a, Object subject) {
    diffs.reopenCloseReview(Long.parseLong(a.refId()));
  }

  @Override
  public boolean notifiesOwnResult() {
    return false; // 审批中心给提交人发 E-39 站内信
  }
}
