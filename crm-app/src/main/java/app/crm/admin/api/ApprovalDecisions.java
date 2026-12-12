package app.crm.admin.api;

import app.crm.approval.api.Approval;
import java.util.function.Consumer;

/**
 * 别的模块的后台接口要做审批决定时走这里（PR #24 联合审查 🟡3）：和通用审批接口同一条路径——先按全局锁顺序锁住操作人
 * （角色行 → 角色权限点 → 员工行，在锁内核对在职、角色、这一刻的权限点和关联客户号），原因按同一套规则查字符，再交审批中心锁业务单 → 审批单；
 * 领取已过期时放回待领取这一步要提交（noRollbackFor ClaimExpiredException）。调用方<b>不要</b>自己开事务、不要自己拼操作人。
 */
public interface ApprovalDecisions {
  /**
   * 驳回，带一步"锁好之后、交回原流程之前"的动作（KYC 驳回写逐项原因）：afterLocked 在审批中心锁好业务单、审批单并核对完状态之后、
   * 同一个事务里执行；调用方自己不要先锁业务单或审批单。
   */
  void reject(AdminContext ctx, long approvalId, String reason, Consumer<Approval> afterLocked);
}
