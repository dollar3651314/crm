package app.crm.customer.internal;

import app.crm.admin.api.AdminContext;
import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.common.web.Paging;
import app.crm.customer.api.Customers;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 6 批 B6-11b 客户档案：备注（KH-10，只追加）、禁用 / 解禁客户（KH-12★）。依据：流程 20 客户档案；说明书 31（KH-10、KH-12）、01（已注册 / 已认证 → 已禁用 → 回原状态，客服解禁）、
 * 33 的 SJ-2（客户资料：禁用 / 解禁要记）；原型 内部后台.html 备注标签（noteAdd）、"禁用登录…"（custBan：二次确认、原因必填）。
 * <p>每个动作先核数据范围（{@link #checkVisible}：范围外和不存在一样 404，存在的记越权访问）。写的动作由控制器在开事务之前调（越权审计用 writeAlone 借第二个连接，事务里不许调，约定第 33 条）。
 * <p>禁用后客户的门户会话在下一次请求时全部撤销（{@code PortalSessions} 识别会话时查 DISABLED），登录被拒（{@code PortalAuthService}）；不动 MT5 账号和资金。
 * 解禁回原状态：认证过（kyc_verified_at 不为空）回"正常"，否则回"已注册"（V9 建表时 kyc_verified_at 的约定：被禁用的客户通过认证也记，解禁后回正常）。
 */
@Service
public class CustomerActionsService {
  static final int NOTE_MAX = 500;
  static final int REASON_MAX = 500;
  static final Paging.CursorCols NOTE_CURSOR = new Paging.CursorCols("customer_note", "n", "created_at", "id");
  private static final DateTimeFormatter WALL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  private final JdbcTemplate jdbc;
  private final Audit audit;
  private final Clock clock;
  private final CustomerProfileService profiles;
  private final app.crm.identity.api.PortalAuth portal;
  private final app.crm.common.audit.AuditQuery audits;

  public CustomerActionsService(JdbcTemplate jdbc, Audit audit, Clock clock, CustomerProfileService profiles, app.crm.identity.api.PortalAuth portal,
      app.crm.common.audit.AuditQuery audits) {
    this.jdbc = jdbc;
    this.audit = audit;
    this.clock = clock;
    this.profiles = profiles;
    this.portal = portal;
    this.audits = audits;
  }

  /** 数据范围：写的动作要在开事务之前调（见类注释） */
  public void checkVisible(AdminContext ctx, long customerId, String api) {
    profiles.checkVisible(ctx, customerId, api);
  }

  /** 备注列表：新的在前，游标翻页；时间按服务器时间 */
  public Paging.Page<Map<String, Object>> notes(AdminContext ctx, long customerId, Paging p) {
    profiles.checkVisible(ctx, customerId, "GET /api/admin/customers/{id}/notes");
    Long total = jdbc.queryForObject("SELECT COUNT(*) FROM customer_note n WHERE n.customer_id = ?", Long.class, customerId);
    List<Object> args = new ArrayList<>(List.of(customerId));
    String keyset = p.keyset(NOTE_CURSOR, false, args);
    args.add(p.fetch());
    List<Paging.Cursor> cursors = new ArrayList<>();
    List<Map<String, Object>> items = jdbc.query("SELECT n.id, n.staff_name, n.content, n.created_at FROM customer_note n WHERE n.customer_id = ?" + keyset
        + " ORDER BY n.created_at DESC, n.id DESC LIMIT ?", (rs, i) -> {
          LocalDateTime at = rs.getTimestamp("created_at").toLocalDateTime();
          cursors.add(new Paging.Cursor(at, rs.getLong("id")));
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong("id"));
          m.put("staffName", rs.getString("staff_name"));
          m.put("content", app.crm.common.text.WalletMask.mask(rs.getString("content")));
          m.put("at", wall(at));
          return m;
        }, args.toArray());
    String next = null;
    if (items.size() > p.size()) {
      items = new ArrayList<>(items.subList(0, p.size()));
      next = cursors.get(p.size() - 1).encode();
    }
    return new Paging.Page<>(items, total == null ? 0 : total, p.size(), next, Map.of());
  }

  /** 加一条备注：去首尾空格后不能为空、最多 500 字；只追加（没有改和删的接口） */
  @Transactional
  public Map<String, Object> addNote(AdminContext ctx, long customerId, String content) {
    String c = content == null ? "" : content.strip();
    if (c.isEmpty()) throw new BizException(400, "NOTE_REQUIRED", "备注不能为空");
    if (c.codePointCount(0, c.length()) > NOTE_MAX) throw new BizException(400, "NOTE_TOO_LONG", "备注最多 500 个字");
    LocalDateTime now = ClockConfig.utc(clock);
    jdbc.update("INSERT INTO customer_note (customer_id, staff_id, staff_name, content, created_at) VALUES (?, ?, ?, ?, ?)", customerId, ctx.staffId(), ctx.name(), c,
        now);
    Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "客户资料", "customer", String.valueOf(customerId), "写备注", null,
        Map.of("noteId", id), null, ctx.ip(), null, false));
    return Map.of("id", id, "at", wall(now));
  }

  /** 禁用客户（KH-12★）：原因必填；已禁用的 409 */
  @Transactional
  public Map<String, Object> disable(AdminContext ctx, long customerId, String reason) {
    String why = reason(reason);
    String before = lockStatus(customerId);
    if (Customers.DISABLED.equals(before)) throw new BizException(409, "ALREADY_DISABLED", "这个客户已经是禁用状态");
    setStatus(ctx, customerId, Customers.DISABLED);
    // R-01-15：确认那一刻所有会话失效（不等客户下一次请求；解禁不恢复，R-01-16）
    portal.revokeAllSessions(customerId);
    audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "客户资料", "customer", String.valueOf(customerId), "禁用客户", Map.of("status", before),
        Map.of("status", Customers.DISABLED), Map.of("reason", why), ctx.ip(), why, true));
    return Map.of("status", Customers.DISABLED);
  }

  /** 解禁弹窗要的"禁用于什么时候、经办人、原因"（原型 custUnban）：最近一次"禁用客户"审计；没有（例如迁移前禁用的）回空字段 */
  public Map<String, Object> disableInfo(long customerId) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("status", jdbc.queryForObject("SELECT status FROM customer WHERE id = ?", String.class, customerId));
    m.put("verified", jdbc.queryForObject("SELECT kyc_verified_at IS NOT NULL FROM customer WHERE id = ?", Boolean.class, customerId));
    m.put("disabled", audits.latest("customer", String.valueOf(customerId), "禁用客户").orElse(null));
    return m;
  }

  /** 解禁客户（KH-12★，R-01-16）：原因必填；不是禁用状态的 409；按解禁那一刻的认证结果回"已认证"或"已注册"；之前失效的会话不恢复、不通知客户 */
  @Transactional
  public Map<String, Object> enable(AdminContext ctx, long customerId, String reason) {
    String why = reason(reason);
    String before = lockStatus(customerId);
    if (!Customers.DISABLED.equals(before)) throw new BizException(409, "NOT_DISABLED", "这个客户没有被禁用");
    Boolean verified = jdbc.queryForObject("SELECT kyc_verified_at IS NOT NULL FROM customer WHERE id = ?", Boolean.class, customerId);
    String after = Boolean.TRUE.equals(verified) ? Customers.ACTIVE : Customers.REGISTERED;
    setStatus(ctx, customerId, after);
    audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "客户资料", "customer", String.valueOf(customerId), "解禁客户", Map.of("status", before),
        Map.of("status", after), Map.of("reason", why), ctx.ip(), why, true));
    return Map.of("status", after);
  }

  private String lockStatus(long customerId) {
    String status = jdbc.queryForObject("SELECT c.status FROM customer c WHERE c.id = ? FOR UPDATE OF c", String.class, customerId);
    app.crm.customer.api.CustomerLocks.registerHeld(customerId, status);
    return status;
  }

  private void setStatus(AdminContext ctx, long customerId, String status) {
    jdbc.update("UPDATE customer SET status = ?, updated_by_type = 'STAFF', updated_by = ?, updated_at = ? WHERE id = ?", status, ctx.staffId(),
        ClockConfig.utc(clock), customerId);
    app.crm.customer.api.CustomerLocks.noteStatus(customerId, status); // 规则 15 #11：同步本事务存的客户状态（addNotice 用）
  }

  private static String reason(String reason) {
    String r = reason == null ? "" : reason.strip();
    if (r.isEmpty()) throw new BizException(400, "REASON_REQUIRED", "请填写原因");
    if (r.codePointCount(0, r.length()) > REASON_MAX) throw new BizException(400, "REASON_TOO_LONG", "原因最多 500 个字");
    return r;
  }

  private static String wall(LocalDateTime utc) {
    return ServerTime.toWall(utc.toInstant(ZoneOffset.UTC)).format(WALL);
  }
}
