package app.crm.rebate.internal;

import static app.crm.common.metrics.DisplayMetrics.COMMISSION_DAY_COLUMN;
import static app.crm.common.metrics.DisplayMetrics.COMMISSION_STATUS_SQL;

import app.crm.admin.api.AdminContext;
import app.crm.common.web.DataScope;
import app.crm.rebate.api.CommissionStats;
import java.math.BigDecimal;
import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** {@link CommissionStats} 的实现（界面改版 PR2）。SQL 里的归日列、状态条件取自 {@code DisplayMetrics}，口径只在那里改 */
@Service
class CommissionStatsService implements CommissionStats {
  private final JdbcTemplate jdbc;

  CommissionStatsService(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public Map<LocalDate, BigDecimal> dailyTotals(AdminContext ctx, LocalDate from, LocalDate to) {
    DataScope.Clause scope = ctx.scope("c.sales_id");
    List<Object> args = new ArrayList<>(List.of(Date.valueOf(from), Date.valueOf(to)));
    args.addAll(scope.args());
    Map<LocalDate, BigDecimal> out = new LinkedHashMap<>();
    jdbc.query("SELECT " + COMMISSION_DAY_COLUMN + " AS d, SUM(ci.amount) AS amt FROM commission_item ci FORCE INDEX (idx_commission_item_day)"
        + " JOIN ib_node n ON n.id = ci.ib_id JOIN customer c ON c.id = n.customer_id"
        + " WHERE " + COMMISSION_DAY_COLUMN + " >= ? AND " + COMMISSION_DAY_COLUMN + " <= ? AND " + COMMISSION_STATUS_SQL + " AND " + scope.sql()
        + " GROUP BY " + COMMISSION_DAY_COLUMN, rs -> {
          out.put(rs.getDate("d").toLocalDate(), rs.getBigDecimal("amt"));
        }, args.toArray());
    return out;
  }

  @Override
  public List<TopIb> topIbs(AdminContext ctx, LocalDate from, LocalDate to, int limit) {
    DataScope.Clause scope = ctx.scope("c.sales_id");
    List<Object> args = new ArrayList<>(List.of(Date.valueOf(from), Date.valueOf(to)));
    args.addAll(scope.args());
    args.add(limit);
    return jdbc.query("SELECT c.customer_no, c.name, t.amt FROM (SELECT ci.ib_id, SUM(ci.amount) AS amt FROM commission_item ci FORCE INDEX (idx_commission_item_day)"
        + " JOIN ib_node n ON n.id = ci.ib_id JOIN customer c ON c.id = n.customer_id"
        + " WHERE " + COMMISSION_DAY_COLUMN + " >= ? AND " + COMMISSION_DAY_COLUMN + " <= ? AND " + COMMISSION_STATUS_SQL + " AND " + scope.sql()
        + " GROUP BY ci.ib_id) t JOIN ib_node n ON n.id = t.ib_id JOIN customer c ON c.id = n.customer_id"
        + " ORDER BY t.amt DESC, c.customer_no ASC LIMIT ?",
        (rs, i) -> new TopIb(rs.getString("customer_no"), rs.getString("name"), rs.getBigDecimal("amt")), args.toArray());
  }

  @Override
  public Map<LocalDate, BigDecimal> ibDaily(long ibNodeId, LocalDate from, LocalDate to) {
    Map<LocalDate, BigDecimal> out = new LinkedHashMap<>();
    jdbc.query("SELECT " + COMMISSION_DAY_COLUMN + " AS d, SUM(ci.amount) AS amt FROM commission_item ci FORCE INDEX (idx_commission_item_ib_day)"
        + " WHERE ci.ib_id = ? AND " + COMMISSION_DAY_COLUMN + " >= ? AND " + COMMISSION_DAY_COLUMN + " <= ? AND " + COMMISSION_STATUS_SQL
        + " GROUP BY " + COMMISSION_DAY_COLUMN, rs -> {
          out.put(rs.getDate("d").toLocalDate(), rs.getBigDecimal("amt"));
        }, ibNodeId, Date.valueOf(from), Date.valueOf(to));
    return out;
  }
}
