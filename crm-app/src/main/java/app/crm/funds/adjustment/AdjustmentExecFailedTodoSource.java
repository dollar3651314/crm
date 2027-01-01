package app.crm.funds.adjustment;

import app.crm.admin.api.AdminContext;
import app.crm.home.api.TodoItem;
import app.crm.home.api.TodoSource;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 首页待办（第 7 批 B7-4 ②，crm-batch-b#5；R-43-07"执行失败·可用不足，回财务"）：恢复确认后执行时可用不够、转成执行失败的调账，
 * 财务要处理（重新发起或放弃）。看得到调账（ZJ-07）才给；没有截止。点进去是资金管理 › 调账，按"执行失败·可用不足"筛好。
 */
@Component
class AdjustmentExecFailedTodoSource implements TodoSource {
  static final String SOURCE = "ADJUSTMENT_EXEC_FAILED";
  private final JdbcTemplate jdbc;

  AdjustmentExecFailedTodoSource(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public String source() {
    return SOURCE;
  }

  @Override
  public Set<String> perms() {
    return Set.of("ZJ-07");
  }

  @Override
  public List<TodoItem> items(AdminContext ctx) {
    if (!ctx.has("ZJ-07")) return List.of();
    Long n = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE type = 'ADJUSTMENT' AND status = 'EXEC_FAILED'", Long.class);
    long count = n == null ? 0 : n;
    if (count == 0) return List.of();
    return List.of(new TodoItem(SOURCE, count + " 张调账执行失败·可用不足", count + (count == 1 ? " adjustment" : " adjustments") + " failed: not enough available balance",
        null, "/funds?tab=adjust&status=EXEC_FAILED", "去处理调账", "Handle adjustments"));
  }
}
