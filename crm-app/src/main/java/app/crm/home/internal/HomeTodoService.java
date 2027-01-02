package app.crm.home.internal;

import app.crm.admin.api.AdminContext;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.common.error.BizException;
import app.crm.common.metrics.DisplayMetrics;
import app.crm.common.metrics.DisplayMetrics.Days;
import app.crm.common.metrics.DisplayMetrics.Span;
import app.crm.home.api.ApprovalMix;
import app.crm.home.api.TodoItem;
import app.crm.home.api.TodoSource;
import app.crm.recon.api.DailyReportRow;
import app.crm.recon.api.DailyReports;
import app.crm.rebate.api.CommissionStats;
import java.time.LocalDate;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * 首页：待办 + 经营看板框架（第 1 批 D4-b）。
 *
 * <p>待办：把各模块的 {@link TodoSource} 合起来。先按来源的 {@link TodoSource#perms()} 筛（一个都没有就不调这个来源），
 * 来源里再按更细的权限过滤。按截止时刻升序，没有截止的排最后；同一时刻按来源编号、标题，结果稳定。
 * "超时"由服务器按自己的时钟判（{@code overdue}），前端不用本机时钟。
 *
 * <p>看板：只给有 ZJ-02（日报查看）的人（控制器上卡）。第 1 批 D4-b 只有框架；crm-proto-gap#1 第 3 项接上日报（{@link DailyReports}）：
 * 4 张卡是今天的数，下面带近 7 天合计（注册卡另带近 7 天认证数），再给近 7 天每天的入金 / 出金 / 净入金画折线图。
 * 口径、数据范围（按客户当前归属销售）和"日报"页完全一样，实时算、不建快照。
 */
@Service
public class HomeTodoService {
  static final DateTimeFormatter WALL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  /** 看板的 4 张卡（原型 homeDash：今天入金、今天出金、今天净入金、今天新注册），顺序就是页面上的位置 */
  static final List<String[]> CARDS = List.of(new String[] {"deposit", "今天入金", "Deposits today"},
      new String[] {"withdrawal", "今天出金", "Withdrawals today"}, new String[] {"netDeposit", "今天净入金", "Net deposits today"},
      new String[] {"registrations", "今天新注册", "New registrations today"});

  private final List<TodoSource> sources;
  private final Clock clock;
  private final DailyReports reports;
  private final CommissionStats commissions;
  private final ApprovalMix approvalMix;

  /** 只有待办和 7 天看板（单测用；PR2 的新增项要下面那个构造器） */
  HomeTodoService(List<TodoSource> sources, Clock clock, DailyReports reports) {
    this(sources, clock, reports, null, null);
  }

  @org.springframework.beans.factory.annotation.Autowired
  HomeTodoService(List<TodoSource> sources, Clock clock, DailyReports reports, CommissionStats commissions, ApprovalMix approvalMix) {
    this.commissions = commissions;
    this.approvalMix = approvalMix;
    this.reports = reports;
    List<TodoSource> l = new ArrayList<>(sources);
    l.sort(Comparator.comparing(TodoSource::source));
    for (TodoSource s : l) if (s.perms() == null || s.perms().isEmpty()) throw new IllegalStateException("待办来源 " + s.source() + " 没写要的权限点");
    this.sources = List.copyOf(l);
    this.clock = clock;
  }

  /** 本人能看的待办，按截止排好 */
  public List<TodoItem> todos(AdminContext ctx) {
    List<TodoItem> all = new ArrayList<>();
    for (TodoSource s : sources) {
      if (s.perms().stream().noneMatch(ctx::has)) continue;
      all.addAll(s.items(ctx));
    }
    all.sort(Comparator.comparing(TodoItem::dueUtc, Comparator.nullsLast(Comparator.naturalOrder())).thenComparing(TodoItem::source)
        .thenComparing(TodoItem::titleZh));
    return List.copyOf(all);
  }

  /** 首页待办的返回体：items（时间按服务器时间到秒，overdue = 已过截止）、now（服务器现在） */
  public Map<String, Object> view(AdminContext ctx) {
    LocalDateTime now = ClockConfig.utc(clock);
    List<Map<String, Object>> items = new ArrayList<>();
    for (TodoItem t : todos(ctx)) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("source", t.source());
      row.put("titleZh", t.titleZh());
      row.put("titleEn", t.titleEn());
      row.put("dueAt", wall(t.dueUtc()));
      row.put("overdue", t.dueUtc() != null && now.isAfter(t.dueUtc()));
      row.put("link", t.link());
      // 去处理的按钮文字（D4-3：原型每条待办的按钮写"去做什么"）；来源没给就是 null，前端写"去处理"
      row.put("actionZh", t.actionZh());
      row.put("actionEn", t.actionEn());
      items.add(row);
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("items", items);
    m.put("now", wall(now));
    return m;
  }

  /**
   * 看板：今天的 4 个数 + 近 7 天合计 + 近 7 天每天（最早在前，画图用）。金额字符串两位小数，注册数整数。
   * snapshotAt 是算的时刻（服务器时间），和日报页右上角"数据截至"同一个意思。
   */
  public Map<String, Object> dashboard(AdminContext ctx) {
    DailyReports.Recent recent = reports.recent(ctx, DailyReports.MAX_DAYS);
    List<DailyReportRow> rows = recent.rows();
    DailyReportRow today = rows.isEmpty() ? null : rows.get(0);
    BigDecimal dep = BigDecimal.ZERO;
    BigDecimal wd = BigDecimal.ZERO;
    long reg = 0;
    long kyc = 0;
    for (DailyReportRow r : rows) {
      dep = dep.add(new BigDecimal(r.depositTotal()));
      wd = wd.add(new BigDecimal(r.withdrawTotal()));
      reg += r.registrations();
      kyc += r.kycApproved();
    }
    List<Map<String, Object>> cards = new ArrayList<>();
    for (String[] c : CARDS) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("key", c[0]);
      m.put("titleZh", c[1]);
      m.put("titleEn", c[2]);
      switch (c[0]) {
        case "deposit" -> {
          m.put("value", today == null ? "0.00" : today.depositTotal());
          m.put("sum7", money(dep));
        }
        case "withdrawal" -> {
          m.put("value", today == null ? "0.00" : today.withdrawTotal());
          m.put("sum7", money(wd));
        }
        case "netDeposit" -> {
          m.put("value", today == null ? "0.00" : today.netDeposit());
          m.put("sum7", money(dep.subtract(wd)));
        }
        default -> {
          m.put("value", today == null ? "0" : String.valueOf(today.registrations()));
          m.put("sum7", String.valueOf(reg));
          m.put("kyc7", String.valueOf(kyc));
        }
      }
      cards.add(m);
    }
    List<Map<String, Object>> days = new ArrayList<>();
    for (int i = rows.size() - 1; i >= 0; i--) {
      DailyReportRow r = rows.get(i);
      Map<String, Object> d = new LinkedHashMap<>();
      d.put("serverDay", r.serverDay());
      d.put("deposit", r.depositTotal());
      d.put("withdrawal", r.withdrawTotal());
      d.put("netDeposit", r.netDeposit());
      days.add(d);
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("source", "DAILY_REPORT");
    m.put("ready", true);
    m.put("snapshotAt", recent.asOf());
    m.put("cards", cards);
    m.put("days", days);
    return m;
  }

  /**
   * 界面改版 PR2（crm-ui-refresh#7，《改版需求说明-后端展示项》第 1 节）：在 {@link #dashboard(AdminContext)} 原有字段上<b>只加字段</b>：
   * <ul>
   *   <li>{@code span}、{@code range}、{@code prevRange}：今天 / 近 7 天 / 本月，和拿来比的上一段（昨天全天 / 上一个 7 天 / 上月同期，Q2）；</li>
   *   <li>每张卡加 {@code cur}（这一段的数）、{@code prev}（上一段）、{@code changePct}（一位小数，上一段 0 → null）；原来的 value / sum7 不变；</li>
   *   <li>{@code rebate}：今日返佣卡（Q1）同样 cur / prev / changePct，另给 {@code today}；</li>
   *   <li>{@code trend}：近 30 天（含今天，最早在前）每天入金 / 出金 / 净入金 / 首次入金人数，{@code trendSum} 是 30 天合计；</li>
   *   <li>{@code topIb}：本月 Top 5 IB（Q3），名次、IB 客户号、姓名、金额、占 5 人合计的百分比；</li>
   *   <li>{@code approvalMix}：能领的审批单按类型（和审批中心角标同一批），{@code approvalTotal} 是合计。</li>
   * </ul>
   * 数据范围：日报各项、佣金（按 IB 本人这个客户的归属销售）都按 {@code ctx.scope("c.sales_id")}；审批按审批权限和归属（同角标）。
   * 注意：佣金明细页（FY-05）现在看全部、不按销售分，看板按销售分，两处数字对不上（产品记过的坑，遗留里有，这次 FY-05 不动）。
   */
  public Map<String, Object> dashboard(AdminContext ctx, String spanParam) {
    Span span = Span.of(spanParam);
    if (span == null) throw new BizException(400, "BAD_SPAN", "时间段只能是 today、7d、month");
    Map<String, Object> m = dashboard(ctx);
    LocalDate today = ServerTime.serverDay(clock.instant());
    Days cur = DisplayMetrics.current(span, today);
    Days prev = DisplayMetrics.previous(span, today);
    LocalDate trendFrom = today.minusDays(DisplayMetrics.TREND_DAYS - 1L);
    LocalDate from = prev.from().isBefore(trendFrom) ? prev.from() : trendFrom;
    List<DailyReportRow> rows = reports.range(ctx, from, today).rows();
    m.put("span", spanParam == null || spanParam.isBlank() ? "today" : spanParam);
    m.put("range", Map.of("from", cur.from().toString(), "to", cur.to().toString()));
    m.put("prevRange", Map.of("from", prev.from().toString(), "to", prev.to().toString()));
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> cards = (List<Map<String, Object>>) m.get("cards");
    for (Map<String, Object> c : cards) {
      String key = (String) c.get("key");
      BigDecimal a = sum(rows, cur, key);
      BigDecimal b = sum(rows, prev, key);
      boolean count = "registrations".equals(key);
      c.put("cur", count ? a.toBigInteger().toString() : DisplayMetrics.money(a));
      c.put("prev", count ? b.toBigInteger().toString() : DisplayMetrics.money(b));
      c.put("changePct", DisplayMetrics.changePct(a, b));
    }
    List<Map<String, Object>> trend = new ArrayList<>();
    BigDecimal tDep = BigDecimal.ZERO;
    BigDecimal tWd = BigDecimal.ZERO;
    long tFirst = 0;
    for (int i = rows.size() - 1; i >= 0; i--) {
      DailyReportRow r = rows.get(i);
      if (LocalDate.parse(r.serverDay()).isBefore(trendFrom)) continue;
      Map<String, Object> d = new LinkedHashMap<>();
      d.put("serverDay", r.serverDay());
      d.put("deposit", r.depositTotal());
      d.put("withdrawal", r.withdrawTotal());
      d.put("netDeposit", r.netDeposit());
      d.put("firstDeposits", r.firstDeposits());
      trend.add(d);
      tDep = tDep.add(new BigDecimal(r.depositTotal()));
      tWd = tWd.add(new BigDecimal(r.withdrawTotal()));
      tFirst += r.firstDeposits();
    }
    m.put("trend", trend);
    Map<String, Object> tSum = new LinkedHashMap<>();
    tSum.put("deposit", DisplayMetrics.money(tDep));
    tSum.put("withdrawal", DisplayMetrics.money(tWd));
    tSum.put("netDeposit", DisplayMetrics.money(tDep.subtract(tWd)));
    tSum.put("firstDeposits", tFirst);
    m.put("trendSum", tSum);
    if (commissions != null) {
      LocalDate cFrom = prev.from().isBefore(cur.from()) ? prev.from() : cur.from();
      Map<LocalDate, BigDecimal> byDay = commissions.dailyTotals(ctx, cFrom, today);
      BigDecimal a = sumDays(byDay, cur);
      BigDecimal b = sumDays(byDay, prev);
      Map<String, Object> rebate = new LinkedHashMap<>();
      rebate.put("today", DisplayMetrics.money(byDay.getOrDefault(today, BigDecimal.ZERO)));
      rebate.put("cur", DisplayMetrics.money(a));
      rebate.put("prev", DisplayMetrics.money(b));
      rebate.put("changePct", DisplayMetrics.changePct(a, b));
      m.put("rebate", rebate);
      List<CommissionStats.TopIb> top = commissions.topIbs(ctx, today.withDayOfMonth(1), today, DisplayMetrics.TOP_IB_LIMIT);
      BigDecimal topSum = top.stream().map(CommissionStats.TopIb::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
      List<Map<String, Object>> topOut = new ArrayList<>();
      int rank = 0;
      for (CommissionStats.TopIb t : top) {
        Map<String, Object> x = new LinkedHashMap<>();
        x.put("rank", ++rank);
        x.put("ibNo", t.ibNo());
        x.put("name", t.name());
        x.put("amount", DisplayMetrics.money(t.amount()));
        x.put("sharePct", topSum.signum() <= 0 ? null
            : t.amount().multiply(BigDecimal.valueOf(100)).divide(topSum, 1, java.math.RoundingMode.HALF_UP).toPlainString());
        topOut.add(x);
      }
      m.put("topIb", topOut);
    }
    if (approvalMix != null) {
      List<Map<String, Object>> mix = new ArrayList<>();
      long total = 0;
      for (ApprovalMix.Slice sl : approvalMix.claimableByType(ctx)) {
        Map<String, Object> x = new LinkedHashMap<>();
        x.put("type", sl.type());
        x.put("zh", sl.zh());
        x.put("en", sl.en());
        x.put("n", sl.n());
        mix.add(x);
        total += sl.n();
      }
      m.put("approvalMix", mix);
      m.put("approvalTotal", total);
    }
    return m;
  }

  /** 一张卡在一段日子里的合计（日报行是最新在前、每天一行） */
  static BigDecimal sum(List<DailyReportRow> rows, Days days, String key) {
    BigDecimal s = BigDecimal.ZERO;
    for (DailyReportRow r : rows) {
      if (!days.contains(LocalDate.parse(r.serverDay()))) continue;
      s = s.add(switch (key) {
        case "deposit" -> new BigDecimal(r.depositTotal());
        case "withdrawal" -> new BigDecimal(r.withdrawTotal());
        case "netDeposit" -> new BigDecimal(r.netDeposit());
        default -> BigDecimal.valueOf(r.registrations());
      });
    }
    return s;
  }

  private static BigDecimal sumDays(Map<LocalDate, BigDecimal> byDay, Days days) {
    BigDecimal s = BigDecimal.ZERO;
    for (Map.Entry<LocalDate, BigDecimal> e : byDay.entrySet()) if (days.contains(e.getKey())) s = s.add(e.getValue());
    return s;
  }

  private static String money(BigDecimal v) {
    return v.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
  }

  static String wall(LocalDateTime utc) {
    return utc == null ? null : ServerTime.toWall(utc.toInstant(ZoneOffset.UTC)).format(WALL);
  }
}
