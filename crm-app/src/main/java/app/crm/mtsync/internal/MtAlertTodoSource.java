package app.crm.mtsync.internal;

import app.crm.admin.api.AdminContext;
import app.crm.home.api.TodoItem;
import app.crm.home.api.TodoSource;
import java.sql.Timestamp;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 首页待办：MT5 提醒 N 条待处理（说明书 08 的 8.6"高级 / 中级提醒 → 首页待办"，原型首页"MT5 / 系统提醒 N 条待处理"）。
 * 只给能处理提醒的人（MT-03）；截止 = 最早一条待处理提醒的发现时间 + 24 小时（R-08-10 超 24 小时没处理标红），去处理落到后台 MT5 › 提醒。
 * 后台 MT5 页面第 2 批加（之前后端有提醒、首页没有入口）。
 */
@Component
class MtAlertTodoSource implements TodoSource {
  static final String SOURCE = "MT_ALERT";

  private record Open(long n, long high, Timestamp first) {}
  private final JdbcTemplate jdbc;

  MtAlertTodoSource(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public String source() {
    return SOURCE;
  }

  @Override
  public Set<String> perms() {
    return Set.of("MT-03");
  }

  @Override
  public List<TodoItem> items(AdminContext ctx) {
    if (!ctx.has("MT-03")) return List.of();
    Open o = jdbc.queryForObject("SELECT COUNT(*), COALESCE(SUM(level = 'HIGH'), 0), MIN(created_at) FROM mt_alert WHERE status = 'OPEN'",
        (rs, i) -> new Open(rs.getLong(1), rs.getLong(2), rs.getTimestamp(3)));
    long n = o.n();
    if (n == 0) return List.of();
    long high = o.high();
    Timestamp first = o.first();
    String zh = "MT5 提醒 " + n + " 条待处理" + (high > 0 ? "（高级 " + high + " 条）" : "");
    String en = n + (n == 1 ? " MT5 alert" : " MT5 alerts") + " to handle" + (high > 0 ? " (" + high + " high)" : "");
    return List.of(new TodoItem(SOURCE, zh, en, first.toLocalDateTime().plusHours(MtSyncService.ALERT_OVERDUE_HOURS), "/mt5/alerts", "去看提醒", "View alerts"));
  }
}
