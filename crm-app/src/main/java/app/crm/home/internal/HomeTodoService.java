package app.crm.home.internal;

import app.crm.admin.api.AdminContext;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.home.api.TodoItem;
import app.crm.home.api.TodoSource;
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
 * <p>看板：只给有 ZJ-02（日报查看）的人（控制器上卡）。这一批只有框架——4 张卡的位置和"数字来自日报快照"，数字一律 null，
 * 日报上线后接（第 1 批 D4-b"数据接口只放接口定义和测试"）。不查任何业务表。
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

  HomeTodoService(List<TodoSource> sources, Clock clock) {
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

  /** 看板框架：卡片位置和数据来源说明，数字全是 null（日报还没上线） */
  public Map<String, Object> dashboard() {
    List<Map<String, Object>> cards = new ArrayList<>();
    for (String[] c : CARDS) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("key", c[0]);
      m.put("titleZh", c[1]);
      m.put("titleEn", c[2]);
      m.put("value", null);
      cards.add(m);
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("source", "DAILY_REPORT");
    m.put("ready", false);
    m.put("snapshotAt", null);
    m.put("cards", cards);
    return m;
  }

  static String wall(LocalDateTime utc) {
    return utc == null ? null : ServerTime.toWall(utc.toInstant(ZoneOffset.UTC)).format(WALL);
  }
}
