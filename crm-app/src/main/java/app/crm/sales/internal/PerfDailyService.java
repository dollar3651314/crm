package app.crm.sales.internal;

import app.crm.common.time.ServerTime;
import app.crm.sales.api.PerfDailyOps;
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
 * 前一天的由夜间任务链第 ④ 步生成（{@link #runThrough}，第 6 批 B6-1 接进链，H6）；之后这一天又来了事件（迟到的成交、对账补单），
 * 每 10 分钟一轮的 {@link #runLate} 只重算受影响的那几行。
 *
 * <p>"新来的事件"（B241，#102 审查；#112 审查 🔴1、🔴2 改）：两样一起认，满足一样就算——
 * <ul>
 *   <li>事件编号大于水位 {@code perf_daily_mark.last_event_id}（上一整轮开头读到的最大编号）：管一轮中途失败、时钟回拨；</li>
 *   <li>{@code created_at} 不早于"上一整轮的开头 {@code round_start_utc} − {@link #MARGIN_MINUTES} 分钟"：编号在写入时就分了、提交后才看得见，
 *       一个早分到编号、上一轮读完最大编号之后才提交的事务（入金回调、出金打款的大事务里写事件），编号已经小于水位，只能按写入时刻再捞一遍。
 *       锚在上一整轮的开头（不是这一轮的开头）：两轮之间提交的都在窗口里；事务从写事件到提交超过余量的仍会漏（进待统一修复清单）。</li>
 * </ul>
 * 一整轮做完才把水位（只进不退）、开头时刻往前挪（中途失败不挪，下一轮从头再来）。水位是全局的，而一轮只算到它的 maxDay：
 * maxDay 早于前一天的那一轮（重跑、补算老日子）不挪，之后几天的迟到事件留给下一轮。两轮同时跑结果一样（每行都是"按事件从头合计"再覆盖）。
 * "今天截至此刻"不读这张表，直接查事件；今天的行由那天的链第 ④ 步整天生成。
 */
@Service
public class PerfDailyService implements PerfDailyOps {
  /** {@link #runDue}（测试、手动）：前一天的快照在服务器 01:00 起生成（R-12-12）；生产由夜间任务链第 ④ 步生成，不等 01:00 */
  static final LocalTime DUE_AT = LocalTime.of(1, 0);
  /** 晚到事件的余量：早分到编号、这一轮开头还没提交的事务（见类注释） */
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
   * 生成到期的快照（测试、手动用），返回这一轮 upsert 了几行。服务器 01:00 前只处理到前天（前一天还没到期），之后处理到前一天。
   */
  public int runDue() {
    LocalDateTime wall = ServerTime.toWall(clock.instant());
    return runThrough(wall.toLocalDate().minusDays(wall.toLocalTime().isBefore(DUE_AT) ? 2 : 1));
  }

  @Override
  public int runThrough(LocalDate day) {
    return run(day, true);
  }

  /**
   * 每 10 分钟一轮（{@code PerfDailyJob}）：只重算新来的事件涉及的行，到前一天为止。前一天的链第 ④ 步还没做时这里算到的几行也是"按事件从头合计"的对数，
   * 第 ④ 步再整天补齐；不按"已经生成过快照的日子"限制——那样一天没有事件（没有行）、之后才来的迟到事件会被水位越过、漏掉。
   */
  public int runLate() {
    return run(ServerTime.toWall(clock.instant()).toLocalDate().minusDays(1), false);
  }

  /** 水位那一行 */
  record Mark(long lastEventId, LocalDateTime roundStart) {}

  /** wholeDay：maxDay 这一天的全部键都算（链第 ④ 步）；新事件的键算到 maxDay 为止 */
  private int run(LocalDate maxDay, boolean wholeDay) {
    LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    // 先读水位、上一整轮的开头和这一轮的上界：上界之后来的事件下一轮再算
    Mark m = jdbc.queryForObject("SELECT last_event_id, round_start_utc FROM perf_daily_mark WHERE id = 1",
        (rs, i) -> new Mark(rs.getLong(1), rs.getObject(2, LocalDateTime.class)));
    LocalDateTime since = m.roundStart().minusMinutes(MARGIN_MINUTES);
    Long top = jdbc.queryForObject("SELECT MAX(id) FROM perf_event", Long.class);
    List<Key> keys = jdbc.query("SELECT DISTINCT IFNULL(sales_id, 0), IFNULL(team_id, 0), server_day FROM perf_event"
            + " WHERE server_day <= ? AND (" + (wholeDay ? "server_day = ? OR " : "") + "id > ? OR created_at >= ?)",
        (rs, i) -> new Key(rs.getLong(1), rs.getLong(2), rs.getDate(3).toLocalDate()),
        wholeDay ? new Object[] {Date.valueOf(maxDay), Date.valueOf(maxDay), m.lastEventId(), since}
            : new Object[] {Date.valueOf(maxDay), m.lastEventId(), since});
    for (Key k : keys) upsert(k, now);
    // 整轮做完才挪（中途抛出就不挪，下一轮全部再来）。水位是全局的：这一轮只算到 maxDay，maxDay 早于前一天（重跑、补算老日子）就不挪，
    // 不然 (maxDay, 前一天] 的迟到事件会被越过（#112 审查 🔴2）。开头时刻直接写这一轮的（不取较大的）：两轮交错时写回较早的只会让窗口更宽；
    // 时钟回拨后也不会卡在"未来"
    LocalDate yesterday = ServerTime.toWall(clock.instant()).toLocalDate().minusDays(1);
    if (!maxDay.isBefore(yesterday)) {
      jdbc.update("UPDATE perf_daily_mark SET last_event_id = GREATEST(last_event_id, ?), round_start_utc = ?, updated_at = ? WHERE id = 1",
          top == null ? 0L : top, now, now);
    }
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
