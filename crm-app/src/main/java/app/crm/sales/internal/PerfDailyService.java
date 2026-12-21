package app.crm.sales.internal;

import app.crm.common.time.ServerTime;
import app.crm.sales.api.PerfEvents;
import java.math.BigDecimal;
import java.sql.Date;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 业绩日快照 {@code perf_daily}（第 5 批 B5-9；技术方案 7.7、说明书 R-12-10、R-12-12）。
 *
 * <p>一个销售、一个团队、一个服务器日一行，由 {@code perf_event} 按 (销售, 团队, 服务器日) 汇总后 upsert（表只增不删，不能"删掉重算"）。
 * 前一天的在服务器 01:00 起生成（{@link #DUE_AT}；第 6 批再接进夜间任务链，H6）；之后这一天又来了事件（迟到的成交、对账补单），
 * 只重算受影响的那几行：候选键 = 前一天的全部键 + 上一轮之后新写的事件的键（{@code created_at} ≥ 上一轮汇总时刻 − {@link #MARGIN_MINUTES} 分钟，
 * 留余量给汇总时还没提交的事务）。两轮同时跑结果一样（每行都是"按事件从头合计"再覆盖）。"今天截至此刻"不读这张表，直接查事件。
 */
@Service
public class PerfDailyService {
  /** 前一天的快照在服务器 01:00 起生成（R-12-12） */
  static final LocalTime DUE_AT = LocalTime.of(1, 0);
  /** 晚到事件的余量：汇总时还没提交的事务，它的 created_at 可能早于这一轮的汇总时刻 */
  static final int MARGIN_MINUTES = 10;

  private final JdbcTemplate jdbc;
  private final Clock clock;

  public PerfDailyService(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  /** 一行合计（金额到分；手数到 0.01 手） */
  public record Totals(BigDecimal deposit, BigDecimal withdraw, BigDecimal netDeposit, BigDecimal lots, long newAccounts, long firstDeposits, long events) {}

  /** 按 (销售, 团队, 服务器日) 的一个键；sales、team 为 0 表示待分配池 / 没有团队 */
  record Key(long sales, long team, LocalDate day) {}

  /**
   * 生成到期的快照，返回这一轮 upsert 了几行。服务器 01:00 前只处理到前天（前一天还没到期），之后处理到前一天。
   */
  public int runDue() {
    LocalDateTime wall = ServerTime.toWall(clock.instant());
    LocalDate maxDay = wall.toLocalDate().minusDays(wall.toLocalTime().isBefore(DUE_AT) ? 2 : 1);
    LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    LocalDateTime last = jdbc.queryForObject("SELECT MAX(computed_at) FROM perf_daily", LocalDateTime.class);
    LocalDateTime since = last == null ? LocalDateTime.of(1970, 1, 1, 0, 0) : last.minusMinutes(MARGIN_MINUTES);
    List<Key> keys = jdbc.query("SELECT DISTINCT IFNULL(sales_id, 0), IFNULL(team_id, 0), server_day FROM perf_event"
            + " WHERE server_day <= ? AND (server_day = ? OR created_at >= ?)",
        (rs, i) -> new Key(rs.getLong(1), rs.getLong(2), rs.getDate(3).toLocalDate()), Date.valueOf(maxDay), Date.valueOf(maxDay), since);
    for (Key k : keys) upsert(k, now);
    return keys.size();
  }

  /** 生成某一天全部的行（测试、补数据用；和 {@link #runDue} 的结果一样） */
  public int rebuild(LocalDate day) {
    LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    List<Key> keys = jdbc.query("SELECT DISTINCT IFNULL(sales_id, 0), IFNULL(team_id, 0), server_day FROM perf_event WHERE server_day = ?",
        (rs, i) -> new Key(rs.getLong(1), rs.getLong(2), rs.getDate(3).toLocalDate()), Date.valueOf(day));
    for (Key k : keys) upsert(k, now);
    return keys.size();
  }

  private void upsert(Key k, LocalDateTime now) {
    Totals t = totals(" e.sales_id <=> ? AND e.team_id <=> ? AND e.server_day = ?",
        args(k.sales() == 0 ? null : k.sales(), k.team() == 0 ? null : k.team(), Date.valueOf(k.day())));
    jdbc.update("INSERT INTO perf_daily (sales_id, team_id, server_day, deposit, withdraw, net_deposit, lots, new_accounts, first_deposits, event_count,"
            + " computed_at, created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)"
            + " ON DUPLICATE KEY UPDATE deposit = VALUES(deposit), withdraw = VALUES(withdraw), net_deposit = VALUES(net_deposit), lots = VALUES(lots),"
            + " new_accounts = VALUES(new_accounts), first_deposits = VALUES(first_deposits), event_count = VALUES(event_count), computed_at = VALUES(computed_at)",
        k.sales(), k.team(), Date.valueOf(k.day()), t.deposit(), t.withdraw(), t.netDeposit(), t.lots(), t.newAccounts(), t.firstDeposits(), t.events(),
        now, now);
  }

  /** 按条件合计事件（条件以 e. 为别名；看板"今天截至此刻"也用它） */
  Totals totals(String where, List<Object> args) {
    return jdbc.queryForObject("SELECT"
            + " COALESCE(SUM(CASE WHEN e.event_type IN ('" + PerfEvents.DEPOSIT + "','" + PerfEvents.DEPOSIT_REVERSED + "') THEN e.amount END), 0),"
            + " COALESCE(-SUM(CASE WHEN e.event_type = '" + PerfEvents.WITHDRAW + "' THEN e.amount END), 0),"
            + " COALESCE(SUM(CASE WHEN e.event_type = '" + PerfEvents.CLOSE + "' THEN e.amount END), 0),"
            + " COALESCE(SUM(CASE WHEN e.event_type = '" + PerfEvents.FIRST_ACCOUNT + "' THEN 1 END), 0),"
            + " COALESCE(SUM(CASE WHEN e.event_type = '" + PerfEvents.FIRST_DEPOSIT + "' THEN 1 WHEN e.event_type = '" + PerfEvents.FIRST_DEPOSIT_REVERSED
            + "' THEN -1 END), 0),"
            + " COUNT(*) FROM perf_event e WHERE" + where,
        (rs, i) -> {
          BigDecimal dep = rs.getBigDecimal(1).setScale(2);
          BigDecimal wd = rs.getBigDecimal(2).setScale(2);
          return new Totals(dep, wd, dep.subtract(wd), rs.getBigDecimal(3).setScale(2), rs.getLong(4), rs.getLong(5), rs.getLong(6));
        }, args.toArray());
  }

  static List<Object> args(Object... a) {
    List<Object> out = new ArrayList<>(a.length);
    for (Object o : a) out.add(o);
    return out;
  }
}
