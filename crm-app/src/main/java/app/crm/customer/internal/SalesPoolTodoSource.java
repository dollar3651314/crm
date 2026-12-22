package app.crm.customer.internal;

import app.crm.admin.api.AdminContext;
import app.crm.home.api.TodoItem;
import app.crm.home.api.TodoSource;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 首页待办：待分配池里有客户（第 6 批 B6-10；说明书 32 的 E-03"进待分配池 → 运营待办"、流程 ⑫-1 / ⑫-2）。
 * 只给能分配销售（XS-04）、又能看客户列表（KH-01，分配页的列表要它）的人；按客户行实时数（没有销售、没被禁用），分完了自动消失（TZ-9）。
 * 去处理落到 后台 › 分配销售（/assign，列的就是待分配池）。没有截止（需求没给时限）。
 */
@Component
class SalesPoolTodoSource implements TodoSource {
  static final String SOURCE = "SALES_POOL";
  private final JdbcTemplate jdbc;

  SalesPoolTodoSource(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public String source() {
    return SOURCE;
  }

  @Override
  public Set<String> perms() {
    return Set.of("XS-04");
  }

  @Override
  public List<TodoItem> items(AdminContext ctx) {
    if (!ctx.has("XS-04") || !ctx.has("KH-01")) return List.of();
    Long n = jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE sales_id IS NULL AND status <> 'DISABLED'", Long.class);
    if (n == null || n == 0) return List.of();
    return List.of(new TodoItem(SOURCE, "待分配池有 " + n + " 个客户还没分销售", n + (n == 1 ? " customer is" : " customers are") + " waiting for a sales rep",
        null, "/assign", "去分配销售", "Assign sales"));
  }
}
