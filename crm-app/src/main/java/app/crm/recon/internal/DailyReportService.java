package app.crm.recon.internal;

import app.crm.admin.api.AdminContext;
import app.crm.common.time.ServerTime;
import app.crm.common.web.DataScope;
import app.crm.common.web.DayRange;
import app.crm.common.web.Paging;
import app.crm.recon.api.DailyReportRow;
import app.crm.recon.api.DailyReports;
import app.crm.sales.api.PerfEvents;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 后台日报（第 3 批 B3-7；FN-10、L15、R-12-09、T-3、T-8 / T-9、M-3）。
 *
 * <p>只读现有表，实时算，不建快照：注册 / 认证来自 {@code customer} 的 UTC 时刻，按 {@link ServerTime} 归服务器日；
 * 首次入金 / 入金来自 {@code perf_event} 的 {@code server_day}（事件写入时已经算好）。出金来自 {@code fund_tx}
 * 的 {@code WITHDRAW + DONE}，按完成那一刻的 {@code updated_at} 归服务器日。手续费不返回。
 * <p>手数、佣金（第 5 批 B5-9 接上，Q12；口径是我方默认、待产品定）：手数 = 当天平仓的计佣量合计 ÷ 10,000（{@code perf_event} 的 CLOSE，
 * 每笔已换成手；MT5 最小 0.01 手 = 原值 100，按笔到分后相加和合计后再除相同）；佣金 = 当天的日结单入账金额（{@code settlement} 已入账的，
 * 冻结的不算；按日结单的服务器日），客户范围按 IB 本人。
 * 各列都按客户当前归属销售做数据范围过滤。
 */
@Service
public class DailyReportService implements DailyReports {
  private static final DateTimeFormatter WALL_TIME = DateTimeFormatter.ofPattern("HH:mm:ss");
  private static final BigDecimal ZERO = new BigDecimal("0.00");

  private final JdbcTemplate jdbc;
  private final Clock clock;

