package app.crm.monitor.internal;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.Perms;
import app.crm.home.api.TodoItem;
import app.crm.home.api.TodoSource;
import java.util.List;
import java.util.Set;
import app.crm.mtsync.api.MtAlerts;
import org.springframework.stereotype.Component;

/**
 * 首页待办：邮件连续失败（技术方案 13.7"同时写后台待办给超管"、9.1）。只给超管看；"邮件连续 5 封发送失败"那条监控提醒还开着就显示一条，
 * 提醒自动关了（又有信发出去了）或被处理了就不显示。邮件全坏时提醒邮件本身也发不出去，所以要有这条。
 */
@Component
class MailFailTodoSource implements TodoSource {
  static final String SOURCE = "MAIL_FAILING";
  private final MtAlerts alerts;

  MailFailTodoSource(MtAlerts alerts) {
    this.alerts = alerts;
  }

  @Override
  public String source() {
    return SOURCE;
  }

  /** 超管全有权限点；这里取员工管理的 XT-01 只为满足"不能空"，{@link #items} 再只认超管 */
  @Override
  public Set<String> perms() {
    return Set.of(Perms.XT_01);
  }

  @Override
  public List<TodoItem> items(AdminContext ctx) {
    if (!ctx.superAdmin()) return List.of();
    java.util.Optional<java.time.LocalDateTime> open = alerts.openSince(MonitorRules.openKey(MonitorService.T_MAIL, "SEND"));
    if (open.isEmpty()) return List.of();
    return List.of(new TodoItem(SOURCE, "邮件连续发送失败：验证码、通知可能都发不出去，请检查发信服务", "Emails keep failing: codes and notices may not be going out; check the mail service",
        open.get(), "/mt5/alerts", "去看提醒", "View alerts"));
  }
}
