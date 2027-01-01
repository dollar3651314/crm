package app.crm.mtsync.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.NoDataScope;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.common.web.ClientIp;
import app.crm.common.web.Paging;
import app.crm.mtsync.api.MtSync;
import app.crm.mtsync.internal.MtBaselineService;
import app.crm.mtsync.internal.MtSyncService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 后台 MT5（B2-2）：概览、组 / 品种、账号、变更记录、立即同步、提醒处理。
 * <p>立即同步要 MT-02，处理提醒要 MT-03，其余只读 MT-01。同步失败也返回 200 + FAILED（后台看得到一句话原因），
 * 只有网关完全没配才 503（和客户端一致）。
 */
@RestController
@RequestMapping("/api/admin/mt")
public class AdminMtController {
  private final MtSync sync;
  private final MtSyncService service;
  private final JdbcTemplate jdbc;
  private final Audit audit;
  private final Clock clock;
  private final MtBaselineService baselines;

  public AdminMtController(MtSync sync, MtSyncService service, JdbcTemplate jdbc, Audit audit, Clock clock, MtBaselineService baselines) {
    this.baselines = baselines;
    this.sync = sync;
    this.service = service;
    this.jdbc = jdbc;
    this.audit = audit;
    this.clock = clock;
  }

  /** 概览：一个对象（几项计数 + 最近一次同步），不是列表，不分页（M4 的 NOT_LIST；后台 MT5 页面第 2 批去掉了原来没用的 size / after） */
  @GetMapping("/overview")
  @RequiresPermission("MT-01")
  public Map<String, Object> overview() {
    return service.overview();
  }

  @PostMapping("/sync")
  @RequiresPermission("MT-02")
  public Map<String, Object> syncNow(HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    MtSync.Run r = service.syncAsync(ctx.staffId());
    audit.write(new Entry(Actor.staff(ctx.staffId(), ctx.name()), "风控", "mt_sync_run", String.valueOf(r.id()), "立即同步",
        Map.of(), Map.of("result", r.result(), "accounts", r.accounts(), "changes", r.changes()),
        Map.of("trigger", "MANUAL"), ClientIp.of(req), null, false));
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("run", r.id());
    m.put("result", r.result());
    m.put("accounts", r.accounts());
    m.put("groups", r.groups());
    m.put("symbols", r.symbols());
    m.put("changes", r.changes());
    m.put("error", r.error());
    if ("FAILED".equals(r.result())) m.put("message", "同步已在后台开始");
    return m;
  }

  @NoDataScope("MT5 组目录：平台级配置，不按客户数据范围")
  @GetMapping("/groups")
  @RequiresPermission("MT-01")
  public Paging.Page<Map<String, Object>> groups(@RequestParam(required = false) Integer size, @RequestParam(required = false) String after) {
    int sz = pageSize(size);
    String from = after == null || after.isBlank() ? null : after;
    List<Object> args = new java.util.ArrayList<>();
    if (from != null) args.add(from);
    args.add(sz + 1);
    // #46 偏离第 5 条（原型的用户组列表）：加"账号数"（镜像里这个组的账号）和"返佣"——返佣方案第 5 批才有，现在没有数据源，一律"未配"（rebate = NONE）
    List<Map<String, Object>> rows = jdbc.query("SELECT g.name, g.currency, g.margin_mode, g.leverage_default, g.synced_at,"
        + " (SELECT COUNT(*) FROM mt_account a WHERE a.group_name = g.name) FROM mt_group g"
        + (from == null ? "" : " WHERE g.name > ?") + " ORDER BY g.name LIMIT ?", (rs, i) -> {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("name", rs.getString(1));
      m.put("currency", rs.getString(2));
      m.put("marginMode", rs.getString(3));
      m.put("leverageDefault", (Integer) rs.getObject(4));
      m.put("syncedAt", rs.getTimestamp(5).toLocalDateTime());
      m.put("accounts", rs.getLong(6));
      m.put("rebate", "NONE");
      return m;
    }, args.toArray());
    return byName(rows, sz, "name", count("SELECT COUNT(*) FROM mt_group"));
  }

