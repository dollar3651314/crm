package app.crm.notify.internal;

import app.crm.admin.api.StaffDirectory;
import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalFinished;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

/**
 * 审批结果 → 发起人的站内信（说明书 32 的 E-39；第 1 批 D3a）。和审批在同一个事务里同步执行（普通 {@code @EventListener}，不是 AFTER_COMMIT，
 * 理由见 {@link ApprovalFinished}）：审批回滚站内信跟着回滚，提交了站内信一定在。没有事务直接抛异常（防止哪天有人在事务外发这个事件）。
 * <ul>
 *   <li>只给员工发起的单发；客户发起的单通知客户（邮件、门户站内信）随门户批次做。</li>
 *   <li>撤回不发（发起人自己撤的）；类型自己发通知的（{@code typeNotifies}，E-05、E-14……）不发。</li>
 *   <li>发起人已禁用、不在职的不发（TZ-7）：普通读员工表，不锁员工行（锁顺序：员工行在审批单之前，这里已在审批单之后）。</li>
 *   <li>E-38（审批单生成）不发站内信，审批中心的角标就够（Amos 12-10 定 Q7）。</li>
 * </ul>
 * 文案不在这里拼：只存参数（单号、类型中英名、结果、驳回原因），前端按当前语言拼。
 */
@Component
class ApprovalNoticeListener {
  static final String EVENT = "E-39";
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final NoticeRepo repo;
  private final StaffDirectory staff;
  private final Clock clock;

  ApprovalNoticeListener(NoticeRepo repo, StaffDirectory staff, Clock clock) {
    this.repo = repo;
    this.staff = staff;
    this.clock = clock;
  }

  @EventListener
  void on(ApprovalFinished e) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("ApprovalFinished 要在审批的事务里发出（站内信和审批结果同一个事务）");
    }
    if (!Approval.APPROVED.equals(e.result()) && !Approval.REJECTED.equals(e.result())) return;
    if (e.typeNotifies()) return;
    if (!Approval.BY_STAFF.equals(e.initiatorType()) || e.initiatorId() == null) return;
    long to = e.initiatorId();
    if (!staff.active(to)) return;
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("no", e.no());
    p.put("type", e.type());
    p.put("typeZh", e.typeNameZh());
    p.put("typeEn", e.typeNameEn());
    p.put("result", e.result());
    if (e.reason() != null) p.put("reason", e.reason());
    repo.insert(to, "APPROVAL", EVENT, JSON.writeValueAsString(p), "approval", String.valueOf(e.approvalId()),
        EVENT + ":approval:" + e.approvalId() + ":to:" + to, LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
  }
}
