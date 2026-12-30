package app.crm.approval.api;

import app.crm.mtsync.api.MtAlerts;
import java.util.Set;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 管理员单人完成审批的高级提醒（已定：Amos 12-23"管理员一个人就可以做所有事情"，主会话派工 crm-admin-alone#1）：管理员自己发起、自己通过的审批单，
 * 照常执行，另发一条<b>高级</b>提醒让事后可查——写 {@code mt_alert}（后台 MT5 › 提醒、首页待办，同一张单只一条）+ 模板 MONITOR_ALERT 邮件发
 * {@code SECURITY_ALERT_EMAILS}（Amos、安全类）。和审批同一个事务（普通 {@code @EventListener}，同 {@link LargeAmountAlerts} 的理由）：审批回滚，提醒跟着回滚。
 * <p>判断：通过的单发起人是员工、且就是审批人。审批中心只对管理员放行"审自己发起的单"（{@link ApprovalCenter#adminAlone}），所以这就是管理员单人完成。
 */
@Component
public class AdminAloneAlerts {
  /** 提醒种类（mt_alert.category，最多 16 个字符） */
  public static final String CATEGORY = "ADMIN_ALONE";

  private final MtAlerts alerts;

  public AdminAloneAlerts(MtAlerts alerts) {
    this.alerts = alerts;
  }

  static String openKey(String approvalNo) {
    return CATEGORY + ":" + approvalNo;
  }

  @EventListener
  void on(ApprovalFinished e) {
    if (!Approval.APPROVED.equals(e.result()) || !Approval.BY_STAFF.equals(e.initiatorType()) || e.initiatorId() == null
        || !e.initiatorId().equals(e.reviewerId())) {
      return;
    }
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("ApprovalFinished 要在审批的事务里发出（提醒和审批结果同一个事务）");
    }
    String amountZh = e.amount() == null ? "" : "，金额 " + e.amount().abs().toPlainString() + " USDT";
    String amountEn = e.amount() == null ? "" : ", amount " + e.amount().abs().toPlainString() + " USDT";
    alerts.raiseMonitor(new MtAlerts.Alert(MtAlerts.Level.HIGH, CATEGORY, openKey(e.no()),
        "管理员单人完成审批：" + e.typeNameZh() + " " + e.no(), "Approval completed by an admin alone: " + e.typeNameEn() + " " + e.no(),
        "审批单 " + e.no() + "（" + e.typeNameZh() + amountZh + "）由管理员（员工号 " + e.reviewerId() + "）自己发起、自己通过，已照常执行。"
            + "按 Amos 12-23 的决定管理员可以一人完成；这条提醒供事后核对，审计日志里这张单的\"通过\"标了\"管理员单人完成\"。",
        "Approval " + e.no() + " (" + e.typeNameEn() + amountEn + ") was submitted and approved by the same admin (staff ID " + e.reviewerId()
            + ") and has been executed. Admins may complete approvals alone; this alert is for later review. The audit log marks it \"done by an admin alone\"."),
        Set.of(), true, null);
  }
}