  @NoDataScope("MT5 品种目录：平台级配置，不按客户数据范围")
  @GetMapping("/symbols")
  @RequiresPermission("MT-01")
  public Paging.Page<Map<String, Object>> symbols(@RequestParam(required = false) Integer size, @RequestParam(required = false) String after) {
    int sz = pageSize(size);
    String from = after == null || after.isBlank() ? null : after;
    List<Object> args = new java.util.ArrayList<>();
    if (from != null) args.add(from);
    args.add(sz + 1);
    // crm-proto-gap-2 H16（原型 mt5 › 产品）：加合约大小列；"新增" = 近 30 天第一次同步进来的，"有变化" = 近 30 天同步发现说明 / 路径 / 小数位 / 合约大小变过的
    LocalDateTime since = ClockConfig.utc(clock).minusDays(RECENT_DAYS);
    List<Object> rowArgs = new java.util.ArrayList<>();
    rowArgs.add(since);
    rowArgs.add(since);
    rowArgs.addAll(args);
    List<Map<String, Object>> rows = jdbc.query("SELECT symbol, description, path, digits, contract_size, first_seen_at >= ? AS is_new, changed_at >= ? AS changed"
        + " FROM mt_symbol" + (from == null ? "" : " WHERE symbol > ?") + " ORDER BY symbol LIMIT ?", (rs, i) -> {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("symbol", rs.getString(1));
      m.put("description", rs.getString(2));
      m.put("path", rs.getString(3));
      m.put("digits", (Integer) rs.getObject(4));
      java.math.BigDecimal cs = rs.getBigDecimal(5);
      m.put("contractSize", cs == null ? null : cs.stripTrailingZeros().toPlainString());
      m.put("isNew", rs.getBoolean(6));
      m.put("changed", rs.getBoolean(7));
      return m;
    }, rowArgs.toArray());
    Map<String, Object> agg = jdbc.queryForMap("SELECT COUNT(*) AS total, COALESCE(SUM(first_seen_at >= ?), 0) AS fresh, COALESCE(SUM(changed_at >= ?), 0) AS changed"
        + " FROM mt_symbol", since, since);
    long total = ((Number) agg.get("total")).longValue();
    Paging.Page<Map<String, Object>> page = byName(rows, sz, "symbol", total);
    Map<String, Object> stats = new LinkedHashMap<>();
    stats.put("total", total);
    stats.put("fresh", ((Number) agg.get("fresh")).longValue());
    stats.put("changed", ((Number) agg.get("changed")).longValue());
    stats.put("recentDays", RECENT_DAYS);
    return new Paging.Page<>(page.items(), page.total(), page.size(), page.next(), stats);
  }

  /** H16：产品"新增 / 有变化"看最近几天 */
  static final int RECENT_DAYS = 30;

  /**
   * 产品组（#46 偏离第 4 条，原型的"产品组"标签）：产品组 = 品种所在的最末一级路径，直接来自 MT5（FL-Q14），crm 不建。
   * 按产品组名翻页（游标 = 上一页最后一个组名）；每组列产品数和产品代码。
   */
  @NoDataScope("MT5 产品组：平台级配置，不按客户数据范围")
  @GetMapping("/symbol-groups")
  @RequiresPermission("MT-01")
  public Paging.Page<Map<String, Object>> symbolGroups(@RequestParam(required = false) Integer size, @RequestParam(required = false) String after) {
    int sz = pageSize(size);
    java.util.TreeMap<String, List<String>> groups = new java.util.TreeMap<>();
    jdbc.query("SELECT symbol, path FROM mt_symbol ORDER BY symbol", rs -> {
      String path = rs.getString(2) == null ? "" : rs.getString(2);
      String g = path.contains("\\") ? path.substring(path.lastIndexOf('\\') + 1) : path;
      groups.computeIfAbsent(g.isEmpty() ? "—" : g, k -> new ArrayList<>()).add(rs.getString(1));
    });
    java.util.SortedMap<String, List<String>> rest = after == null || after.isBlank() ? groups : groups.tailMap(after, false);
    List<Map<String, Object>> rows = new ArrayList<>();
    for (Map.Entry<String, List<String>> e : rest.entrySet()) {
      if (rows.size() > sz) break;
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("name", e.getKey());
      m.put("symbols", e.getValue().size());
      m.put("list", e.getValue().size() > 50 ? e.getValue().subList(0, 50) : e.getValue());
      rows.add(m);
    }
    return byName(rows, sz, "name", groups.size());
  }

