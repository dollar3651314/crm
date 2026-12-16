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
import app.crm.mtsync.internal.MtSyncService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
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

  public AdminMtController(MtSync sync, MtSyncService service, JdbcTemplate jdbc, Audit audit, Clock clock) {
    this.sync = sync;
    this.service = service;
    this.jdbc = jdbc;
    this.audit = audit;
    this.clock = clock;
  }

  @NoDataScope("MT5 概览：平台级计数，不按客户数据范围")
  @GetMapping("/overview")
  @RequiresPermission("MT-01")
  public Paging.Page<Map<String, Object>> overview(@RequestParam(required = false) Integer size,
      @RequestParam(required = false) String after) {
    Map<String, Object> o = service.overview();
    return new Paging.Page<>(List.of(o), 1, 1, null, o);
  }

  @PostMapping("/sync")
  @RequiresPermission("MT-02")
  public Map<String, Object> syncNow(HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    MtSync.Run r = sync.sync("MANUAL");
    audit.write(new Entry(Actor.staff(ctx.staffId(), ctx.name()), "MT5", "mt_sync_run", String.valueOf(r.id()), "立即同步",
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
    if ("FAILED".equals(r.result())) m.put("message", "同步失败：" + r.error());
    return m;
  }

  @NoDataScope("MT5 组目录：平台级配置，不按客户数据范围")
  @GetMapping("/groups")
  @RequiresPermission("MT-01")
  public Paging.Page<Map<String, Object>> groups(@RequestParam(required = false) Integer size, @RequestParam(required = false) String after) {
    List<Map<String, Object>> all = jdbc.query("SELECT name, currency, margin_mode, leverage_default, synced_at FROM mt_group ORDER BY name", (rs, i) -> {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("name", rs.getString(1));
      m.put("currency", rs.getString(2));
      m.put("marginMode", rs.getString(3));
      m.put("leverageDefault", (Integer) rs.getObject(4));
      m.put("syncedAt", rs.getTimestamp(5).toLocalDateTime());
      return m;
    });
    return new Paging.Page<>(all, all.size(), all.size(), null, Map.of());
  }

  @NoDataScope("MT5 品种目录：平台级配置，不按客户数据范围")
  @GetMapping("/symbols")
  @RequiresPermission("MT-01")
  public Paging.Page<Map<String, Object>> symbols(@RequestParam(required = false) Integer size, @RequestParam(required = false) String after) {
    List<Map<String, Object>> all = jdbc.query("SELECT symbol, description, path, digits FROM mt_symbol ORDER BY symbol", (rs, i) -> {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("symbol", rs.getString(1));
      m.put("description", rs.getString(2));
      m.put("path", rs.getString(3));
      m.put("digits", (Integer) rs.getObject(4));
      return m;
    });
    return new Paging.Page<>(all, all.size(), all.size(), null, Map.of());
  }

  @NoDataScope("MT5 账号快照：按登录号/组查，属平台运维，不对应某个员工名下")
  @GetMapping("/accounts")
  @RequiresPermission("MT-01")
  public Paging.Page<Map<String, Object>> accounts(@RequestParam(required = false) String login, @RequestParam(required = false) String group,
      @RequestParam(required = false) String keyword, @RequestParam(required = false) Integer size, @RequestParam(required = false) String after) {
    int sz = size == null ? 20 : size;
    if (sz != 10 && sz != 20 && sz != 50) throw new BizException(400, "BAD_PAGE", "每页只能是 10、20、50 条");
    Long cursor = null;
    if (after != null && !after.isBlank()) {
      try {
        cursor = Long.parseLong(after.strip());
      } catch (NumberFormatException e) {
        throw new BizException(400, "BAD_PAGE", "翻页位置不合法");
      }
    }
    StringBuilder sql = new StringBuilder("SELECT a.login, a.customer_id, a.group_name, a.leverage, a.balance, a.credit, a.status, a.opened_at,"
        + " c.customer_no, c.name FROM mt_account a LEFT JOIN customer c ON c.id = a.customer_id WHERE 1=1");
    java.util.List<Object> args = new java.util.ArrayList<>();
    if (login != null && !login.isBlank()) {
      try {
        sql.append(" AND a.login = ?");
        args.add(Long.parseLong(login.strip()));
      } catch (NumberFormatException e) {
        throw new BizException(400, "LOGIN_INVALID", "登录号只能是数字");
      }
    }
    if (group != null && !group.isBlank()) {
      sql.append(" AND a.group_name = ?");
      args.add(group);
    }
    if (keyword != null && !keyword.isBlank()) {
      sql.append(" AND (c.customer_no LIKE ? OR c.name LIKE ? OR CAST(a.login AS CHAR) LIKE ?)");
      String like = "%" + keyword.strip() + "%";
      args.add(like);
      args.add(like);
      args.add(like);
    }
    if (cursor != null) {
      sql.append(" AND a.login < ?");
      args.add(cursor);
    }
    sql.append(" ORDER BY a.login DESC LIMIT ?");
    args.add(sz + 1);
    List<Map<String, Object>> rows = jdbc.query(sql.toString(), (rs, i) -> {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("login", rs.getLong(1));
      m.put("customerId", rs.getObject(2));
      m.put("customerNo", rs.getString(9));
      m.put("customerName", rs.getString(10));
      m.put("group", rs.getString(3));
      m.put("leverage", (Integer) rs.getObject(4));
      m.put("balance", rs.getBigDecimal(5));
      m.put("credit", rs.getBigDecimal(6));
      m.put("status", rs.getString(7));
      m.put("openedAt", rs.getTimestamp(8) == null ? null : rs.getTimestamp(8).toLocalDateTime());
      return m;
    }, args.toArray());
    return pageOf(rows, sz, r -> ((Number) r.get("login")).longValue());
  }

  @NoDataScope("MT5 变更流：平台运维排障用，不按客户数据范围")
  @GetMapping("/changes")
  @RequiresPermission("MT-01")
  public Paging.Page<Map<String, Object>> changes(@RequestParam(required = false) String source, @RequestParam(required = false) String severity,
      @RequestParam(required = false) Long login, @RequestParam(required = false) Integer size, @RequestParam(required = false) String after) {
    Paging p = Paging.of(size, after);
    Long before = p.after() == null ? null : p.after().id();
    List<Map<String, Object>> rows = service.changes(source, severity, login, before, p.size() + 1);
    return pageOf(rows, p.size(), r -> ((Number) r.get("id")).longValue());
  }

  @NoDataScope("MT5 提醒队列：平台运维用，不按客户数据范围")
  @GetMapping("/alerts")
  @RequiresPermission("MT-01")
  public Paging.Page<Map<String, Object>> alerts(@RequestParam(required = false) String status, @RequestParam(required = false) Integer size,
      @RequestParam(required = false) String after) {
    String st = status == null || status.isBlank() ? "OPEN" : status.toUpperCase();
    Paging p = Paging.of(size, after);
    Long before = p.after() == null ? null : p.after().id();
    LocalDateTime overdueBefore = ClockConfig.utc(clock).minusHours(MtSyncService.ALERT_OVERDUE_HOURS);
    List<Map<String, Object>> rows = jdbc.query("SELECT id, level, category, title_zh, title_en, status, created_at, ack_at,"
        + " (status='OPEN' AND created_at < ?) AS overdue FROM mt_alert WHERE status = ?" + (before == null ? "" : " AND id < " + before)
        + " ORDER BY level='HIGH' DESC, id DESC LIMIT " + (p.size() + 1),
        (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong(1));
          m.put("level", rs.getString(2));
          m.put("category", rs.getString(3));
          m.put("titleZh", rs.getString(4));
          m.put("titleEn", rs.getString(5));
          m.put("status", rs.getString(6));
          m.put("createdAt", rs.getTimestamp(7).toLocalDateTime());
          m.put("ackAt", rs.getTimestamp(8) == null ? null : rs.getTimestamp(8).toLocalDateTime());
          m.put("overdue", rs.getBoolean(9));
          return m;
        }, overdueBefore, st);
    return pageOf(rows, p.size(), r -> ((Number) r.get("id")).longValue());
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
    audit.write(new Entry(Actor.staff(ctx.staffId(), ctx.name()), "MT5", "mt_alert", String.valueOf(id), "处理 MT5 提醒",
        Map.of("status", "OPEN"), Map.of("status", "ACK"), Map.of(), ClientIp.of(req), null, false));
    return Map.of("ok", true);
  }

  /** 同步历史（最近 50 次），后台"立即同步"后核对用 */
  @NoDataScope("MT5 同步记录：平台运维用，不按客户数据范围")
  @GetMapping("/sync-runs")
  @RequiresPermission("MT-01")
  public Paging.Page<Map<String, Object>> runs(@RequestParam(required = false) Integer size, @RequestParam(required = false) String after) {
    Paging p = Paging.of(size, after);
    Long before = p.after() == null ? null : p.after().id();
    List<Map<String, Object>> rows = jdbc.query("SELECT id, trigger_kind, started_at, finished_at, accounts, changes_count, result, error FROM mt_sync_run"
        + (before == null ? "" : " WHERE id < " + before) + " ORDER BY id DESC LIMIT " + (p.size() + 1),
        (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong(1));
          m.put("trigger", rs.getString(2));
          m.put("startedAt", rs.getTimestamp(3).toLocalDateTime());
          m.put("finishedAt", rs.getTimestamp(4) == null ? null : rs.getTimestamp(4).toLocalDateTime());
          m.put("accounts", rs.getInt(5));
          m.put("changes", rs.getInt(6));
          m.put("result", rs.getString(7));
          m.put("error", rs.getString(8));
          return m;
        });
    return pageOf(rows, p.size(), r -> ((Number) r.get("id")).longValue());
  }

  private static Paging.Page<Map<String, Object>> pageOf(List<Map<String, Object>> rows, int size,
      java.util.function.Function<Map<String, Object>, Long> idOf) {
    boolean more = rows.size() > size;
    List<Map<String, Object>> items = more ? rows.subList(0, size) : rows;
    String next = more && !items.isEmpty() ? String.valueOf(idOf.apply(items.get(items.size() - 1))) : null;
    return new Paging.Page<>(items, items.size(), size, next, Map.of());
  }

  private static Map<String, Object> page(List<Map<String, Object>> rows, int size, java.util.function.Function<Map<String, Object>, Long> idOf) {
    boolean more = rows.size() > size;
    List<Map<String, Object>> items = more ? rows.subList(0, size) : rows;
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("items", items);
    m.put("next", more ? String.valueOf(idOf.apply(items.get(items.size() - 1))) : null);
    return m;
  }
}
