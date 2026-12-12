package app.crm.home.internal;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.Perms;
import app.crm.home.api.TodoItem;
import app.crm.home.api.TodoSource;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 待办来源：有员工还没绑 2FA（D4-b 第二个来源："有 XT-01 的人看到'某某还没绑 2FA'"）。
 *
 * <p>只给有 {@link Perms#XT_01}（员工与角色）的人看，超管也算有；别人连条数都看不到。
 * 名单取第一个还没绑的（按 id 升序，稳定），链接到员工列表。
 */
@Component
class TwoFactorTodoSource implements TodoSource {
  private static final int NAME_MAX = 40;

  private final JdbcTemplate jdbc;

  TwoFactorTodoSource(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public String source() {
    return "STAFF_2FA";
  }

  @Override
  public List<TodoItem> items(AdminContext ctx) {
    if (!ctx.has(Perms.XT_01)) return List.of();
    Long n = jdbc.queryForObject("SELECT COUNT(*) FROM staff s WHERE s.status = 'ACTIVE' AND s.totp_secret_enc IS NULL", Long.class);
    if (n == null || n == 0) return List.of();
    List<String> names = jdbc.queryForList(
        "SELECT s.name FROM staff s WHERE s.status = 'ACTIVE' AND s.totp_secret_enc IS NULL ORDER BY s.id LIMIT 1", String.class);
    String who = names.isEmpty() ? "" : names.get(0);
    if (who.codePointCount(0, who.length()) > NAME_MAX) who = who.substring(0, who.offsetByCodePoints(0, NAME_MAX)) + "…";
    String zh = n == 1 ? who + " 还没绑 2FA" : "还有 " + n + " 人没绑 2FA（" + who + " 等）";
    String en = n == 1 ? who + " has not set up 2FA" : n + " staff have not set up 2FA (" + who + " and others)";
    return List.of(new TodoItem("STAFF_2FA", zh, en, null, "/admin/staff", TodoItem.WARN));
  }
}