  @NoDataScope("MT5 账号快照：按登录号/组查，属平台运维，不对应某个员工名下")
  @GetMapping("/accounts")
  @RequiresPermission("MT-01")
  public Paging.Page<Map<String, Object>> accounts(@RequestParam(required = false) String login, @RequestParam(required = false) String group,
      @RequestParam(required = false) String keyword, @RequestParam(required = false) Integer size, @RequestParam(required = false) String after) {
    int sz = pageSize(size);
    Long cursor = null;
    if (after != null && !after.isBlank()) {
      try {
        cursor = Long.parseLong(after.strip());
      } catch (NumberFormatException e) {
        throw new BizException(400, "BAD_PAGE", "翻页位置不合法");
      }
    }
    StringBuilder where = new StringBuilder(" FROM mt_account a LEFT JOIN customer c ON c.id = a.customer_id WHERE 1=1");
    List<Object> args = new ArrayList<>();
    if (login != null && !login.isBlank()) {
      try {
        long l = Long.parseLong(login.strip());
        where.append(" AND a.login = ?");
        args.add(l);
      } catch (NumberFormatException e) {
        throw new BizException(400, "LOGIN_INVALID", "登录号只能是数字");
      }
    }
    if (group != null && !group.isBlank()) {
      where.append(" AND a.group_name = ?");
      args.add(group);
    }
    if (keyword != null && !keyword.isBlank()) {
      String e = app.crm.common.web.Like.ESCAPE;
      where.append(" AND (c.customer_no LIKE ?" + e + " OR c.name LIKE ?" + e + " OR CAST(a.login AS CHAR) LIKE ?" + e + ")");
      // % _ 按字面找（crm-accept-fix#1 🟢1）
      String like = "%" + app.crm.common.web.Like.escape(keyword.strip()) + "%";
      args.add(like);
      args.add(like);
      args.add(like);
    }
    long total = count("SELECT COUNT(*)" + where, args.toArray());
    if (cursor != null) {
      where.append(" AND a.login < ?");
      args.add(cursor);
    }
    args.add(sz + 1);
    List<Map<String, Object>> rows = jdbc.query("SELECT a.login, a.customer_id, a.group_name, a.leverage, a.balance, a.credit, a.status, a.opened_at,"
        + " c.customer_no, c.name, a.account_type_code, a.missing_since" + where + " ORDER BY a.login DESC LIMIT ?", (rs, i) -> {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("login", rs.getLong(1));
      m.put("customerId", rs.getObject(2));
      m.put("customerNo", rs.getString(9));
      m.put("customerName", rs.getString(10));
      m.put("group", rs.getString(3));
      m.put("typeCode", rs.getString(11));
      m.put("leverage", (Integer) rs.getObject(4));
      // crm-mt5-sync-guard#1：同步时在 MT5 找不到 → 余额、信用不给旧快照，unsynced = true（页面显示"未同步 / 取不到"），missingSince = 从什么时候起
      java.sql.Timestamp gone = rs.getTimestamp(12);
      m.put("balance", gone == null ? rs.getBigDecimal(5) : null);
      m.put("credit", gone == null ? rs.getBigDecimal(6) : null);
      m.put("unsynced", gone != null);
      m.put("missingSince", gone == null ? null : gone.toLocalDateTime());
      m.put("status", rs.getString(7));
      m.put("openedAt", rs.getTimestamp(8) == null ? null : rs.getTimestamp(8).toLocalDateTime());
      return m;
    }, args.toArray());
    boolean more = rows.size() > sz;
    List<Map<String, Object>> items = more ? rows.subList(0, sz) : rows;
    String next = more && !items.isEmpty() ? String.valueOf(items.get(items.size() - 1).get("login")) : null;
    return new Paging.Page<>(items, total, sz, next, Map.of());
  }

