package app.crm.approval.api;

/**
 * 审批单结束的事件（通过、驳回、撤回）：在业务事务里同步发出（Spring ApplicationEvent），监听者也在这个事务里执行。
 * 第 1 批 D2 只发、没人听；D3a 通知中心接上：{@code notify} 模块的 {@code ApprovalNoticeListener} 用普通 {@code @EventListener}
 * （同步、同一个事务），给员工发起人写一条站内信（E-39）。<b>不用</b> AFTER_COMMIT：提交后、写站内信前进程挂了，这条通知就永远丢了；
 * 技术方案 09 也要求发件箱和业务在同一个事务里写（D3 方案关键决定 1，Amos 12-10 定 Q2）。审批回滚，站内信跟着回滚。
 *
 * @param typeNameZh 类型的中文名（站内信文案用；approval_type.name_zh）
 * @param typeNameEn 类型的英文名
 * @param typeNotifies 这种类型通过 / 驳回时自己发通知（{@link ApprovalTypeHandler#notifiesOwnResult}，E-05、E-14……）；false = 由通知中心给员工发起人发站内信
 */
public record ApprovalFinished(long approvalId, String no, String type, String typeNameZh, String typeNameEn, boolean typeNotifies, String result,
    String initiatorType, Long initiatorId, Long reviewerId, String reason) {}
