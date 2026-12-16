package app.crm.customer.internal;

import app.crm.admin.api.AdminContext;
import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * IB 推广与账号归属（B2-6，说明书 10；AC-11、AC-36）。
 * <p>推广码可重复使用（一次性的推广链接令牌是另一张表）；账号归属按段保存，换上级只关旧段、开新段，历史不丢。
 */
@Service
public class IbPromoService {
  public static final String DEFAULT_PARENT_KEY = "IB_DEFAULT_PARENT";
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final char[] HEX = "0123456789ABCDEF".toCharArray();

  private final JdbcTemplate jdbc;
  private final Audit audit;
  private final Clock clock;

  public IbPromoService(JdbcTemplate jdbc, Audit audit, Clock clock) {
    this.jdbc = jdbc;
    this.audit = audit;
    this.clock = clock;
  }

  private static String newCode() {
    StringBuilder b = new StringBuilder("IB");
    for (int i = 0; i < 8; i++) b.append(HEX[RANDOM.nextInt(16)]);
    return b.toString();
  }

  private void requireIb(long ibId) {
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM ib_node WHERE id = ? AND status = 'ACTIVE'", Integer.class, ibId);
    if (n == null || n == 0) throw new BizException(404, "IB_NOT_FOUND", "IB 不存在或已暂停");
  }

