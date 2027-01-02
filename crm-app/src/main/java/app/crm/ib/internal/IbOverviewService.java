package app.crm.ib.internal;

import app.crm.common.error.BizException;
import app.crm.common.metrics.DisplayMetrics;
import app.crm.common.metrics.DisplayMetrics.Days;
import app.crm.common.time.ServerTime;
import app.crm.ib.api.IbTrees;
import app.crm.rebate.api.CommissionStats;
import app.crm.rebate.api.TradedLots;
import app.crm.sales.api.PerfEvents;
import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 门户 IB 首页概览（界面改版 PR2，《改版需求说明-后端展示项》第 3 节；{@code GET /api/portal/ib/overview}）。口径在 {@link DisplayMetrics}：
 * <ul>
 *   <li>本月佣金：本人那一层（commission_item.ib_id = 自己）本月合计，所有状态（Q1 同一条件）；</li>
 *   <li>近 14 天每日佣金：同上，最近 14 个服务器日（含今天）每天一个数，没有的天补 0，另给 14 天合计；</li>
 *   <li>本月入金（Q4）：名下交易账号（同"名下客户"页：当前归属段挂在自己或下级名下的账号）所属客户，一个客户只算一次；
 *       入金 = 业绩事件 DEPOSIT + DEPOSIT_REVERSED（含冲正，同日报），出金 = fund_tx WITHDRAW + DONE 按完成时刻，净入金 = 入金 − 出金；</li>
 *   <li>本月手数较上月（Q5）：名下账号本月手数（同"名下客户"页，{@link TradedLots}）和上月同期比，上月同期 0 → null。</li>
 * </ul>
 * 只看自己链上的；不是 IB 回 404 NOT_IB。回应里没有自增 id、客户姓名（C162）。只读。
 */
@Service
public class IbOverviewService {
  private static final DateTimeFormatter HMS = DateTimeFormatter.ofPattern("HH:mm:ss");
  /** 一次 IN (...) 最多几个客户 */
  static final int BATCH = 500;

  private final JdbcTemplate jdbc;
  private final IbTrees trees;
  private final IbInviteService invites;
  private final Clock clock;
  private final TradedLots lots;
  private final CommissionStats commissions;

  public IbOverviewService(JdbcTemplate jdbc, IbTrees trees, IbInviteService invites, Clock clock, TradedLots lots, CommissionStats commissions) {
    this.jdbc = jdbc;
    this.trees = trees;
    this.invites = invites;
    this.clock = clock;
    this.lots = lots;
    this.commissions = commissions;
  }

