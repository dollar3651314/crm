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
 * <p>#346 复审 crm-review#83 🟡1（主会话 01-01 定）：只数<b>还没有人标"已核"</b>的（{@link AdjustmentExecFailedAck}，调账详情上点、说明必填、记审计）。
 * 不按金额等字段模糊匹配"已补发"——撤回的、无关的同金额调账都会把它误消，钱的提醒误消比误报危险。补发照旧另开调账，补完由人点已核。
 */
@Component
class AdjustmentExecFailedTodoSource implements TodoSource {
  static final String SOURCE = "ADJUSTMENT_EXEC_FAILED";
  /** 执行失败的调账（再由 {@link AdjustmentExecFailedAck#notAcked} 去掉已核的） */
  static final String FAILED_SQL = "SELECT id FROM fund_tx WHERE type = 'ADJUSTMENT' AND status = 'EXEC_FAILED'";
  private final JdbcTemplate jdbc;
  private final AdjustmentExecFailedAck acks;

  AdjustmentExecFailedTodoSource(JdbcTemplate jdbc, AdjustmentExecFailedAck acks) {
    this.jdbc = jdbc;
    this.acks = acks;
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
    long count = acks.notAcked(jdbc.queryForList(FAILED_SQL, Long.class));
    if (count == 0) return List.of();
    return List.of(new TodoItem(SOURCE, count + " 张调账执行失败·可用不足（核过后在调账详情点「已核」并写说明，待办才消失）",
        count + (count == 1 ? " adjustment" : " adjustments") + " failed: not enough available balance (after checking, mark it reviewed with a note on the adjustment)",
        null, "/funds?tab=adjust&status=EXEC_FAILED", "去处理调账", "Handle adjustments"));
  }
}