  /** 生成推广码（IB-01）：IB + 8 位十六进制，碰撞就重取 */
  @Transactional
  public Map<String, Object> createCode(AdminContext ctx, long ibId, String groupName) {
    requireIb(ibId);
    String code = null;
    for (int i = 0; i < 8 && code == null; i++) {
      String c = newCode();
      try {
        jdbc.update("INSERT INTO promo_code (code, ib_id, group_name, status, created_by, created_at) VALUES (?,?,?,'ACTIVE',?,?)",
            c, ibId, groupName == null || groupName.isBlank() ? null : groupName.strip(), ctx.staffId(), ClockConfig.utc(clock));
        code = c;
      } catch (DuplicateKeyException ignore) {
        // 换一个再试
      }
    }
    if (code == null) throw new BizException(500, "PROMO_CODE_EXHAUSTED", "推广码生成失败，请重试");
    audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "IB", "promo_code", code, "生成推广码",
        Map.of(), Map.of("ibId", ibId, "group", groupName == null ? "" : groupName), Map.of(), ctx.ip(), null, false));
    return Map.of("code", code, "ibId", ibId, "group", groupName == null ? "" : groupName);
  }

  public List<Map<String, Object>> codes(Long ibId) {
    String sql = "SELECT code, ib_id, group_name, status, created_at, disabled_at FROM promo_code"
        + (ibId == null ? "" : " WHERE ib_id = ?") + " ORDER BY created_at DESC";
    Object[] args = ibId == null ? new Object[0] : new Object[] {ibId};
    return jdbc.query(sql, (rs, i) -> {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("code", rs.getString(1));
      m.put("ibId", rs.getLong(2));
      m.put("group", rs.getString(3));
      m.put("status", rs.getString(4));
      m.put("createdAt", String.valueOf(rs.getTimestamp(5).toLocalDateTime()));
      m.put("disabledAt", rs.getObject(6) == null ? null : String.valueOf(rs.getTimestamp(6).toLocalDateTime()));
      return m;
    }, args);
  }

  @Transactional
  public void disable(AdminContext ctx, String code) {
    int n = jdbc.update("UPDATE promo_code SET status = 'DISABLED', disabled_at = ? WHERE code = ? AND status = 'ACTIVE'", ClockConfig.utc(clock), code);
    if (n == 0) throw new BizException(404, "PROMO_CODE_NOT_FOUND", "推广码不存在或已停用");
    audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "IB", "promo_code", code, "停用推广码",
        Map.of("status", "ACTIVE"), Map.of("status", "DISABLED"), Map.of(), ctx.ip(), null, false));
  }

  /** 推广页（门户公开）：码有效就给 IB 名称与绑定的账号类型；码无效按 404，不泄露 IB 是否存在 */
  public Map<String, Object> promoPage(String code) {
    List<Map<String, Object>> rows = jdbc.query(
        "SELECT p.code, p.ib_id, p.group_name, c.name AS ib_name FROM promo_code p JOIN ib_node n ON n.id = p.ib_id"
            + " JOIN customer c ON c.id = n.customer_id WHERE p.code = ? AND p.status = 'ACTIVE' AND n.status = 'ACTIVE'",
        (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("code", rs.getString(1));
          m.put("ibId", rs.getLong(2));
          m.put("group", rs.getString(3));
          m.put("ibName", rs.getString(4));
          return m;
        }, code == null ? "" : code.strip().toUpperCase());
    if (rows.isEmpty()) throw new BizException(404, "PROMO_CODE_NOT_FOUND", "推广码无效或已停用");
    Map<String, Object> out = new LinkedHashMap<>(rows.get(0));
    out.put("link", "/r/" + out.get("code"));
    return out;
  }

  /** 开户时校验推广码：返回 ibId 与绑定的组（组为空表示不限） */
  public Map<String, Object> resolve(String code, String groupName) {
    Map<String, Object> p = promoPage(code);
    Object g = p.get("group");
    if (g != null && groupName != null && !String.valueOf(g).equalsIgnoreCase(groupName)) {
      throw new BizException(400, "PROMO_GROUP_MISMATCH", "这个推广码只能开 " + g + " 组");
    }
    return p;
  }

  public String defaultParent() {
    List<String> v = jdbc.query("SELECT param_value FROM sys_param WHERE param_key = ?", (rs, i) -> rs.getString(1), DEFAULT_PARENT_KEY);
    return v.isEmpty() ? "" : v.get(0);
  }

  @Transactional
  public void setDefaultParent(AdminContext ctx, String customerNo, String reason) {
    Long id = null;
    if (customerNo != null && !customerNo.isBlank()) {
      List<Long> ids = jdbc.queryForList("SELECT id FROM customer WHERE customer_no = ?", Long.class, customerNo.strip());
      if (ids.isEmpty()) throw new BizException(404, "CUSTOMER_NOT_FOUND", "客户号不存在");
      id = ids.get(0);
      Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM ib_node WHERE customer_id = ?", Integer.class, id);
      if (n == null || n == 0) throw new BizException(400, "NOT_AN_IB", "这个客户还不是 IB");
    }
    jdbc.update("INSERT INTO sys_param (param_key, param_value, updated_at, updated_by) VALUES (?,?,?,?) ON DUPLICATE KEY UPDATE param_value = VALUES(param_value), updated_at = VALUES(updated_at), updated_by = VALUES(updated_by)",
        DEFAULT_PARENT_KEY, id == null ? "" : String.valueOf(id), ClockConfig.utc(clock), ctx.staffId());
    audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "IB", "sys_param", DEFAULT_PARENT_KEY, "改默认上级",
        Map.of("value", defaultParent()), Map.of("value", id == null ? "" : id), Map.of(), ctx.ip(), reason, true));
  }

  /** 账号当前归属；没有段返回 null */
  public Map<String, Object> owner(long login) {
    List<Map<String, Object>> rows = jdbc.query(
        "SELECT o.login, o.ib_id, c.name AS ib_name, o.effective_from FROM ib_account_owner o JOIN ib_node n ON n.id = o.ib_id"
            + " JOIN customer c ON c.id = n.customer_id WHERE o.login = ? AND o.effective_to IS NULL",
        (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("login", rs.getLong(1));
          m.put("ibId", rs.getLong(2));
          m.put("ibName", rs.getString(3));
          m.put("effectiveFrom", String.valueOf(rs.getTimestamp(4).toLocalDateTime()));
          return m;
        }, login);
    return rows.isEmpty() ? null : rows.get(0);
  }

  public List<Map<String, Object>> accountsOf(long ibId) {
    return jdbc.query("SELECT login, effective_from FROM ib_account_owner WHERE ib_id = ? AND effective_to IS NULL ORDER BY login",
        (rs, i) -> Map.of("login", rs.getLong(1), "effectiveFrom", String.valueOf(rs.getTimestamp(2).toLocalDateTime())), ibId);
  }

  /** 换上级 / 改单个账号归属（IB-02）：关旧段、开新段，历史保留 */
  @Transactional
  public Map<String, Object> assignOwner(AdminContext ctx, long login, long ibId, String reason) {
    requireIb(ibId);
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM mt_account WHERE login = ?", Integer.class, login);
    if (n == null || n == 0) throw new BizException(404, "ACCOUNT_NOT_FOUND", "交易账号不存在");
    LocalDateTime now = ClockConfig.utc(clock);
    Map<String, Object> before = owner(login);
    jdbc.update("UPDATE ib_account_owner SET effective_to = ? WHERE login = ? AND effective_to IS NULL", now, login);
    jdbc.update("INSERT INTO ib_account_owner (login, ib_id, effective_from, effective_to, created_at) VALUES (?,?,?,NULL,?)", login, ibId, now, now);
    audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "IB", "ib_account_owner", String.valueOf(login), "改账号归属",
        before == null ? Map.of() : Map.of("ibId", before.get("ibId")), Map.of("ibId", ibId), Map.of(), ctx.ip(), reason, true));
    return owner(login);
  }
}
