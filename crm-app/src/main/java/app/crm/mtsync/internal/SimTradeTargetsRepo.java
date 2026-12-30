package app.crm.mtsync.internal;

import app.crm.common.guard.NonProductionOnly;
import app.crm.common.guard.ProductionGuard;
import app.crm.mtsync.api.SimTradeTargets;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * {@link SimTradeTargets} 的实现（crm-sim-console#1）：只读查 mt_account 和 customer，和 deploy/crm 的 {@code demo_trade_accounts} 同一条 SQL（参数化）。
 * 生产两道：非生产 profile；{@link NonProductionOnly}（万一注册进生产，ProductionGuard 拒绝启动）。
 */
@Component
@Profile(ProductionGuard.NON_PROD)
@NonProductionOnly
class SimTradeTargetsRepo implements SimTradeTargets {
  private final JdbcTemplate jdbc;

  SimTradeTargetsRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public List<Target> byLogin(long login) {
    return jdbc.query("SELECT a.login, c.customer_no, IF(c.parent_ib_id IS NULL, 0, 1) AS ib FROM mt_account a LEFT JOIN customer c ON c.id = a.customer_id WHERE a.login = ?",
        (rs, i) -> new Target(rs.getLong("login"), rs.getString("customer_no"), rs.getInt("ib") == 1), login);
  }

  @Override
  public List<Target> byCustomerNo(String customerNo) {
    return jdbc.query("SELECT a.login, c.customer_no, IF(c.parent_ib_id IS NULL, 0, 1) AS ib FROM customer c LEFT JOIN mt_account a ON a.customer_id = c.id"
        + " WHERE c.customer_no = ? ORDER BY a.login", (rs, i) -> {
          long l = rs.getLong("login");
          return new Target(rs.wasNull() ? null : l, rs.getString("customer_no"), rs.getInt("ib") == 1);
        }, customerNo);
  }
}
