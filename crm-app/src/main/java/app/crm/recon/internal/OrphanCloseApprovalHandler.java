package app.crm.recon.internal;

import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalTypeHandler;
import app.crm.approval.api.Reviewer;
import app.crm.recon.api.ReconDiffs;
import java.util.List;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/**
 * 认不出客户的孤儿付款"核实后标已处理"的复核（第 7 批 B7-5 #161 复审；已定：Amos 12-23，管理员（超管）一人可完成）：一人提交（{@link ReconDiffService#close}），
 * 另一位有 ZJ-06 的同事在审批中心通过才算已处理；驳回 / 撤回退回待处理。审批中心自己拦"不能审自己发起的单"。
 * 差异的状态靠条件更新把关（提交时"差异条件更新 → 建审批单"；通过 / 驳回 / 撤回时条件更新差异）。没有客户（认不出才走这里）。
 * {@link #lockSubject} 先锁差异这一行（「对账差异」层，在审批单之前；#177 审查 🔴1 后 recon_diff 的 UPDATE 也按层查，LockOrder 规则 16），之后改的是本事务已锁的同一行。
 */
@Component
class OrphanCloseApprovalHandler implements ApprovalTypeHandler {
  static final String TYPE = "ORPHAN_CLOSE";
  static final String IMPORTER_SELF = "IMPORTER_SELF";
  private final ReconDiffService diffs;
  private final ReconDiffs rows;

  OrphanCloseApprovalHandler(@Lazy ReconDiffService diffs, ReconDiffs rows) {
    this.diffs = diffs;
    this.rows = rows;
  }

  /**
   * #161 复审 🟡1：导入这条孤儿付款的人（首次导入人、最后改 TopUP 状态的导入人）不能复核它，和"导入人不能了结"一个口径；
   * 管理员（超管）除外（已定：Amos 12-23，管理员一个人就可以做所有事情）。普通读 recon_diff（这个事务没锁它）。
   */
  @Override
  public String reviewerBlocked(Reviewer r, Approval a) {
    if (r.superAdmin()) return null;
    return rows.importedBy(Long.parseLong(a.refId()), r.staffId()) ? IMPORTER_SELF : null;
  }

  @Override
  public String reviewerBlockedText(String code) {
    return IMPORTER_SELF.equals(code) ? "导入这条孤儿付款的人不能复核它（管理员除外），请换一位同事" : code;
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
  public Object lockSubject(Approval a) {
    return new Held(Long.parseLong(a.refId()), rows.lockImporters(Long.parseLong(a.refId())));
  }

  /** 审批事务里判"导入人不能复核"：用 lockSubject 锁差异时一起读的导入人，不再普通读（规则 15：crm-rule15-legacy#1 修 #29 后露出） */
  @Override
  public String reviewerBlockedLocked(Reviewer r, Approval a, Object subject) {
    if (r.superAdmin()) return null;
    if (!(subject instanceof Held h) || h.diffId() != Long.parseLong(a.refId())) throw new IllegalStateException("审批中心没有先调 lockSubject 锁住这条差异");
    return h.importers().contains(r.staffId()) ? IMPORTER_SELF : null;
  }

  /** lockSubject 锁住时读到的：差异 id、导入人 */
  record Held(long diffId, java.util.Set<Long> importers) {}

  @Override
  public void onApproved(Approval a, Reviewer by, Object subject) {
    // 差异行 lockSubject 已锁；finishCloseReview 是条件更新（只改还在等复核的），改不到抛 409、整个审批事务回滚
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
