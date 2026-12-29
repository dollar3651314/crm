package app.crm.mtsync.internal;

import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalTypeHandler;
import app.crm.approval.api.Reviewer;
import app.crm.common.audit.Audit;
import java.util.List;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/**
 * 审批中心 {@code MT_BASELINE}：确认"以本轮为新基线"（crm-sync-baseline#1，{@link MtBaselineService}）。审核权限点 ZJ-08（V69）。
 * 发起人不能确认自己发起的由审批中心拦（SELF_INITIATED）；超管按项目地图第 92 条可以一人完成（审批中心放行、审计标"管理员单人完成"、AdminAloneAlerts 发高级提醒）。
 * 基线行只用条件更新改（不加锁读、没有 lockSubject）：改不到抛 409，整个审批事务回滚。
 */
@Component
class MtBaselineApprovalHandler implements ApprovalTypeHandler {
  private final MtBaselineService baselines;

  MtBaselineApprovalHandler(@Lazy MtBaselineService baselines) {
    this.baselines = baselines;
  }

  @Override
  public String type() {
    return MtBaselineService.TYPE;
  }

  /** 不涉及客户 */
  @Override
  public List<Long> involvedCustomers(Approval a) {
    return List.of();
  }

  @Override
  public void onApproved(Approval a, Reviewer by, Object subject) {
    baselines.confirmed(Long.parseLong(a.refId()), by, a.no(), by.superAdmin() && a.initiatedByStaff(by.staffId()));
  }

  @Override
  public void onRejected(Approval a, Reviewer by, String reason, Object subject) {
    baselines.closed(Long.parseLong(a.refId()), "REJECTED", Audit.Actor.staff(by.staffId(), by.name()), by.ip(), reason);
  }

  @Override
  public void onWithdrawn(Approval a, Object subject) {
    baselines.closed(Long.parseLong(a.refId()), "WITHDRAWN", Audit.Actor.staff(a.initiatorId(), a.initiatorName()), null, null);
  }

  /** 基线作废 / 取消由 {@link MtBaselineService} 自己写好，审批单再由系统撤回（#234 复审 🟡1）；基线没有加锁读，不需要 lockSubject */
  @Override
  public boolean systemWithdrawable() {
    return true;
  }

  @Override
  public boolean notifiesOwnResult() {
    return false; // 审批中心给发起人发 E-39 站内信
  }
}