  public DailyReportService(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  public Paging.Page<DailyReportRow> daily(AdminContext ctx, Integer size, String after, String span, String from, String to) {
    DayRange range = DayRange.of(span, from, to, clock);
    Paging paging = Paging.of(size, after);
    Map<LocalDate, Bucket> buckets = buckets(range, ctx);

    List<LocalDate> days = new ArrayList<>();
    for (LocalDate d = range.to(); d != null && !d.isBefore(range.from()); d = d.minusDays(1)) {
      days.add(d);
    }

    long registrations = 0;
    BigDecimal deposit = BigDecimal.ZERO;
    BigDecimal withdraw = BigDecimal.ZERO;
    for (Bucket b : buckets.values()) {
      registrations += b.registrations;
      deposit = deposit.add(b.deposit);
      withdraw = withdraw.add(b.withdraw);
    }

    int start = 0;
    if (paging.after() != null) {
      LocalDate cursorDay = ServerTime.serverDay(paging.after().at().toInstant(ZoneOffset.UTC));
      while (start < days.size() && !days.get(start).isBefore(cursorDay)) start++;
    }
    int end = Math.min(start + paging.size(), days.size());
    LocalDate today = ServerTime.serverDay(clock.instant());
    List<DailyReportRow> rows = new ArrayList<>(Math.max(0, end - start));
    for (int i = start; i < end; i++) {
      LocalDate day = days.get(i);
      Bucket b = buckets.get(day);
      BigDecimal dayDeposit = b == null ? ZERO : b.deposit;
      BigDecimal dayWithdraw = b == null ? ZERO : b.withdraw;
      String amount = money(dayDeposit);
      String out = money(dayWithdraw);
      rows.add(new DailyReportRow(day.toString(), day.equals(today), b == null ? 0 : b.registrations, b == null ? 0 : b.kycApproved,
          b == null ? 0 : b.firstDeposits, amount, out, money(dayDeposit.subtract(dayWithdraw)), money(b == null ? ZERO : b.lots),
          money(b == null ? ZERO : b.commission)));
    }
    String next = null;
    if (end < days.size() && end > start) {
      LocalDateTime at = LocalDateTime.ofInstant(ServerTime.dayStartUtc(days.get(end - 1)), ZoneOffset.UTC);
      next = new Paging.Cursor(at, 0).encode();
    }

    Map<String, Object> stats = new LinkedHashMap<>();
    stats.put("registrations", registrations);
    stats.put("depositTotal", money(deposit));
    stats.put("withdrawTotal", money(withdraw));
    stats.put("netDeposit", money(deposit.subtract(withdraw)));
    stats.put("asOf", ServerTime.toWall(clock.instant()).toLocalTime().format(WALL_TIME));
    return new Paging.Page<>(rows, days.size(), paging.size(), next, stats);
  }

  /** crm-proto-gap#1：首页看板的近 N 天（N 在 1～7），就是日报接口按这几天取一页（每页 10 条，7 天一页放得下），口径、数据范围和日报页完全一样 */
  @Override
  public Recent recent(AdminContext ctx, int days) {
    if (days < 1 || days > MAX_DAYS) throw new IllegalArgumentException("看板只看 1～" + MAX_DAYS + " 天");
    LocalDate today = ServerTime.serverDay(clock.instant());
    Paging.Page<DailyReportRow> page = daily(ctx, 10, null, null, today.minusDays(days - 1L).toString(), today.toString());
    return new Recent(page.items(), String.valueOf(page.stats().get("asOf")));
  }

  @Override
  public Recent range(AdminContext ctx, LocalDate from, LocalDate to) {
    if (from == null || to == null || from.isAfter(to) || from.plusDays(MAX_RANGE_DAYS - 1L).isBefore(to)) {
      throw new IllegalArgumentException("看板一次只算 1～" + MAX_RANGE_DAYS + " 天");
    }
    DayRange range = DayRange.of(null, from.toString(), to.toString(), clock);
    Map<LocalDate, Bucket> buckets = buckets(range, ctx);
    LocalDate today = ServerTime.serverDay(clock.instant());
    List<DailyReportRow> rows = new ArrayList<>();
    for (LocalDate day = to; !day.isBefore(from); day = day.minusDays(1)) {
      Bucket b = buckets.get(day);
      BigDecimal dep = b == null ? ZERO : b.deposit;
      BigDecimal wd = b == null ? ZERO : b.withdraw;
      rows.add(new DailyReportRow(day.toString(), day.equals(today), b == null ? 0 : b.registrations, b == null ? 0 : b.kycApproved,
          b == null ? 0 : b.firstDeposits, money(dep), money(wd), money(dep.subtract(wd)), money(b == null ? ZERO : b.lots),
          money(b == null ? ZERO : b.commission)));
    }
    return new Recent(rows, ServerTime.toWall(clock.instant()).toLocalTime().format(WALL_TIME));
  }

  private Map<LocalDate, Bucket> buckets(DayRange range, AdminContext ctx) {
    Map<LocalDate, Bucket> buckets = new LinkedHashMap<>();
    for (LocalDate d = range.to(); !d.isBefore(range.from()); d = d.minusDays(1)) {
      buckets.put(d, new Bucket());
    }
    DataScope.Clause scope = ctx.scope("c.sales_id");
    LocalDateTime start = range.startUtc();
    LocalDateTime end = range.endUtc();

    List<Object> customerArgs = new ArrayList<>();
    customerArgs.add(start);
    customerArgs.add(end);
    customerArgs.addAll(scope.args());
    jdbc.query("SELECT c.created_at FROM customer c WHERE c.created_at >= ? AND c.created_at < ? AND " + scope.sql(), rs -> {
      LocalDate day = ServerTime.serverDay(rs.getObject("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC));
      Bucket b = buckets.get(day);
      if (b != null) b.registrations++;
    }, customerArgs.toArray());

    List<Object> kycArgs = new ArrayList<>();
    kycArgs.add(start);
    kycArgs.add(end);
    kycArgs.addAll(scope.args());
    jdbc.query("SELECT c.kyc_verified_at FROM customer c WHERE c.kyc_verified_at IS NOT NULL"
        + " AND c.kyc_verified_at >= ? AND c.kyc_verified_at < ? AND " + scope.sql(), rs -> {
      LocalDate day = ServerTime.serverDay(rs.getObject("kyc_verified_at", LocalDateTime.class).toInstant(ZoneOffset.UTC));
      Bucket b = buckets.get(day);
      if (b != null) b.kycApproved++;
    }, kycArgs.toArray());

    List<Object> perfArgs = new ArrayList<>();
    perfArgs.add(Date.valueOf(range.from()));
    perfArgs.add(Date.valueOf(range.to()));
    perfArgs.addAll(scope.args());
    jdbc.query("SELECT e.server_day, e.event_type, e.amount FROM perf_event e JOIN customer c ON c.id = e.customer_id"
        + " WHERE e.server_day >= ? AND e.server_day <= ? AND " + scope.sql(), rs -> {
      LocalDate day = rs.getDate("server_day").toLocalDate();
      Bucket b = buckets.get(day);
      if (b == null) return;
      String type = rs.getString("event_type");
      if (PerfEvents.DEPOSIT.equals(type) || PerfEvents.DEPOSIT_REVERSED.equals(type)) {
        b.deposit = b.deposit.add(rs.getBigDecimal("amount"));
      } else if (PerfEvents.FIRST_DEPOSIT.equals(type)) {
        b.firstDeposits++;
      } else if (PerfEvents.FIRST_DEPOSIT_REVERSED.equals(type)) {
        b.firstDeposits--;
      } else if (PerfEvents.CLOSE.equals(type)) {
        b.lots = b.lots.add(rs.getBigDecimal("amount"));
      }
    }, perfArgs.toArray());

    List<Object> withdrawArgs = new ArrayList<>();
    withdrawArgs.add(start);
    withdrawArgs.add(end);
    withdrawArgs.addAll(scope.args());
    jdbc.query("SELECT f.amount, f.updated_at FROM fund_tx f JOIN customer c ON c.id = f.customer_id"
        + " WHERE f.type = 'WITHDRAW' AND f.status = 'DONE' AND f.updated_at >= ? AND f.updated_at < ? AND " + scope.sql(), rs -> {
      LocalDate day = ServerTime.serverDay(rs.getObject("updated_at", LocalDateTime.class).toInstant(ZoneOffset.UTC));
      Bucket b = buckets.get(day);
      if (b != null) b.withdraw = b.withdraw.add(rs.getBigDecimal("amount"));
    }, withdrawArgs.toArray());

    List<Object> settleArgs = new ArrayList<>();
    settleArgs.add(Date.valueOf(range.from()));
    settleArgs.add(Date.valueOf(range.to()));
    settleArgs.addAll(scope.args());
    jdbc.query("SELECT s.server_day, s.amount FROM settlement s JOIN customer c ON c.id = s.customer_id"
        + " WHERE s.status = 'CREDITED' AND s.server_day >= ? AND s.server_day <= ? AND " + scope.sql(), rs -> {
      Bucket b = buckets.get(rs.getDate("server_day").toLocalDate());
      if (b != null) b.commission = b.commission.add(rs.getBigDecimal("amount"));
    }, settleArgs.toArray());
    return buckets;
  }

  private static String money(BigDecimal v) {
    return (v == null ? BigDecimal.ZERO : v).setScale(2, RoundingMode.HALF_UP).toPlainString();
  }

  private static final class Bucket {
    long registrations;
    long kycApproved;
    long firstDeposits;
    BigDecimal deposit = ZERO;
    BigDecimal withdraw = ZERO;
    BigDecimal lots = ZERO;
    BigDecimal commission = ZERO;
  }
}