  public Map<String, Object> overview(long customerId) {
    Long me = invites.activeNode(customerId);
    if (me == null) throw new BizException(404, "NOT_IB", "你还不是 IB");
    LocalDate today = ServerTime.serverDay(clock.instant());
    LocalDate first = today.withDayOfMonth(1);
    LocalDate d14 = today.minusDays(DisplayMetrics.IB_DAILY_DAYS - 1L);

    Map<LocalDate, BigDecimal> byDay = commissions.ibDaily(me, first.isBefore(d14) ? first : d14, today);
    BigDecimal month = BigDecimal.ZERO;
    for (Map.Entry<LocalDate, BigDecimal> e : byDay.entrySet()) if (!e.getKey().isBefore(first)) month = month.add(e.getValue());
    List<Map<String, Object>> daily = new ArrayList<>();
    BigDecimal sum14 = BigDecimal.ZERO;
    for (LocalDate d = d14; !d.isAfter(today); d = d.plusDays(1)) {
      BigDecimal v = byDay.getOrDefault(d, BigDecimal.ZERO);
      sum14 = sum14.add(v);
      Map<String, Object> x = new LinkedHashMap<>();
      x.put("serverDay", d.toString());
      x.put("amount", DisplayMetrics.money(v));
      daily.add(x);
    }

    List<IbTrees.Node> tree = trees.subtree(me);
    String marks = String.join(",", tree.stream().map(x -> "?").toList());
    List<Long> logins = new ArrayList<>();
    Set<Long> customers = new LinkedHashSet<>();
    jdbc.query("SELECT a.login, a.customer_id FROM account_attr_log l JOIN mt_account a ON a.login = l.login"
        + " WHERE l.effective_to_mt5_utc IS NULL AND l.ib_id IN (" + marks + ")", rs -> {
          logins.add(rs.getLong("login"));
          customers.add(rs.getLong("customer_id"));
        }, tree.stream().map(IbTrees.Node::id).toArray());

    BigDecimal dep = BigDecimal.ZERO;
    BigDecimal wd = BigDecimal.ZERO;
    List<Long> cs = List.copyOf(customers);
    Timestamp monthStart = Timestamp.from(ServerTime.dayStartUtc(first));
    Timestamp end = Timestamp.from(ServerTime.dayStartUtc(today.plusDays(1)));
    for (int i = 0; i < cs.size(); i += BATCH) {
      List<Long> part = cs.subList(i, Math.min(cs.size(), i + BATCH));
      String in = String.join(",", part.stream().map(x -> "?").toList());
      List<Object> a = new ArrayList<>(part);
      a.add(Date.valueOf(first));
      a.add(Date.valueOf(today));
      a.add(PerfEvents.DEPOSIT);
      a.add(PerfEvents.DEPOSIT_REVERSED);
      // 索引 idx_perf_event_customer_day (customer_id, server_day)
      BigDecimal d = jdbc.queryForObject("SELECT COALESCE(SUM(e.amount), 0) FROM perf_event e WHERE e.customer_id IN (" + in + ")"
          + " AND e.server_day >= ? AND e.server_day <= ? AND e.event_type IN (?, ?)", BigDecimal.class, a.toArray());
      dep = dep.add(d == null ? BigDecimal.ZERO : d);
      List<Object> b = new ArrayList<>(part);
      b.add(monthStart);
      b.add(end);
      // 索引 idx_fund_tx_customer_type_status (customer_id, type, status, id)
      BigDecimal w = jdbc.queryForObject("SELECT COALESCE(SUM(f.amount), 0) FROM fund_tx f FORCE INDEX (idx_fund_tx_customer_type_status)"
          + " WHERE f.customer_id IN (" + in + ") AND f.type = 'WITHDRAW' AND f.status = 'DONE' AND f.updated_at >= ? AND f.updated_at < ?",
          BigDecimal.class, b.toArray());
      wd = wd.add(w == null ? BigDecimal.ZERO : w);
    }

    Days prevDays = DisplayMetrics.samePeriodLastMonth(today);
    BigDecimal lotsNow = total(lots.between(logins, first, today));
    BigDecimal lotsPrev = total(lots.between(logins, prevDays.from(), prevDays.to()));

    Map<String, Object> m = new LinkedHashMap<>();
    m.put("monthCommission", DisplayMetrics.money(month));
    m.put("daily", daily);
    m.put("sum14", DisplayMetrics.money(sum14));
    m.put("monthDeposit", DisplayMetrics.money(DisplayMetrics.IB_DEPOSIT_MINUS_WITHDRAW ? dep.subtract(wd) : dep));
    m.put("monthDepositIn", DisplayMetrics.money(dep));
    m.put("monthWithdraw", DisplayMetrics.money(wd));
    m.put("depositCustomers", customers.size());
    m.put("lots", DisplayMetrics.money(lotsNow));
    m.put("lotsPrev", DisplayMetrics.money(lotsPrev));
    m.put("lotsChangePct", DisplayMetrics.changePct(lotsNow, lotsPrev));
    m.put("accountCount", logins.size());
    m.put("range", Map.of("from", first.toString(), "to", today.toString()));
    m.put("prevRange", Map.of("from", prevDays.from().toString(), "to", prevDays.to().toString()));
    m.put("snapshotAt", ServerTime.toWall(clock.instant()).toLocalTime().format(HMS));
    return m;
  }

  private static BigDecimal total(Map<Long, String> perLogin) {
    BigDecimal s = BigDecimal.ZERO;
    for (String v : perLogin.values()) s = s.add(new BigDecimal(v));
    return s;
  }
}
