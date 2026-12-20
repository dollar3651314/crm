package app.crm.funds.withdraw;

import app.crm.admin.api.AdminContext;
import app.crm.home.api.TodoItem;
import app.crm.home.api.TodoSource;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 首页待办：出金付款状态不明 / 回调拒绝但查询仍在处理（R-05-14、AC-05-04、AC-05-66）。
 * 有处理付款异常权限 ZJ-05 的财务看得到；处理完（REFUNDED / DONE）自动消失。
 */
@Component
class WithdrawalFinanceTodoSource implements TodoSource {
  static final String SOURCE = "WITHDRAW_FINANCE";
  private final JdbcTemplate jdbc;

  WithdrawalFinanceTodoSource(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public String source() {
    return SOURCE;
  }

  @Override
  public Set<String> perms() {
    return Set.of("ZJ-05");
  }

  @Override
  public List<TodoItem> items(AdminContext ctx) {
    if (!ctx.has("ZJ-05")) return List.of();
    Long n = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE type='WITHDRAW'"
        + " AND (status='PAYOUT_UNKNOWN' OR (status='PAYING' AND payout_state='REJECTED_UNCONFIRMED'))", Long.class);
    long count = n == null ? 0 : n;
    if (count == 0) return List.of();
    return List.of(new TodoItem(SOURCE, count + " 笔出金付款待核对", count + (count == 1 ? " withdrawal needs" : " withdrawals need") + " a payment check",
        null, "/funds?withdrawPending=1", "去核对出金付款", "Check withdrawal payouts"));
  }
}
