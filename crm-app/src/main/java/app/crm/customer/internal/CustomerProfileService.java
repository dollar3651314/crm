package app.crm.customer.internal;

import app.crm.admin.api.AdminContext;
import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.web.DataScope;
import app.crm.common.web.Paging;
import app.crm.common.time.ClockConfig;
import app.crm.sales.api.SalesRules;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 客户档案（B2-5，说明书 30 的 3.1～3.5、AC-12）：列表、档案、标签、跟进、分配与离职交接。
 * <p>数据范围取角色上的 data_scope：ALL 看全部，OWN 只看名下；团队功能未上线，TEAM 一律按 OWN（交付说明已写）。
 * 列表里的邮箱打码，档案里只有拿到 KH-02 才给完整邮箱。
 */
@Service
public class CustomerProfileService {
  private final JdbcTemplate jdbc;
  private final Audit audit;
  private final SalesRules sales;
  private final Clock clock;

  public CustomerProfileService(JdbcTemplate jdbc, Audit audit, SalesRules sales, Clock clock) {
    this.jdbc = jdbc;
    this.audit = audit;
    this.sales = sales;
    this.clock = clock;
  }

  /** 当前员工的数据范围：ALL / OWN（TEAM 先按 OWN） */
  public String scopeOf(AdminContext ctx) {
    if (ctx.superAdmin()) return "ALL";
    List<String> s = jdbc.query("SELECT r.data_scope FROM staff s JOIN role r ON r.id = s.role_id WHERE s.id = ?",
        (rs, i) -> rs.getString(1), ctx.staffId());
    if (s.isEmpty()) return "OWN";
    String v = s.get(0);
    return "ALL".equals(v) ? "ALL" : "OWN";
  }

  private void checkScope(AdminContext ctx, long customerId) {
    DataScope.Clause scope = ctx.dataScope().clause("c.sales_id", ctx.staffId(), null);
    List<Object> args = new ArrayList<>(scope.args());
    args.add(customerId);
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM customer c WHERE " + scope.sql() + " AND c.id = ?", Integer.class, args.toArray());
    if (n == null || n == 0) throw new BizException(404, "CUSTOMER_NOT_FOUND", "客户不存在");
  }

  static String maskEmail(String email) {
    if (email == null || email.isEmpty()) return "";
    int at = email.indexOf('@');
    if (at <= 0) return "***";
    String name = email.substring(0, at);
    String keep = name.length() <= 2 ? name.substring(0, 1) : name.substring(0, 2);
    return keep + "***" + email.substring(at);
  }

  /** 兼容旧调用（不按销售筛） */
  public Paging.Page<Map<String, Object>> list(AdminContext ctx, String q, String status, Long tagId, Boolean hasFollowUp, Integer size,
      String after) {
    return list(ctx, q, status, tagId, hasFollowUp, null, null, size, after);
  }

