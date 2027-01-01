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
 * <p>#346 审查 crm-review#76 🟡1：执行失败是终态，也没有"放弃"的操作，全数的话待办永远消不掉。只数<b>还没补发</b>的：之后（id 更大）
 * 同一客户、同一钱包、同一方向、同一金额另有一张没被驳回、没执行失败的调账，就算已补发、不再数。放弃（不补发）没有按钮，留在待办里，
 * 文案写明要人工核（待统一修复清单另记"加放弃操作"）。
 */
@Component
class AdjustmentExecFailedTodoSource implements TodoSource {
  static final String SOURCE = "ADJUSTMENT_EXEC_FAILED";
  /** 执行失败、还没补发的调账张数（补发 = 之后同客户、同钱包、同方向、同金额、没被驳回 / 没执行失败的调账） */
  static final String OPEN_SQL = "SELECT COUNT(*) FROM fund_tx f WHERE f.type = 'ADJUSTMENT' AND f.status = 'EXEC_FAILED' AND NOT EXISTS ("
      + "SELECT 1 FROM fund_tx g WHERE g.type = 'ADJUSTMENT' AND g.id > f.id AND g.customer_id = f.customer_id AND g.wallet_kind = f.wallet_kind"
      + " AND g.adj_direction = f.adj_direction AND g.amount = f.amount AND g.status NOT IN ('REJECTED', 'EXEC_FAILED'))";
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
    Long n = jdbc.queryForObject(OPEN_SQL, Long.class);
    long count = n == null ? 0 : n;
    if (count == 0) return List.of();
    return List.of(new TodoItem(SOURCE, count + " 张调账执行失败·可用不足（补发同金额调账后自动消失；不补发的要人工核）",
        count + (count == 1 ? " adjustment" : " adjustments") + " failed: not enough available balance (cleared once re-issued; otherwise review manually)",
        null, "/funds?tab=adjust&status=EXEC_FAILED", "去处理调账", "Handle adjustments"));
  }
}
