package app.crm.home.internal;

import app.crm.admin.api.AdminContext;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.home.api.TodoItem;
import app.crm.home.api.TodoSource;
import app.crm.recon.api.DailyReportRow;
import app.crm.recon.api.DailyReports;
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

  HomeTodoService(List<TodoSource> sources, Clock clock, DailyReports reports) {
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

  private static String money(BigDecimal v) {
    return v.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
  }

  static String wall(LocalDateTime utc) {
    return utc == null ? null : ServerTime.toWall(utc.toInstant(ZoneOffset.UTC)).format(WALL);
  }
}
