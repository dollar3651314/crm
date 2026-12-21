package app.crm.recon.internal;

import app.crm.admin.api.AdminContext;
import app.crm.home.api.TodoItem;
import app.crm.home.api.TodoSource;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 首页待办：对账差异待处理（R-13-04"有差异 → 财务首页待办"；第 6 批 B6-2）。能处理差异（ZJ-06）才给；没有截止（需求没给时限）。
 * 数的是还没处理完、也没在等调账审批的（待处理 / 处理中）；链接到差异页（B6-3 做，推断路径 {@code /funds/recon}）。
 */
@Component
class ReconTodoSource implements TodoSource {
  static final String SOURCE = "RECON_DIFF";
  private final JdbcTemplate jdbc;

  ReconTodoSource(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public String source() {
    return SOURCE;
  }

  @Override
  public Set<String> perms() {
    return Set.of("ZJ-06");
  }

  @Override
  public List<TodoItem> items(AdminContext ctx) {
    if (!ctx.has("ZJ-06")) return List.of();
    Long n = jdbc.queryForObject("SELECT COUNT(*) FROM recon_diff WHERE status IN ('OPEN','PROCESSING')", Long.class);
    long count = n == null ? 0 : n;
    if (count == 0) return List.of();
    return List.of(new TodoItem(SOURCE, count + " 条对账差异待处理", count + (count == 1 ? " reconciliation difference needs" : " reconciliation differences need")
        + " handling", null, "/funds/recon", "去处理对账差异", "Handle differences"));
  }
}
