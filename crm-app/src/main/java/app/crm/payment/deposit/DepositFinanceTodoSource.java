package app.crm.payment.deposit;

import app.crm.admin.api.AdminContext;
import app.crm.home.api.TodoItem;
import app.crm.home.api.TodoSource;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 首页待办：入金回调同号不同额，财务要领取并处理（AC-04-07，ZJ-03）。 */
@Component
class DepositFinanceTodoSource implements TodoSource {
  static final String SOURCE = "DEPOSIT_FINANCE";
  private final JdbcTemplate jdbc;

  DepositFinanceTodoSource(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public String source() {
    return SOURCE;
  }

  @Override
  public Set<String> perms() {
    return Set.of("ZJ-03");
  }

  @Override
  public List<TodoItem> items(AdminContext ctx) {
    if (!ctx.has("ZJ-03")) return List.of();
    Long n = jdbc.queryForObject("SELECT COUNT(*) FROM provider_callback WHERE handle_result='DIFFERENT_AMOUNT' AND finance_status='PENDING'",
        Long.class);
    long count = n == null ? 0 : n;
    if (count == 0) return List.of();
    return List.of(new TodoItem(SOURCE, count + " 条入金回调待财务处理", count + (count == 1 ? " deposit callback needs" : " deposit callbacks need") + " finance action",
        null, "/funds?depositPending=1", "去处理入金回调", "Check deposit callbacks"));
  }
}