  /**
   * 列表：q（客户号 / 邮箱 / 姓名）、status、tagId、hasFollowUp、salesId（某位销售名下）、unassigned（待分配池：没有销售）。
   * 按 id 倒序；游标是"注册时间_id"（Paging.Cursor，后台第 2 批页面：原来回的是光 id，第 2 页带回去 400 BAD_PAGE），翻页只按 id 比。
   * 统计卡：verified = 筛选后已认证的人数（kyc_verified_at 不空）。行里带销售名、上级 IB 名、认证时间、最后登录、最近一次跟进。
   */
  public Paging.Page<Map<String, Object>> list(AdminContext ctx, String q, String status, Long tagId, Boolean hasFollowUp, Long salesId,
      Boolean unassigned, Integer size, String after) {
    Paging p = Paging.of(size, after);
    Long before = p.after() == null ? null : p.after().id();
    StringBuilder where = new StringBuilder(" WHERE 1=1");
    List<Object> args = new ArrayList<>();
    DataScope.Clause scope = ctx.dataScope().clause("c.sales_id", ctx.staffId(), null);
    where.append(" AND ").append(scope.sql());
    args.addAll(scope.args());
    if (q != null && !q.isBlank()) {
      // 🟢4：客户号精确；姓名只做前缀（邮箱只在有 KH-02 时另走专用查询，不在列表模糊搜）
      String key = q.strip();
      where.append(" AND (c.customer_no = ? OR c.name LIKE ?)");
      args.add(key);
      args.add(key + "%");
    }
    if (status != null && !status.isBlank()) {
      where.append(" AND c.status = ?");
      args.add(status.strip().toUpperCase());
    }
    if (tagId != null) {
      where.append(" AND EXISTS (SELECT 1 FROM customer_tag_link l WHERE l.customer_id = c.id AND l.tag_id = ?)");
      args.add(tagId);
    }
    if (Boolean.TRUE.equals(hasFollowUp)) {
      where.append(" AND EXISTS (SELECT 1 FROM customer_follow_up f WHERE f.customer_id = c.id)");
    } else if (Boolean.FALSE.equals(hasFollowUp)) {
      where.append(" AND NOT EXISTS (SELECT 1 FROM customer_follow_up f WHERE f.customer_id = c.id)");
    }
    if (salesId != null) {
      where.append(" AND c.sales_id = ?");
      args.add(salesId);
    }
    if (Boolean.TRUE.equals(unassigned)) where.append(" AND c.sales_id IS NULL");
    // 总数、统计卡不受游标影响：游标条件最后拼、只进取这一页的查询（原来带着游标数，第 2 页的"共 N 条"会变少）
    List<Object> countArgs = new ArrayList<>(args);
    String countWhere = where.toString();
    if (before != null) {
      where.append(" AND c.id < ?");
      args.add(before);
    }
    Integer total = jdbc.queryForObject("SELECT COUNT(*) FROM customer c" + countWhere, Integer.class, countArgs.toArray());
    Integer verified = jdbc.queryForObject("SELECT COUNT(*) FROM customer c" + countWhere + " AND c.kyc_verified_at IS NOT NULL", Integer.class,
        countArgs.toArray());
    List<Object> pageArgs = new ArrayList<>(args);
    pageArgs.add(p.size() + 1);
    List<Map<String, Object>> items = jdbc.query(
        "SELECT c.id, c.customer_no, c.email, c.name, c.country_code, c.status, c.sales_id, c.parent_ib_id, c.created_at,"
            + " c.ref_source, c.kyc_verified_at, c.last_login_at, s.name AS sales_name, pc.name AS parent_ib_name,"
            + " (SELECT GROUP_CONCAT(t.name ORDER BY t.name) FROM customer_tag_link l JOIN customer_tag t ON t.id = l.tag_id WHERE l.customer_id = c.id) AS tags,"
            + " (SELECT f.content FROM customer_follow_up f WHERE f.customer_id = c.id ORDER BY f.created_at DESC, f.id DESC LIMIT 1) AS last_fu,"
            + " (SELECT MAX(f.created_at) FROM customer_follow_up f WHERE f.customer_id = c.id) AS last_fu_at"
            + " FROM customer c LEFT JOIN staff s ON s.id = c.sales_id LEFT JOIN ib_node pn ON pn.id = c.parent_ib_id"
            + " LEFT JOIN customer pc ON pc.id = pn.customer_id" + where + " ORDER BY c.id DESC LIMIT ?",
        (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong("id"));
          m.put("customerNo", rs.getString("customer_no"));
          m.put("email", maskEmail(rs.getString("email")));
          m.put("name", rs.getString("name"));
          m.put("countryCode", rs.getString("country_code"));
          m.put("status", rs.getString("status"));
          m.put("salesId", rs.getObject("sales_id"));
          m.put("parentIbId", rs.getObject("parent_ib_id"));
          m.put("tags", rs.getString("tags") == null ? List.of() : List.of(rs.getString("tags").split(",")));
          m.put("createdAt", String.valueOf(rs.getTimestamp("created_at").toLocalDateTime()));
          m.put("refSource", rs.getString("ref_source"));
          m.put("salesName", rs.getString("sales_name"));
          m.put("parentIbName", rs.getString("parent_ib_name"));
          m.put("kycVerifiedAt", time(rs.getTimestamp("kyc_verified_at")));
          m.put("lastLoginAt", time(rs.getTimestamp("last_login_at")));
          m.put("lastFollowUp", rs.getString("last_fu"));
          m.put("lastFollowUpAt", time(rs.getTimestamp("last_fu_at")));
          return m;
        }, pageArgs.toArray());
    boolean more = items.size() > p.size();
    List<Map<String, Object>> pageItems = more ? items.subList(0, p.size()) : items;
    String next = null;
    if (more && !pageItems.isEmpty()) {
      Map<String, Object> last = pageItems.get(pageItems.size() - 1);
      next = new Paging.Cursor(LocalDateTime.parse((String) last.get("createdAt")), ((Number) last.get("id")).longValue()).encode();
    }
    return new Paging.Page<>(pageItems, total == null ? 0 : total, p.size(), next, Map.of("verified", verified == null ? 0 : verified));
  }

  private static String time(java.sql.Timestamp ts) {
    return ts == null ? null : String.valueOf(ts.toLocalDateTime());
  }

  /**
   * 分配、交接用的销售下拉（后台第 2 批页面）：角色带 XS-02（写跟进）或 XS-03 的员工，加上现在名下有客户的员工（已离职的也在，离职交接要选）；
   * 超管不算销售。按姓名排；status 原样给，前端"接手人"只列在职的。
   */
  public List<Map<String, Object>> salesOptions() {
    return jdbc.query("SELECT s.id, s.name, s.status FROM staff s WHERE s.status IN ('ACTIVE','DISABLED') AND ("
        + " EXISTS (SELECT 1 FROM role_permission rp WHERE rp.role_id = s.role_id AND rp.perm_code IN ('XS-02','XS-03'))"
        + " OR EXISTS (SELECT 1 FROM customer c WHERE c.sales_id = s.id)) ORDER BY s.name, s.id",
        (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong(1));
          m.put("name", rs.getString(2));
          m.put("status", rs.getString(3));
          return m;
        });
  }

  public Map<String, Object> detail(AdminContext ctx, long id) {
    checkScope(ctx, id);
    Map<String, Object> c = jdbc.query("SELECT * FROM customer WHERE id = ?", rs -> {
      if (!rs.next()) return null;
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("id", rs.getLong("id"));
      m.put("customerNo", rs.getString("customer_no"));
      m.put("email", rs.getString("email"));
      m.put("name", rs.getString("name"));
      m.put("countryCode", rs.getString("country_code"));
      m.put("status", rs.getString("status"));
      m.put("parentIbId", rs.getObject("parent_ib_id"));
      m.put("salesId", rs.getObject("sales_id"));
      m.put("refSource", rs.getString("ref_source"));
      m.put("promoCode", rs.getString("promo_code"));
      m.put("kycLocked", rs.getBoolean("kyc_locked"));
      m.put("kycVerifiedAt", rs.getObject("kyc_verified_at") == null ? null : String.valueOf(rs.getTimestamp("kyc_verified_at").toLocalDateTime()));
      m.put("createdAt", String.valueOf(rs.getTimestamp("created_at").toLocalDateTime()));
      m.put("lastLoginAt", time(rs.getTimestamp("last_login_at")));
      return m;
    }, id);
    if (c == null) throw new BizException(404, "CUSTOMER_NOT_FOUND", "客户不存在");
    // 后台第 2 批页面：销售名、上级 IB（默认上级）的名字、这位客户自己是不是 IB（是就给 ib_node.id，档案里看名下账号、默认上级）
    c.put("salesName", c.get("salesId") == null ? null
        : jdbc.query("SELECT name FROM staff WHERE id = ?", rs -> rs.next() ? rs.getString(1) : null, c.get("salesId")));
    c.put("parentIbName", c.get("parentIbId") == null ? null
        : jdbc.query("SELECT pc.name FROM ib_node n JOIN customer pc ON pc.id = n.customer_id WHERE n.id = ?", rs -> rs.next() ? rs.getString(1) : null,
            c.get("parentIbId")));
    c.put("ibId", jdbc.query("SELECT id FROM ib_node WHERE customer_id = ?", rs -> rs.next() ? rs.getLong(1) : null, id));
    if (!ctx.has("KH-02")) c.put("email", maskEmail((String) c.get("email")));
    c.put("tags", jdbc.query("SELECT t.id, t.name FROM customer_tag_link l JOIN customer_tag t ON t.id = l.tag_id WHERE l.customer_id = ? ORDER BY t.name",
        (rs, i) -> Map.of("id", rs.getLong(1), "name", rs.getString(2)), id));
    c.put("followUps", followUps(id));
    c.put("accounts", jdbc.query("SELECT login, group_name, leverage, status FROM mt_account WHERE customer_id = ? ORDER BY login",
        (rs, i) -> Map.of("login", rs.getLong(1), "group", rs.getString(2), "leverage", rs.getInt(3), "status", rs.getString(4)), id));
    return c;
  }

  public List<Map<String, Object>> followUps(long customerId) {
    return jdbc.query("SELECT f.id, f.staff_id, s.name AS staff_name, f.content, f.created_at FROM customer_follow_up f"
        + " LEFT JOIN staff s ON s.id = f.staff_id WHERE f.customer_id = ? ORDER BY f.created_at DESC, f.id DESC",
        (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong(1));
          m.put("staffId", rs.getObject(2));
          m.put("staffName", rs.getString(3));
          m.put("content", rs.getString(4));
          m.put("createdAt", String.valueOf(rs.getTimestamp(5).toLocalDateTime()));
          return m;
        }, customerId);
  }

  public List<Map<String, Object>> tags() {
    return jdbc.query("SELECT id, name FROM customer_tag ORDER BY id", (rs, i) -> Map.of("id", rs.getLong(1), "name", rs.getString(2)));
  }

  @Transactional
  public void addTag(AdminContext ctx, long customerId, List<Long> tagIds) {
    checkScope(ctx, customerId);
    LocalDateTime now = ClockConfig.utc(clock);
    for (Long tagId : tagIds) {
      jdbc.update("INSERT IGNORE INTO customer_tag_link (customer_id, tag_id, created_at, created_by) VALUES (?,?,?,?)", customerId, tagId, now, ctx.staffId());
    }
    audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "客户资料", "customer", String.valueOf(customerId), "打标签",
        Map.of(), Map.of("tagIds", tagIds), Map.of(), ctx.ip(), null, false));
  }

  @Transactional
  public void removeTag(AdminContext ctx, long customerId, long tagId) {
    checkScope(ctx, customerId);
    jdbc.update("DELETE FROM customer_tag_link WHERE customer_id = ? AND tag_id = ?", customerId, tagId);
    audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "客户资料", "customer", String.valueOf(customerId), "去标签",
        Map.of("tagId", tagId), Map.of(), Map.of(), ctx.ip(), null, false));
  }

  @Transactional
  public void addFollowUp(AdminContext ctx, long customerId, String content) {
    checkScope(ctx, customerId);
    String text = content == null ? "" : content.strip();
    if (text.isEmpty()) throw new BizException(400, "FOLLOW_UP_EMPTY", "跟进内容不能为空");
    if (text.length() > 2000) throw new BizException(400, "FOLLOW_UP_TOO_LONG", "跟进内容最多 2000 字");
    jdbc.update("INSERT INTO customer_follow_up (customer_id, staff_id, content, created_at) VALUES (?,?,?,?)",
        customerId, ctx.staffId(), text, ClockConfig.utc(clock));
    audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "客户资料", "customer", String.valueOf(customerId), "写跟进",
        Map.of(), Map.of("chars", text.length()), Map.of(), ctx.ip(), null, false));
  }

  /** 分配销售 / 批量改销售（XS-04）：先锁客户行，按数据范围校验，再让 sales 模块补段（🔴D、🟡11） */
  @Transactional
  public Map<String, Object> assign(AdminContext ctx, List<Long> customerIds, Long salesId, String reason) {
    if (customerIds == null || customerIds.isEmpty()) throw new BizException(400, "CUSTOMER_IDS_EMPTY", "要选客户");
    if (customerIds.size() > 200) throw new BizException(400, "TOO_MANY_CUSTOMERS", "一次最多 200 个客户");
    if (salesId != null) {
      Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM staff WHERE id = ? AND status = 'ACTIVE'", Integer.class, salesId);
      if (n == null || n == 0) throw new BizException(400, "SALES_NOT_FOUND", "销售不存在或已停用");
    }
    List<Long> ids = customerIds.stream().distinct().sorted().toList();
    int changed = 0;
    for (Long cid : ids) {
      jdbc.query("SELECT c.id FROM customer c WHERE c.id = ? FOR UPDATE OF c", (rs, i) -> rs.getLong(1), cid);
      checkScope(ctx, cid);
      Object raw = jdbc.query("SELECT sales_id FROM customer WHERE id = ?", rs -> rs.next() ? rs.getObject(1) : null, cid);
      Long before = raw == null ? null : ((Number) raw).longValue();
      sales.newSegment(cid, salesId, "ADMIN");
      audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "客户资料", "customer", String.valueOf(cid), "改销售",
          Map.of("salesId", before == null ? "" : before), Map.of("salesId", salesId == null ? "" : salesId), Map.of(), ctx.ip(), reason, true));
      changed++;
    }
    return Map.of("changed", changed);
  }

  /** 离职交接（XS-07）：校验接手人在职，按 id 升序锁客户行，再让 sales 模块补段（🔴D、🟡11） */
  @Transactional
  public Map<String, Object> handover(AdminContext ctx, long fromStaff, long toStaff, String reason) {
    if (fromStaff == toStaff) throw new BizException(400, "SAME_STAFF", "交接双方不能是同一个人");
    if (reason == null || reason.strip().isEmpty()) throw new BizException(400, "REASON_REQUIRED", "交接要写原因");
    Integer active = jdbc.queryForObject("SELECT COUNT(*) FROM staff WHERE id=? AND status='ACTIVE'", Integer.class, toStaff);
    if (active == null || active == 0) throw new BizException(400, "STAFF_NOT_ACTIVE", "接手人不存在或已离职");
    List<Long> ids = jdbc.queryForList("SELECT id FROM customer WHERE sales_id = ? ORDER BY id", Long.class, fromStaff);
    for (Long cid : ids) {
      jdbc.query("SELECT c.id FROM customer c WHERE c.id = ? FOR UPDATE OF c", (rs, i) -> rs.getLong(1), cid);
      sales.newSegment(cid, toStaff, "HANDOVER");
    }
    LocalDateTime now = ClockConfig.utc(clock);
    jdbc.update("INSERT INTO customer_handover (from_staff, to_staff, customer_cnt, reason, created_by, created_at) VALUES (?,?,?,?,?,?)",
        fromStaff, toStaff, ids.size(), reason.strip(), ctx.staffId(), now);
    audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "客户资料", "customer_handover", String.valueOf(toStaff), "离职交接",
        Map.of("fromStaff", fromStaff), Map.of("toStaff", toStaff, "customers", ids.size()), Map.of(), ctx.ip(), reason.strip(), true));
    return Map.of("customers", ids.size(), "fromStaff", fromStaff, "toStaff", toStaff);
  }
}
