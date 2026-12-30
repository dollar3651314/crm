package app.crm.mtsync.internal;

import app.crm.common.guard.NonProductionOnly;
import app.crm.common.guard.ProductionGuard;
import app.crm.customer.api.Customers;
import app.crm.mtsync.api.SimTradeTargets;
import java.util.ArrayList;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * {@link SimTradeTargets} 的实现（crm-sim-console#1）：只读。mt_account 是本模块的表，自己查；客户（客户号、上级 IB）经 customer 模块的 api
 * {@link Customers}（crm-sim-console#2，#260 审查 🟡2：以前直接查 customer 表），结果和 deploy/crm 的 {@code demo_trade_accounts} 一致。
 * 生产两道：非生产 profile；{@link NonProductionOnly}（万一注册进生产，ProductionGuard 拒绝启动）。
 */
@Component
@Profile(ProductionGuard.NON_PROD)
@NonProductionOnly
class SimTradeTargetsRepo implements SimTradeTargets {
  private final JdbcTemplate jdbc;
  private final Customers customers;

  SimTradeTargetsRepo(JdbcTemplate jdbc, Customers customers) {
    this.jdbc = jdbc;
    this.customers = customers;
  }

  @Override
  public List<Target> byLogin(long login) {
    List<Long[]> rows = jdbc.query("SELECT login, customer_id FROM mt_account WHERE login = ?", (rs, i) -> {
      long l = rs.getLong("login");
      long c = rs.getLong("customer_id");
      return new Long[] {l, rs.wasNull() ? null : c};
    }, login);
    List<Target> out = new ArrayList<>();
    for (Long[] r : rows) {
      if (r[1] == null) {
        out.add(new Target(r[0], null, false));
        continue;
      }
      Customers.Customer c = customers.get(r[1]);
      out.add(new Target(r[0], c.no(), c.parentIbId() != null));
    }
    return out;
  }

  @Override
  public List<Target> byCustomerNo(String customerNo) {
    Customers.Customer c = customers.byNo(customerNo);
    if (c == null) return List.of();
    List<Long> logins = jdbc.queryForList("SELECT login FROM mt_account WHERE customer_id = ? ORDER BY login", Long.class, c.id());
    if (logins.isEmpty()) return List.of(new Target(null, c.no(), c.parentIbId() != null));
    List<Target> out = new ArrayList<>();
    for (long l : logins) out.add(new Target(l, c.no(), c.parentIbId() != null));
    return out;
  }
}
