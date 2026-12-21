package app.crm.sales.internal;

import app.crm.admin.api.AdminContext;
import app.crm.common.error.BizException;
import app.crm.common.time.ServerTime;
import app.crm.common.web.DataScope;
import java.math.BigDecimal;
import java.sql.Date;
import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 业绩看板（第 5 批 B5-9；XS-01；说明书 R-12-12）：按服务器日看净入金（入金 − 出金）、手数、新开户数，首次入金人数作参考。
 *
 * <p>数据范围：销售看自己，主管看本团队（本人 + 本团队<b>当前</b>成员，和 #100 的数据范围一致；每人一行），运营看全部（含待分配池一行）。
 * 前一天及更早读 {@code perf_daily}（还没生成的那天 {@code snapshot = false}、没有行）；今天"截至此刻"直接查 {@code perf_event}。
 * 每人一行 = 这位销售那天各团队行相加（一天换过团队时快照里有两行）。
 */
@Service
public class PerfBoardService {
  private static final DateTimeFormatter WALL_TIME = DateTimeFormatter.ofPattern("HH:mm:ss");
  private final JdbcTemplate jdbc;
  private final Clock clock;

  public PerfBoardService(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  public Map<String, Object> board(AdminContext ctx, String dayParam) {
    LocalDate today = ServerTime.serverDay(clock.instant());
    LocalDate day = today;
    if (dayParam != null && !dayParam.isBlank()) {
      try {
        day = LocalDate.parse(dayParam.strip());
      } catch (DateTimeParseException e) {
        throw new BizException(400, "DAY_INVALID", "日期格式是 YYYY-MM-DD");
      }
      if (day.isAfter(today)) throw new BizException(400, "DAY_INVALID", "不能选今天以后的日期");
    }
    boolean live = day.equals(today);
    DataScope.Clause scope = ctx.scope("x.sales_id");
    List<Object> args = new ArrayList<>();
    args.add(Date.valueOf(day));
    args.addAll(scope.args());
    String inner = live
        ? "SELECT e.sales_id,"
            + " SUM(CASE WHEN e.event_type IN ('DEPOSIT','DEPOSIT_REVERSED') THEN e.amount ELSE 0 END) AS deposit,"
            + " -SUM(CASE WHEN e.event_type = 'WITHDRAW' THEN e.amount ELSE 0 END) AS withdraw,"
            + " SUM(CASE WHEN e.event_type = 'CLOSE' THEN e.amount ELSE 0 END) AS lots,"
            + " SUM(CASE WHEN e.event_type = 'FIRST_ACCOUNT' THEN 1 ELSE 0 END) AS new_accounts,"
            + " SUM(CASE WHEN e.event_type = 'FIRST_DEPOSIT' THEN 1 WHEN e.event_type = 'FIRST_DEPOSIT_REVERSED' THEN -1 ELSE 0 END) AS first_deposits,"
            + " GROUP_CONCAT(DISTINCT e.team_id) AS teams"
            + " FROM perf_event e WHERE e.server_day = ? GROUP BY e.sales_id"
        : "SELECT NULLIF(d.sales_id, 0) AS sales_id, SUM(d.deposit) AS deposit, SUM(d.withdraw) AS withdraw, SUM(d.lots) AS lots,"
            + " SUM(d.new_accounts) AS new_accounts, SUM(d.first_deposits) AS first_deposits, GROUP_CONCAT(DISTINCT NULLIF(d.team_id, 0)) AS teams"
            + " FROM perf_daily d WHERE d.server_day = ? GROUP BY d.sales_id";
    List<Map<String, Object>> rows = new ArrayList<>();
    BigDecimal dep = BigDecimal.ZERO.setScale(2);
    BigDecimal wd = BigDecimal.ZERO.setScale(2);
    BigDecimal lots = BigDecimal.ZERO.setScale(2);
    long accounts = 0;
    long ftd = 0;
    for (Map<String, Object> r : jdbc.queryForList("SELECT x.*, s.name AS sales_name FROM (" + inner + ") x LEFT JOIN staff s ON s.id = x.sales_id"
        + " WHERE " + scope.sql() + " ORDER BY x.sales_id IS NULL, x.sales_id", args.toArray())) {
      BigDecimal d = money(r.get("deposit"));
      BigDecimal w = money(r.get("withdraw"));
      BigDecimal l = money(r.get("lots"));
      long a = ((Number) r.get("new_accounts")).longValue();
      long f = ((Number) r.get("first_deposits")).longValue();
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("salesId", r.get("sales_id"));
      row.put("salesName", r.get("sales_name"));
      row.put("teams", teamNames((String) r.get("teams")));
      row.put("deposit", d.toPlainString());
      row.put("withdraw", w.toPlainString());
      row.put("netDeposit", d.subtract(w).toPlainString());
      row.put("lots", l.toPlainString());
      row.put("newAccounts", a);
      row.put("firstDeposits", f);
      rows.add(row);
      dep = dep.add(d);
      wd = wd.add(w);
      lots = lots.add(l);
      accounts += a;
      ftd += f;
    }
    Map<String, Object> totals = new LinkedHashMap<>();
    totals.put("deposit", dep.toPlainString());
    totals.put("withdraw", wd.toPlainString());
    totals.put("netDeposit", dep.subtract(wd).toPlainString());
    totals.put("lots", lots.toPlainString());
    totals.put("newAccounts", accounts);
    totals.put("firstDeposits", ftd);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("day", day.toString());
    out.put("today", live);
    out.put("asOf", live ? ServerTime.toWall(clock.instant()).toLocalTime().format(WALL_TIME) : null);
    out.put("snapshot", live || Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM perf_daily WHERE server_day = ?)", Boolean.class,
        Date.valueOf(day))));
    out.put("scope", ctx.dataScope().name());
    out.put("totals", totals);
    out.put("rows", rows);
    return out;
  }

  private List<String> teamNames(String ids) {
    List<String> out = new ArrayList<>();
    if (ids == null || ids.isBlank()) return out;
    for (String id : ids.split(",")) {
      jdbc.query("SELECT name FROM team WHERE id = ?", rs -> {
        out.add(rs.getString(1));
      }, Long.parseLong(id.strip()));
    }
    return out;
  }

  private static BigDecimal money(Object v) {
    return (v == null ? BigDecimal.ZERO : new BigDecimal(v.toString())).setScale(2, java.math.RoundingMode.HALF_UP);
  }
}
