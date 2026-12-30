package app.crm.funds.transfer;

import app.crm.admin.api.AdminContext;
import app.crm.home.api.TodoItem;
import app.crm.home.api.TodoSource;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 首页待办：划转状态不明满 30 分钟转人工后，财务要核对（说明书 06 6.6：待人工 → 财务待办）。
 * 看得到划转列表（ZJ-01，B6-12 前是 KH-17）并且能人工处理（ZJ-04）才给；没有截止（需求没给时限）。
 * crm-transfer-child-manual#1：互转子单转待人工后也算进来（以前只数钱包 ↔ MT5，子单待人工时财务待办看不到）。
 */
@Component
class FundManualTodoSource implements TodoSource {
  static final String SOURCE = "FUND_MANUAL";
  private final JdbcTemplate jdbc;

  FundManualTodoSource(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public String source() {
    return SOURCE;
  }

  @Override
  public Set<String> perms() {
    return Set.of("ZJ-01", "ZJ-04");
  }

  @Override
  public List<TodoItem> items(AdminContext ctx) {
    if (!ctx.has("ZJ-01") || !ctx.has("ZJ-04")) return List.of();
    Long n = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE type IN ('WALLET_TO_MT5','MT5_TO_WALLET','TRANSFER_CHILD') AND status='MANUAL'", Long.class);
    long count = n == null ? 0 : n;
    if (count == 0) return List.of();
    return List.of(new TodoItem(SOURCE, count + " 张划转单待人工核对", count + (count == 1 ? " transfer needs" : " transfers need") + " a manual check",
        null, "/funds?status=MANUAL", "去核对划转单", "Check transfers"));
  }
}
