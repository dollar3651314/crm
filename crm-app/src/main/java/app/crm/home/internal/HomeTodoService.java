package app.crm.home.internal;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.Perms;
import app.crm.home.api.TodoItem;
import app.crm.home.api.TodoSource;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * 首页：待办（D4-b）。
 *
 * <p>只做"把各来源的待办合起来"，不自己判断权限——每个 {@link TodoSource} 自己按 {@link AdminContext} 过滤，
 * 这样以后加来源不用改这里，也不会出现"首页能看到、点进去 403"。
 *
 * <p>排序：按截止时间升序，没有截止的排最后（同一时刻按来源编号，保证结果稳定、用例可断言）。
 */
@Service
public class HomeTodoService {
  private static final DateTimeFormatter WALL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  private final List<TodoSource> sources;

  HomeTodoService(List<TodoSource> sources) {
    // 顺序固定下来：Spring 注入的顺序不作数，页面和用例都靠它
    List<TodoSource> l = new ArrayList<>(sources);
    l.sort(Comparator.comparing(TodoSource::source));
    this.sources = List.copyOf(l);
  }

  /** 首页待办（按截止排序，超时的由前端按 dueAt &lt; now 标红） */
  public List<TodoItem> todos(AdminContext ctx) {
    List<TodoItem> all = new ArrayList<>();
    for (TodoSource s : sources) all.addAll(s.items(ctx));
    all.sort(Comparator.comparing(HomeTodoService::due).thenComparing(TodoItem::source));
    return List.copyOf(all);
  }

  /** 首页返回体：待办列表 + 服务器现在（前端据此判断"超时"，不用本机时钟） */
  public Map<String, Object> view(AdminContext ctx) {
    Map<String, Object> m = new LinkedHashMap<>();
    List<Map<String, Object>> items = new ArrayList<>();
    for (TodoItem t : todos(ctx)) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("source", t.source());
      row.put("titleZh", t.titleZh());
      row.put("titleEn", t.titleEn());
      row.put("dueAt", t.dueAt());
      row.put("link", t.link());
      row.put("level", t.level());
      items.add(row);
    }
    m.put("items", items);
    m.put("now", app.crm.common.time.ServerTime.toWall(java.time.Instant.now()).format(WALL));
    return m;
  }

  /**
   * 看板（D4-b 只做框架）：只给有 {@link Perms#ZJ_02}（日报查看）的人；数字一律 {@code null}，前端显示"待接入"。
   * 任务书明确"看板只给 ZJ-02、只做框架与接口定义"，所以这里不查任何业务表——别为了填数字去猜字段。
   */
  public Map<String, Object> dashboard(AdminContext ctx) {
    Map<String, Object> m = new LinkedHashMap<>();
    List<Map<String, Object>> cards = new ArrayList<>();
    cards.add(card("dailyReport", "日报", "Daily report"));
    cards.add(card("deposit", "今日入金", "Deposits today"));
    cards.add(card("withdraw", "今日出金", "Withdrawals today"));
    cards.add(card("newCustomers", "今日新客户", "New customers today"));
    m.put("cards", cards);
    m.put("implemented", false);
    m.put("noteZh", "看板只做了框架：数据接口还没接，数字显示“—”");
    m.put("noteEn", "Dashboard skeleton only: data sources are not connected yet");
    return m;
  }

  private static Map<String, Object> card(String key, String zh, String en) {
    Map<String, Object> c = new LinkedHashMap<>();
    c.put("key", key);
    c.put("titleZh", zh);
    c.put("titleEn", en);
    c.put("value", null);
    c.put("state", "NOT_CONNECTED");
    return c;
  }

  private static LocalDateTime due(TodoItem t) {
    if (t.dueAt() == null || t.dueAt().isBlank()) return LocalDateTime.MAX;
    try {
      return LocalDateTime.parse(t.dueAt(), WALL);
    } catch (RuntimeException e) {
      // 来源给了看不懂的时间：当"没有截止"排最后，别让它把首页整个 500
      return LocalDateTime.MAX;
    }
  }

}
