package app.crm.alert.internal;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.Perms;
import app.crm.alert.api.AlertCategory;
import app.crm.home.api.TodoItem;
import app.crm.home.api.TodoSource;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 首页待办的第 3 个来源（第 1 批 D4-b、D4-c）："提醒邮箱有 N 类没填，这类提醒发不出去"。只给有 XT-04（★，只有超管能分配）的人；
 * 空着的类别和"设置 › 提醒邮箱"页面同一份数据（{@link AlertRecipientService#emptyCategories()}）。
 */
@Component
class AlertRecipientTodoSource implements TodoSource {
  static final String SOURCE = "ALERT_MAIL";

  private final AlertRecipientService recipients;

  AlertRecipientTodoSource(AlertRecipientService recipients) {
    this.recipients = recipients;
  }

  @Override
  public String source() {
    return SOURCE;
  }

  @Override
  public Set<String> perms() {
    return Set.of(Perms.XT_04);
  }

  @Override
  public List<TodoItem> items(AdminContext ctx) {
    if (!ctx.has(Perms.XT_04)) return List.of();
    List<AlertCategory> empty = recipients.emptyCategories();
    if (empty.isEmpty()) return List.of();
    int n = empty.size();
    return List.of(new TodoItem(SOURCE, "提醒邮箱有 " + n + " 类没填，这类提醒发不出去",
        n + (n == 1 ? " alert category has" : " alert categories have") + " no recipient; those alerts cannot be sent", null, "/settings/alert-recipients",
        "去填提醒邮箱", "Add alert recipients"));
  }
}
