package app.crm.home.internal;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.Perms;
import app.crm.alert.internal.AlertRecipientService;
import app.crm.home.api.TodoItem;
import app.crm.home.api.TodoSource;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * 待办来源：提醒邮箱还有几类没填（D4-b 第三个来源，"超管看到'提醒邮箱有 N 类没填'"）。
 *
 * <p>只给有 {@link Perms#XT_04}（提醒邮箱）的人看——这个权限点本身就是★高危，能看的人才能看这条。
 * 6 类里空着的类数从 {@link AlertRecipientService#emptyCategories()} 来，和"提醒邮箱"页面同一份判断，不另算一套。
 */
@Component
class AlertRecipientTodoSource implements TodoSource {
  private final AlertRecipientService recipients;

  AlertRecipientTodoSource(AlertRecipientService recipients) {
    this.recipients = recipients;
  }

  @Override
  public String source() {
    return "ALERT_MAIL";
  }

  @Override
  public List<TodoItem> items(AdminContext ctx) {
    if (!ctx.has(Perms.XT_04)) return List.of();
    var empty = recipients.emptyCategories();
    if (empty.isEmpty()) return List.of();
    String zh = "提醒邮箱还有 " + empty.size() + " 类没填，这类提醒发不出去";
    String en = empty.size() + " alert categories have no recipient yet; those alerts cannot be sent";
    return List.of(new TodoItem("ALERT_MAIL", zh, en, null, "/admin/settings/alert-recipients", TodoItem.WARN));
  }
}
