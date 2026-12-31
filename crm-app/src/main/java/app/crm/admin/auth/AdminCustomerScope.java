package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.CustomerScope;
import app.crm.common.web.DataScope;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 后台员工的客户数据范围（crm-scope-fix#1）：和客户档案、KYC 同一口径（{@code customer.sales_id}，全部 / 本团队 / 名下，认不出的按名下）。
 * 全部范围不查库；别的范围一条查询查出给定客户里在范围内的（不存在的客户不算）。
 */
final class AdminCustomerScope implements CustomerScope {
  private final JdbcTemplate jdbc;
  private final AdminContext ctx;

  private AdminCustomerScope(JdbcTemplate jdbc, AdminContext ctx) {
    this.jdbc = jdbc;
    this.ctx = ctx;
  }

  static CustomerScope of(JdbcTemplate jdbc, AdminContext ctx) {
    return ctx.dataScope().seesAll() ? CustomerScope.ALL : new AdminCustomerScope(jdbc, ctx);
  }

  @Override
  public boolean seesAll() {
    return false;
  }

  @Override
  public Set<Long> visible(Collection<Long> customerIds) {
    Set<Long> ids = new TreeSet<>();
    for (Long id : customerIds) if (id != null) ids.add(id);
    if (ids.isEmpty()) return Set.of();
    DataScope.Clause scope = ctx.scope("c.sales_id");
    List<Object> args = new ArrayList<>(scope.args());
    args.addAll(ids);
    return Set.copyOf(jdbc.queryForList("SELECT c.id FROM customer c WHERE " + scope.sql() + " AND c.id IN (" + String.join(",", Collections.nCopies(ids.size(), "?"))
        + ")", Long.class, args.toArray()));
  }
}