  @NoDataScope("MT5 变更流：平台运维排障用，不按客户数据范围")
  @GetMapping("/changes")
  @RequiresPermission("MT-01")
  public Paging.Page<Map<String, Object>> changes(@RequestParam(required = false) String source, @RequestParam(required = false) String severity,
      @RequestParam(required = false) Long login, @RequestParam(required = false) String span, @RequestParam(required = false) String from,
      @RequestParam(required = false) String to, @RequestParam(required = false) Integer size, @RequestParam(required = false) String after) {
    Paging p = Paging.of(size, after);
    // 第 6 批 B6-9f LB-2（AC-35-06 L10）：按发现时间；"前端显式发"，不带时间参数不筛
    app.crm.common.web.DayRange range = app.crm.common.web.DayRange.ofOptional(span, from, to, clock);
    List<Map<String, Object>> rows = service.changes(source, severity, login, range, p, p.fetch());
    Paging.Page<Map<String, Object>> page = pageOf(rows, p.size(), service.countChanges(source, severity, login, range), "at");
    return new Paging.Page<>(page.items(), page.total(), page.size(), page.next(), app.crm.common.web.DayRange.withRange(page.stats(), range));
  }

  @NoDataScope("MT5 提醒队列：平台运维用，不按客户数据范围")
  @GetMapping("/alerts")
  @RequiresPermission("MT-01")
  public Paging.Page<Map<String, Object>> alerts(@RequestParam(required = false) String status, @RequestParam(required = false) String level,
      @RequestParam(required = false) String q, @RequestParam(required = false) String span, @RequestParam(required = false) String from,
      @RequestParam(required = false) String to, @RequestParam(required = false) Integer size, @RequestParam(required = false) String after) {
    String st = status == null || status.isBlank() ? "OPEN" : status.strip().toUpperCase();
    if (!"OPEN".equals(st) && !"ACK".equals(st)) throw new BizException(400, "BAD_STATUS", "状态只能是待处理或已处理");
    // #46 偏离第 6 条（原型的提醒列表）：按级别筛、搜提醒内容；"已处理"里含"确认无需处理"（IGNORED）
    String lv = level == null || level.isBlank() ? null : level.strip().toUpperCase();
    if (lv != null && !"HIGH".equals(lv) && !"MEDIUM".equals(lv)) throw new BizException(400, "BAD_LEVEL", "级别只能是高级或中级");
    String like = app.crm.common.web.Like.contains(q, 1);
    String where = ("OPEN".equals(st) ? " WHERE a.status = 'OPEN'" : " WHERE a.status IN ('ACK','IGNORED')") + (lv == null ? "" : " AND a.level = ?")
        + (like == null ? "" : " AND (a.title_zh LIKE ?" + app.crm.common.web.Like.ESCAPE + " OR a.title_en LIKE ?" + app.crm.common.web.Like.ESCAPE
            + " OR a.body_zh LIKE ?" + app.crm.common.web.Like.ESCAPE + " OR a.body_en LIKE ?" + app.crm.common.web.Like.ESCAPE + ")");
    List<Object> filter = new ArrayList<>();
    if (lv != null) filter.add(lv);
    if (like != null) for (int i = 0; i < 4; i++) filter.add(like);
    // 第 6 批 B6-9f LB-2（AC-35-06 L9 提醒）：按发现时间；"前端显式发"，不带时间参数不筛；"高级"统计卡同一个时间段。
    // EXPLAIN（测试库实测，status = OPEN + 近 30 天）：走 idx_mt_alert_status (status, created_at)，range + Backward index scan，不 filesort
    // #135 审查 🔴1：待处理的"全部"真不限时间（和审批中心"我的待办·全部"同一写法）——首页待办、角标一直算所有待处理提醒，
    // 只查 12 个月的话，更早的待处理提醒列表里永远看不到；已处理的"全部"仍是最近 12 个月
    boolean open = "OPEN".equals(st);
    app.crm.common.web.DayRange range = open && span != null && "all".equalsIgnoreCase(span.strip())
        ? app.crm.common.web.DayRange.ofAllowingAll(span, from, to, clock)
        : app.crm.common.web.DayRange.ofOptional(span, from, to, clock);
    // "超 24 小时"统计卡不跟时间段走（超时没处理的一条都不能因为选了近 30 天就不算），只跟状态、级别、关键字
    String whereNoRange = where;
    List<Object> filterNoRange = new ArrayList<>(filter);
    if (range != null) {
      where += range.sql("a.created_at");
      filter.addAll(range.args());
    }
    Paging p = Paging.of(size, after);
    LocalDateTime overdueBefore = ClockConfig.utc(clock).minusHours(MtSyncService.ALERT_OVERDUE_HOURS);
    List<Object> args = new ArrayList<>();
    args.add(overdueBefore);
    args.addAll(filter);
    String keyset = p.keyset(ALERT_CURSOR, false, args);
    args.add(p.fetch());
    // 按发现时间倒序（同一时刻按编号）：游标翻页要排序键和游标一致；高级的条数在概览和统计卡里另给
    List<Map<String, Object>> rows = jdbc.query("SELECT a.id, a.level, a.category, a.title_zh, a.title_en, a.status, a.created_at, a.ack_at,"
        + " (a.status='OPEN' AND a.created_at < ?) AS overdue, a.body_zh, a.body_en FROM mt_alert a" + where + keyset
        + " ORDER BY a.created_at DESC, a.id DESC LIMIT ?",
        (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong(1));
          m.put("level", rs.getString(2));
          m.put("category", rs.getString(3));
          m.put("titleZh", rs.getString(4));
          m.put("titleEn", rs.getString(5));
          m.put("bodyZh", rs.getString(10));
          m.put("bodyEn", rs.getString(11));
          m.put("status", rs.getString(6));
          m.put("createdAt", rs.getTimestamp(7).toLocalDateTime());
          m.put("ackAt", rs.getTimestamp(8) == null ? null : rs.getTimestamp(8).toLocalDateTime());
          m.put("overdue", rs.getBoolean(9));
          return m;
        }, args.toArray());
    Map<String, Object> stats = new LinkedHashMap<>();
    Object[] fa = filter.toArray();
    List<Object> hi = new ArrayList<>(filter);
    stats.put("high", count("SELECT COUNT(*) FROM mt_alert a" + where + " AND a.level = 'HIGH'", hi.toArray()));
    List<Object> od = new ArrayList<>(filterNoRange);
    od.add(overdueBefore);
    stats.put("overdue", count("SELECT COUNT(*) FROM mt_alert a" + whereNoRange + " AND a.status = 'OPEN' AND a.created_at < ?", od.toArray()));
    // 待处理提醒早于所选时间段的条数（页面上方"另有 N 条"，可一键看全部）；已经不限时间时没有被挡掉的
    if (open && range != null && range.from() != null) {
      List<Object> older = new ArrayList<>(filterNoRange);
      older.add(range.startUtc());
      stats.put("olderOpen", count("SELECT COUNT(*) FROM mt_alert a" + whereNoRange + " AND a.created_at < ?", older.toArray()));
    } else if (open && range != null) {
      stats.put("olderOpen", 0L);
    }
    Paging.Page<Map<String, Object>> page = pageOf(rows, p.size(), count("SELECT COUNT(*) FROM mt_alert a" + where, fa), "createdAt");
    return new Paging.Page<>(page.items(), page.total(), page.size(), page.next(), app.crm.common.web.DayRange.withRange(stats, range));
  }

  @PostMapping("/alerts/{id}/ack")
  @RequiresPermission("MT-03")
  public Map<String, Object> ack(@PathVariable long id, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    int n = jdbc.update("UPDATE mt_alert SET status='ACK', ack_by=?, ack_at=? WHERE id=? AND status='OPEN'",
        ctx.staffId(), ClockConfig.utc(clock), id);
    if (n == 0) {
      Long exists = jdbc.query("SELECT COUNT(*) FROM mt_alert WHERE id=?", rs -> rs.next() ? rs.getLong(1) : 0L, id);
      if (exists == 0) throw new BizException(404, "ALERT_NOT_FOUND", "没有这条提醒");
      return Map.of("ok", true, "already", true);
    }
    audit.write(new Entry(Actor.staff(ctx.staffId(), ctx.name()), "风控", "mt_alert", String.valueOf(id), "处理 MT5 提醒",
        Map.of("status", "OPEN"), Map.of("status", "ACK"), Map.of(), ClientIp.of(req), null, false));
    return Map.of("ok", true);
  }

  /**
   * 确认无需处理（原型的"确认无需处理"、AC-08-55）：原因必填（最多 200 字），状态改 IGNORED，算已处理；原因记在高危以外的审计里
   * （提醒表还没有原因列，列表显示原因要加列，等迁移号）。
   */
  @PostMapping("/alerts/{id}/ignore")
  @RequiresPermission("MT-03")
  public Map<String, Object> ignore(@PathVariable long id, @RequestBody(required = false) Map<String, String> body, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    String reason = body == null || body.get("reason") == null ? "" : body.get("reason").strip();
    if (reason.isEmpty()) throw new BizException(400, "REASON_REQUIRED", "确认无需处理要写原因");
    if (reason.length() > 200) throw new BizException(400, "REASON_TOO_LONG", "原因最多 200 个字");
    int n = jdbc.update("UPDATE mt_alert SET status='IGNORED', ack_by=?, ack_at=? WHERE id=? AND status='OPEN'", ctx.staffId(), ClockConfig.utc(clock), id);
    if (n == 0) {
      Long exists = jdbc.query("SELECT COUNT(*) FROM mt_alert WHERE id=?", rs -> rs.next() ? rs.getLong(1) : 0L, id);
      if (exists == 0) throw new BizException(404, "ALERT_NOT_FOUND", "没有这条提醒");
      return Map.of("ok", true, "already", true);
    }
    audit.write(new Entry(Actor.staff(ctx.staffId(), ctx.name()), "风控", "mt_alert", String.valueOf(id), "确认 MT5 提醒无需处理",
        Map.of("status", "OPEN"), Map.of("status", "IGNORED"), Map.of(), ClientIp.of(req), reason, false));
    return Map.of("ok", true);
  }

  /** crm-sync-baseline#1：同步记录页上"确认账号变少、以本轮为新基线"那一块：能不能发起、最近一条基线（一个对象，不是列表） */
  @NoDataScope("MT5 同步基线：平台运维用，不按客户数据范围")
  @GetMapping("/sync-baseline")
  @RequiresPermission("MT-01")
  public Map<String, Object> baseline() {
    return baselines.view();
  }

  /** crm-sync-baseline#1：超管发起"以本轮为新基线"（写原因），建审批中心 MT_BASELINE 单；不是超管 403 + 越权访问 */
  @NoDataScope("MT5 同步基线：平台运维用，不按客户数据范围")
  @PostMapping("/sync-baseline")
  @RequiresPermission("MT-01")
  public Map<String, Object> startBaseline(@RequestBody(required = false) Map<String, String> body, HttpServletRequest req) {
    return baselines.initiate(AdminContext.of(req), body == null ? null : body.get("reason"));
  }

  /** #234 复审 🔴1 b：超管取消一条没结束的新基线（等确认或已确认），写原因；等确认的审批单由系统撤回。不是超管 403 + 越权访问 */
  @NoDataScope("MT5 同步基线：平台运维用，不按客户数据范围")
  @PostMapping("/sync-baseline/{id}/cancel")
  @RequiresPermission("MT-01")
  public Map<String, Object> cancelBaseline(@PathVariable long id, @RequestBody(required = false) Map<String, String> body, HttpServletRequest req) {
    return baselines.cancel(AdminContext.of(req), id, body == null ? null : body.get("reason"));
  }

  /** 同步记录：每次同步一行（定时 / 手动、开始结束、条数、结果）；谁点的"立即同步"记在变更记录里（kind = SYNC，R-08-11） */
  @NoDataScope("MT5 同步记录：平台运维用，不按客户数据范围")
  @GetMapping("/sync-runs")
  @RequiresPermission("MT-01")
  public Paging.Page<Map<String, Object>> runs(@RequestParam(required = false) Integer size, @RequestParam(required = false) String after) {
    Paging p = Paging.of(size, after);
    List<Object> args = new ArrayList<>();
    String keyset = p.keyset(RUN_CURSOR, false, args);
    args.add(p.fetch());
    List<Map<String, Object>> rows = jdbc.query("SELECT r.id, r.trigger_kind, r.started_at, r.finished_at, r.accounts, r.changes_count, r.result, r.error,"
        + " r.groups_count, r.symbols_count FROM mt_sync_run r WHERE 1=1" + keyset + " ORDER BY r.started_at DESC, r.id DESC LIMIT ?",
        (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong(1));
          m.put("trigger", rs.getString(2));
          m.put("startedAt", rs.getTimestamp(3).toLocalDateTime());
          m.put("finishedAt", rs.getTimestamp(4) == null ? null : rs.getTimestamp(4).toLocalDateTime());
          m.put("accounts", rs.getInt(5));
          m.put("groups", rs.getInt(9));
          m.put("symbols", rs.getInt(10));
          m.put("changes", rs.getInt(6));
          m.put("result", rs.getString(7));
          m.put("error", rs.getString(8));
          return m;
        }, args.toArray());
    return pageOf(rows, p.size(), count("SELECT COUNT(*) FROM mt_sync_run"), "startedAt");
  }

  static final Paging.CursorCols ALERT_CURSOR = new Paging.CursorCols("mt_alert", "a", "created_at", "id");
  static final Paging.CursorCols RUN_CURSOR = new Paging.CursorCols("mt_sync_run", "r", "started_at", "id");

  /** 每页条数：和 Paging 一样只许 10 / 20 / 50（这几个接口按名字或登录号翻页，不用时间游标） */
  private static int pageSize(Integer size) {
    int sz = size == null ? Paging.DEFAULT_SIZE : size;
    if (!Paging.SIZES.contains(sz)) throw new BizException(400, "BAD_PAGE", "每页只能是 10、20、50 条");
    return sz;
  }

  private long count(String sql, Object... args) {
    Long n = jdbc.queryForObject(sql, Long.class, args);
    return n == null ? 0 : n;
  }

  /** 按名字翻页（组、品种）：下一页从这一页最后一个名字之后接着取 */
  private static Paging.Page<Map<String, Object>> byName(List<Map<String, Object>> rows, int size, String key, long total) {
    boolean more = rows.size() > size;
    List<Map<String, Object>> items = more ? rows.subList(0, size) : rows;
    String next = more && !items.isEmpty() ? String.valueOf(items.get(items.size() - 1).get(key)) : null;
    return new Paging.Page<>(items, total, size, next, Map.of());
  }

  /** 按（时间, id）倒序的一页：next 是 Paging 的游标（"毫秒_编号"），第 2 页原样带回 after（以前只回 id，第 2 页 400） */
  private static Paging.Page<Map<String, Object>> pageOf(List<Map<String, Object>> rows, int size, long total, String atKey) {
    boolean more = rows.size() > size;
    List<Map<String, Object>> items = new ArrayList<>(more ? rows.subList(0, size) : rows);
    String next = null;
    if (more && !items.isEmpty()) {
      Map<String, Object> last = items.get(items.size() - 1);
      next = new Paging.Cursor((LocalDateTime) last.get(atKey), ((Number) last.get("id")).longValue()).encode();
    }
    return new Paging.Page<>(items, total, size, next, Map.of());
  }
}
