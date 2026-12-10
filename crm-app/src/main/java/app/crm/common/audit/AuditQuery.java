package app.crm.common.audit;

import app.crm.common.error.BizException;
import app.crm.common.web.DayRange;
import app.crm.common.web.Like;
import app.crm.common.web.Paging;
import app.crm.common.web.Paging.Page;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 审计日志页的查询（后台·审计日志 L12；说明书 33 的 SJ-8，35 的列表规范；第 1 批 D3a）。只读，没有任何改、删。
 *
 * <p><b>数据范围</b>（SJ-8、AC-33-03；Amos 12-10 定 Q6：只按类别，不看角色的数据范围）：超管看全部；别的有 XT-08 的人只看"资金"类——
 * 这个条件在这里强制加在每一条查询（列表、统计卡、筛选项）上，和调用方传什么筛选无关：筛别的类别只会是空结果。
 * 读 audit_log 的通用查询只许写在这个类里（机器检查 {@code AuditScopeTest}；别处只许按"对象类型 = 常量 且 对象号 = ?"读某一个对象的记录）。
 *
 * <p>筛选：类别、经办人、对象（类型 + 编号）、动作、是否高危、时间（快捷 全部 / 今天 / 近 7 天 / 近 30 天，默认近 30 天；"全部"是最近 12 个月；
 * 自定义最长 12 个月，见 {@link DayRange}）、关键字（至少 2 个字，搜经办人、对象号、动作、原因、改前改后）。
 *
 * <p>对象显示名（PR #18 产品审查 🔴1）：每行加 {@code objectName}（员工名字、APR- 单号……），由各模块登记的 {@link AuditObjectNames} 按对象类型
 * 分组批量查（一页最多 50 行，每种类型一条 IN 查询，不按行逐条查）；数据范围由实现按 {@code superAdmin} 判断，查不到是 null。
 * 排序：按时间，同一时刻按 id（LB-4）。分页 + 快照号见 {@link Paging}。统计卡：记录、今天、高危操作、看证件（SJ-8）。查询超时 {@link #TIMEOUT_SECONDS} 秒。
 */
@Component
public class AuditQuery {
  /** 不是超管时只能看的类别（SJ-8） */
  public static final String FUNDS = "资金";
  /** 统计卡"看证件"数的类别（SJ-2） */
  public static final String ID_VIEW = "证件查看";
  /** SJ-2 的类别（筛选项先列这些，再补库里出现过的别的类别） */
  public static final List<String> CATEGORIES = List.of("账号与权限", "客户资料", ID_VIEW, "审批", FUNDS, "返佣", "IB 结构", "销售", "风控", "系统");
  public static final int TIMEOUT_SECONDS = 5;
  /** 筛选项最多列多少个经办人、动作 */
  public static final int OPTIONS_MAX = 200;
  private static final Pattern ACTOR = Pattern.compile("(STAFF|SYSTEM|SERVER_CMD|TEST_ADMIN|CUSTOMER)(?::(\\d{1,19}))?");

  /** 谁在查：超管看全部，别人只看资金类 */
  public record Viewer(boolean superAdmin) {}

  /** 筛选参数（都可空）：actor 写 "STAFF:12" / "SYSTEM"；highRisk 写 "true" / "false"；sort 写 "asc" / "desc" */
  public record Filter(String category, String actor, String objectType, String objectId, String action, String highRisk, String span, String from,
      String to, String q, String sort) {}

  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final Map<String, AuditObjectNames> names = new LinkedHashMap<>();

  public AuditQuery(JdbcTemplate jdbc, Clock clock, List<AuditObjectNames> names) {
    this.jdbc = new JdbcTemplate(jdbc.getDataSource());
    this.jdbc.setQueryTimeout(TIMEOUT_SECONDS);
    this.clock = clock;
    for (AuditObjectNames n : names) {
      if (this.names.put(n.objectType(), n) != null) throw new IllegalStateException("对象类型 " + n.objectType() + " 登记了两个显示名");
    }
  }

  /** WHERE 子句（第一个条件永远是数据范围）和参数 */
  private record Where(String sql, List<Object> args) {}

  private static Where where(Viewer v, Filter f, DayRange r, Long asOf) {
    List<Object> args = new ArrayList<>();
    // 数据范围放在最前面、和筛选无关（SJ-8）
    StringBuilder w = new StringBuilder(v.superAdmin() ? " WHERE 1 = 1" : " WHERE a.category = '" + FUNDS + "'");
    w.append(" AND a.at_utc >= ? AND a.at_utc < ?");
    args.add(Timestamp.valueOf(r.startUtc()));
    args.add(Timestamp.valueOf(r.endUtc()));
    if (asOf != null) {
      w.append(" AND a.id <= ?");
      args.add(asOf);
    }
    if (blank(f.category()) == null) {
      // 不筛类别
    } else {
      w.append(" AND a.category = ?");
      args.add(f.category().strip());
    }
    if (blank(f.actor()) != null) {
      var m = ACTOR.matcher(f.actor().strip());
      if (!m.matches()) throw new BizException(400, "BAD_FILTER", "经办人筛选不合法");
      w.append(" AND a.actor_type = ?");
      args.add(m.group(1));
      if (m.group(2) != null) {
        w.append(" AND a.actor_id = ?");
        args.add(Long.parseLong(m.group(2)));
      } else {
        w.append(" AND a.actor_id IS NULL");
      }
    }
    if (blank(f.objectType()) != null) {
      w.append(" AND a.object_type = ?");
      args.add(f.objectType().strip());
      if (blank(f.objectId()) != null) {
        w.append(" AND a.object_id = ?");
        args.add(f.objectId().strip());
      }
    } else if (blank(f.objectId()) != null) {
      throw new BizException(400, "BAD_FILTER", "按对象编号筛要先选对象类型");
    }
    if (blank(f.action()) != null) {
      w.append(" AND a.action = ?");
      args.add(f.action().strip());
    }
    if (blank(f.highRisk()) != null) {
      if (!f.highRisk().equals("true") && !f.highRisk().equals("false")) throw new BizException(400, "BAD_FILTER", "高危筛选只能是 true 或 false");
      w.append(" AND a.high_risk = ?");
      args.add(f.highRisk().equals("true"));
    }
    String like = Like.contains(f.q(), 2);
    if (like != null) {
      String e = Like.ESCAPE;
      w.append(" AND (a.actor_name LIKE ?" + e + " OR a.object_id LIKE ?" + e + " OR a.action LIKE ?" + e + " OR a.reason LIKE ?" + e
          + " OR CAST(a.before_json AS CHAR CHARACTER SET utf8mb4) LIKE ?" + e + " OR CAST(a.after_json AS CHAR CHARACTER SET utf8mb4) LIKE ?" + e + ")");
      for (int i = 0; i < 6; i++) args.add(like);
    }
    return new Where(w.toString(), args);
  }

  private static String blank(String s) {
    return s == null || s.isBlank() ? null : s;
  }

  public Page<Map<String, Object>> list(Viewer v, Filter f, Paging p) {
    boolean asc = sortAsc(f.sort());
    DayRange r = DayRange.of(f.span(), f.from(), f.to(), clock);
    long asOf = p.asOf() != null ? p.asOf() : maxId();
    Where w = where(v, f, r, asOf);
    List<Object> statArgs = new ArrayList<>();
    statArgs.add(Timestamp.valueOf(DayRange.todayStartUtc(clock)));
    statArgs.add(ID_VIEW);
    statArgs.addAll(w.args());
    Map<String, Object> stats = jdbc.queryForObject("SELECT COUNT(*) AS total, COALESCE(SUM(a.at_utc >= ?), 0) AS today, COALESCE(SUM(a.high_risk), 0) AS hr,"
        + " COALESCE(SUM(a.category = ?), 0) AS idv FROM audit_log a" + w.sql(), (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("records", rs.getLong("total"));
          m.put("today", rs.getLong("today"));
          m.put("highRisk", rs.getLong("hr"));
          m.put("idViews", rs.getLong("idv"));
          return m;
        }, statArgs.toArray());
    stats.put("from", r.from().toString());
    stats.put("to", r.to().toString());
    List<Object> args = new ArrayList<>(w.args());
    args.add(p.size());
    args.add(p.offset());
    String dir = asc ? "ASC" : "DESC";
    List<Map<String, Object>> items = jdbc.query("SELECT a.id, a.actor_type, a.actor_id, a.actor_name, a.at_utc, a.category, a.object_type, a.object_id,"
        + " a.action, a.before_json, a.after_json, a.extra_json, a.ip, a.reason, a.high_risk FROM audit_log a" + w.sql() + " ORDER BY a.at_utc " + dir
        + ", a.id " + dir + " LIMIT ? OFFSET ?", (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong("id"));
          m.put("at", wall(rs.getTimestamp("at_utc").toLocalDateTime()));
          m.put("actorType", rs.getString("actor_type"));
          m.put("actorId", rs.getObject("actor_id") == null ? null : rs.getLong("actor_id"));
          m.put("actorName", rs.getString("actor_name"));
          m.put("category", rs.getString("category"));
          m.put("objectType", rs.getString("object_type"));
          m.put("objectId", rs.getString("object_id"));
          m.put("action", rs.getString("action"));
          m.put("before", rs.getString("before_json"));
          m.put("after", rs.getString("after_json"));
          m.put("extra", rs.getString("extra_json"));
          m.put("ip", rs.getString("ip"));
          m.put("reason", rs.getString("reason"));
          m.put("highRisk", rs.getBoolean("high_risk"));
          return m;
        }, args.toArray());
    addObjectNames(items, v);
    return new Page<>(items, (long) stats.get("records"), p.page(), p.size(), asOf, stats);
  }

  /** 每行加 objectName：按对象类型分组，每种类型批量查一次 */
  private void addObjectNames(List<Map<String, Object>> items, Viewer v) {
    Map<String, java.util.Set<String>> byType = new LinkedHashMap<>();
    for (Map<String, Object> m : items) {
      Object t = m.get("objectType");
      Object id = m.get("objectId");
      if (t != null && id != null && names.containsKey(t)) byType.computeIfAbsent((String) t, k -> new java.util.LinkedHashSet<>()).add((String) id);
    }
    Map<String, Map<String, String>> found = new LinkedHashMap<>();
    byType.forEach((t, ids) -> found.put(t, names.get(t).names(ids, v.superAdmin())));
    for (Map<String, Object> m : items) {
      Map<String, String> n = found.get(m.get("objectType"));
      m.put("objectName", n == null ? null : n.get(m.get("objectId")));
    }
  }

  /** 筛选项：类别（不是超管只有"资金"）、这段时间里出现过的经办人和动作（同样受数据范围限制，各最多 {@link #OPTIONS_MAX} 个） */
  public Map<String, Object> options(Viewer v, String span, String from, String to) {
    DayRange r = DayRange.of(span, from, to, clock);
    Where w = where(v, new Filter(null, null, null, null, null, null, null, null, null, null, null), r, null);
    List<String> cats = new ArrayList<>(v.superAdmin() ? CATEGORIES : List.of(FUNDS));
    if (v.superAdmin()) {
      for (String c : jdbc.queryForList("SELECT DISTINCT a.category FROM audit_log a" + w.sql(), String.class, w.args().toArray())) {
        if (!cats.contains(c)) cats.add(c);
      }
    }
    List<Object> args = new ArrayList<>(w.args());
    args.add(OPTIONS_MAX);
    List<Map<String, Object>> actors = jdbc.query("SELECT a.actor_type, a.actor_id, MAX(a.actor_name) AS name FROM audit_log a" + w.sql()
        + " GROUP BY a.actor_type, a.actor_id ORDER BY MAX(a.id) DESC LIMIT ?", (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          Long id = rs.getObject("actor_id") == null ? null : rs.getLong("actor_id");
          m.put("value", rs.getString("actor_type") + (id == null ? "" : ":" + id));
          m.put("type", rs.getString("actor_type"));
          m.put("name", rs.getString("name"));
          return m;
        }, args.toArray());
    List<String> actions = jdbc.queryForList("SELECT a.action FROM audit_log a" + w.sql() + " GROUP BY a.action ORDER BY COUNT(*) DESC LIMIT ?", String.class,
        args.toArray());
    return Map.of("categories", cats, "actors", actors, "actions", actions);
  }

  private long maxId() {
    Long m = jdbc.queryForObject("SELECT MAX(id) FROM audit_log", Long.class);
    return m == null ? 0 : m;
  }

  static boolean sortAsc(String sort) {
    if (sort == null || sort.isBlank() || "desc".equals(sort)) return false;
    if ("asc".equals(sort)) return true;
    throw new BizException(400, "BAD_SORT", "排序只能是 asc 或 desc");
  }

  static String wall(LocalDateTime utc) {
    return app.crm.common.time.ServerTime.toWall(utc.toInstant(java.time.ZoneOffset.UTC)).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
  }
}
