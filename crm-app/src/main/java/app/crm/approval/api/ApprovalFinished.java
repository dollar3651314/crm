package app.crm.approval.api;

/**
 * 审批单结束的事件（通过、驳回、撤回）：在业务事务里同步发出（Spring ApplicationEvent）。
 * 第 1 批 D2 只发、没人听（Amos 12-10 定方案 A）；D3 做通知中心时用 {@code @TransactionalEventListener(AFTER_COMMIT)} 接上，
 * 按各类型的规则给提交人发站内信、给客户发邮件（R-16-05；出金通过时不通知客户，E-14）。
 */
public record ApprovalFinished(long approvalId, String no, String type, String result, String initiatorType, Long initiatorId, Long reviewerId,
    String reason) {}
