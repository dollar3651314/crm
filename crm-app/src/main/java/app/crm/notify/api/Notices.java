package app.crm.notify.api;

import app.crm.admin.api.StaffDirectory;
import app.crm.common.error.BizException;
import app.crm.common.web.DayRange;
import app.crm.common.web.Like;
import app.crm.common.web.Paging;
import app.crm.common.web.Paging.Page;
import app.crm.notify.internal.NoticeRepo;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * 通知中心（员工站内信；说明书 32 的 TZ-1、TZ-8、TZ-9，流程 20 的 L23，原型 notices 页；第 1 批 D3a）。
 * 只看自己的（别人的一律 404，和"没有这条"一样）；只增不删：已读另记一行（notice_read），不改站内信本身。
 * 列表按 35 的列表规范：分页 10 / 20 / 50（游标翻页，PR #18 测试审查 🟡2）、类型和已读筛选、关键字、统计卡 未读 / 今天 / 全部（按筛选后全部结果算）。
 * 角标是全部未读（不限时间）。
 *
 * <p><b>时间默认"全部"（LB-2 例外，PR #18 产品审查 🟡6，主会话 12-10 定）</b>：LB-2 的列表默认近 30 天，通知中心不这样——默认不限时间，
 * 和铃铛（全部未读）、"全部标已读"（全部未读）同一口径，免得铃铛说 3 条未读、列表里只看到 1 条。快捷选项 今天 / 近 7 天 / 近 30 天、
 * 自定义（最长 12 个月）照常（{@link DayRange#ofAllowingAll}）。
 *
 * <p>关键字（🟡5）：只搜单号、类型中英文名、驳回原因（站内信参数里的 no、typeZh、typeEn、reason），至少 {@link #Q_MIN} 个字；不搜参数 JSON 原文
 * （原来搜 "type" 全命中、搜"驳回"搜不到）。
 */
@Service
public class Notices {
  /** 原型的 7 类 */
  public static final Set<String> TYPES = Set.of("APPROVAL", "CUSTOMER", "FUNDS", "REBATE", "MT5", "SYSTEM", "SECURITY");

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final NoticeRepo repo;
  private final StaffDirectory staff;
  private final Clock clock;

  public Notices(NoticeRepo repo, StaffDirectory staff, Clock clock) {
    this.repo = repo;
    this.staff = staff;
    this.clock = clock;
  }

  /**
   * 给员工写一条站内信（staff_notice；第 3 批 B3-3 登记：别的模块只经这里写，照 {@code Customers.addNotice} 的写法，不跨模块直接写表）。
   * 不在职的员工不写（TZ-7），返回 false；同一个 {@code sourceKey} 已经有了（同一事件同一人已经发过：重放、补发）也返回 false，不算错，
   * 唯一键冲突只回滚这一条语句，调用方的事务照常继续。
   *
   * @param type 类型，{@link #TYPES} 之一（入金到账用 FUNDS）
   * @param eventCode 说明书 32 的事件号（例如 E-11），最多 8 字
   * @param params 文案参数（前端按语言拼文案，不放 HTML），存成 JSON
   * @param objectType 点开跳到哪（例如 fund_tx），可为 null
   * @param sourceKey 同一事件同一人只一条的键（例如 E-11_FTD:sales:5:DEP-…），最多 96 字
   */
  public boolean add(long staffId, String type, String eventCode, Map<String, Object> params, String objectType, String objectId, String sourceKey) {
    if (!TYPES.contains(type)) throw new IllegalArgumentException("没有这种通知类型：" + type);
    if (eventCode == null || eventCode.isBlank() || eventCode.length() > 8) throw new IllegalArgumentException("事件号不能为空、最多 8 字");
    if (sourceKey == null || sourceKey.isBlank() || sourceKey.length() > 96) throw new IllegalArgumentException("sourceKey 不能为空、最多 96 字");
    if (!staff.active(staffId)) return false;
    return repo.insert(staffId, type, eventCode, JSON.writeValueAsString(params == null ? Map.of() : params), objectType, objectId, sourceKey,
        LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
  }

  /** 关键字最少几个字 */
  public static final int Q_MIN = 2;

  /** 列表参数：都可空；read 是 "read" / "unread"；sort 是 "asc" / "desc"（按时间）；span 是快捷时间 all / today / 7d / 30d（见 {@link DayRange}） */
  public record Query(String type, String read, String q, String span, String from, String to, String sort) {}

  public Page<Map<String, Object>> list(long staffId, Query q, Paging p) {
    if (q.type() != null && !q.type().isBlank() && !TYPES.contains(q.type())) throw new BizException(400, "BAD_FILTER", "没有这种通知类型");
    Boolean read = q.read() == null || q.read().isBlank() ? null : switch (q.read()) {
      case "read" -> true;
      case "unread" -> false;
      default -> throw new BizException(400, "BAD_FILTER", "已读筛选只能是 read 或 unread");
    };
    boolean asc = sortAsc(q.sort());
    // 默认"全部"（LB-2 例外，见类注释）
    DayRange r = DayRange.ofAllowingAll(q.span(), q.from(), q.to(), clock);
    NoticeRepo.Filter f = new NoticeRepo.Filter(q.type() == null || q.type().isBlank() ? null : q.type(), read, Like.contains(q.q(), Q_MIN), r.startUtc(),
        r.endUtc());
    Map<String, Object> stats = repo.stats(staffId, f, DayRange.todayStartUtc(clock));
    List<NoticeRepo.Row> rows = repo.page(staffId, f, asc, p);
    String next = null;
    if (rows.size() > p.size()) {
      rows = rows.subList(0, p.size());
      NoticeRepo.Row last = rows.get(p.size() - 1);
      next = new Paging.Cursor(last.createdAt(), last.id()).encode();
    }
    List<Map<String, Object>> items = rows.stream().map(Notices::row).toList();
    Map<String, Object> s = new LinkedHashMap<>(stats);
    s.put("from", r.from() == null ? null : r.from().toString());
    s.put("to", r.to().toString());
    return new Page<>(items, (long) stats.get("all"), p.size(), next, s);
  }

  static boolean sortAsc(String sort) {
    if (sort == null || sort.isBlank() || "desc".equals(sort)) return false;
    if ("asc".equals(sort)) return true;
    throw new BizException(400, "BAD_SORT", "排序只能是 asc 或 desc");
  }

  private static Map<String, Object> row(NoticeRepo.Row n) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("id", n.id());
    m.put("type", n.type());
    m.put("event", n.eventCode());
    m.put("params", n.paramsJson());
    m.put("objectType", n.objectType());
    m.put("objectId", n.objectId());
    m.put("at", wall(n.createdAt()));
    m.put("read", n.readAt() != null);
    return m;
  }

  /** 服务器时间到秒（LB-12） */
  public static String wall(LocalDateTime utc) {
    return app.crm.common.time.ServerTime.toWall(utc.toInstant(ZoneOffset.UTC)).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
  }

  public long unread(long staffId) {
    return repo.unread(staffId);
  }

  /**
   * 标一条已读：不是自己的、没有这条都 404；已读过再标照样成功。不开事务（一条插入，自动提交）：同一条被同时标两次时，
   * 两个插入都等第三方的同一个主键，放开后 InnoDB 会挑一个当死锁回滚——那个重试一次就是"已读过"（K4）。
   */
  public void markRead(long staffId, long id) {
    Long to = repo.recipientOf(id);
    if (to == null || to != staffId) throw new BizException(404, "NOT_FOUND", "没有这条通知");
    retry(() -> repo.markRead(staffId, id, now()));
  }

  /**
   * 全部标已读：点的这一刻已经提交的未读都标上（一致性读取 id 再插入，不等锁）；同时正在写进来的新通知保持未读（K3）。返回标了几条。
   * 不开大事务：每 200 条一批自动提交，和单条标已读撞上死锁的那一批重试（已读是幂等的，标了一半也不会错）。
   */
  public int readAll(long staffId) {
    return retry(() -> repo.markAll(staffId, repo.unreadIds(staffId), now()));
  }

  /** 死锁、锁等待超时（都是"重试就好"的）最多试 3 次 */
  static <T> T retry(java.util.function.Supplier<T> f) {
    for (int k = 1; ; k++) {
      try {
        return f.get();
      } catch (org.springframework.dao.PessimisticLockingFailureException e) {
        if (k >= 3) throw e;
      }
    }
  }

  private LocalDateTime now() {
    return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
  }
}
