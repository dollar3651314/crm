package app.crm.customer.internal;

import app.crm.admin.api.AdminContext;
import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.web.DataScope;
import app.crm.common.web.Paging;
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

  public CustomerProfileService(JdbcTemplate jdbc, Audit audit) {
    this.jdbc = jdbc;
    this.audit = audit;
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

  /** 列表：q（客户号 / 邮箱 / 姓名）、status、tagId、hasFollowUp；分页用页码（后台列表，量不大） */
  public Paging.Page<Map<String, Object>> list(AdminContext ctx, String q, String status, Long tagId, Boolean hasFollowUp, Integer size,
      String after) {
    Paging p = Paging.of(size, after);
    Long before = p.after() == null ? null : p.after().id();
    StringBuilder where = new StringBuilder(" WHERE 1=1");
    List<Object> args = new ArrayList<>();
    DataScope.Clause scope = ctx.dataScope().clause("c.sales_id", ctx.staffId(), null);
    where.append(" AND ").append(scope.sql());
    args.addAll(scope.args());
    if (before != null) {
      where.append(" AND c.id < ?");
      args.add(before);
    }
    if (q != null && !q.isBlank()) {
      where.append(" AND (c.customer_no LIKE ? OR c.email_lc LIKE ? OR c.name LIKE ?)");
      String like = "%" + q.strip() + "%";
      args.add(like);
      args.add(like);
      args.add(like);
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
    Integer total = jdbc.queryForObject("SELECT COUNT(*) FROM customer c" + where, Integer.class, args.toArray());
    List<Object> pageArgs = new ArrayList<>(args);
    pageArgs.add(p.size() + 1);
    List<Map<String, Object>> items = jdbc.query(
        "SELECT c.id, c.customer_no, c.email, c.name, c.country_code, c.status, c.sales_id, c.parent_ib_id, c.created_at,"
            + " (SELECT GROUP_CONCAT(t.name ORDER BY t.name) FROM customer_tag_link l JOIN customer_tag t ON t.id = l.tag_id WHERE l.customer_id = c.id) AS tags"
            + " FROM customer c" + where + " ORDER BY c.id DESC LIMIT ?",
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
          return m;
        }, pageArgs.toArray());
    Map<String, Object> out = new LinkedHashMap<>();
    boolean more = items.size() > p.size();
    List<Map<String, Object>> pageItems = more ? items.subList(0, p.size()) : items;
    String next = more && !pageItems.isEmpty() ? String.valueOf(((Number) pageItems.get(pageItems.size() - 1).get("id")).longValue()) : null;
    return new Paging.Page<>(pageItems, total == null ? 0 : total, p.size(), next, Map.of());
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
      return m;
    }, id);
    if (c == null) throw new BizException(404, "CUSTOMER_NOT_FOUND", "客户不存在");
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
    LocalDateTime now = LocalDateTime.now();
    for (Long tagId : tagIds) {
      jdbc.update("INSERT IGNORE INTO customer_tag_link (customer_id, tag_id, created_at, created_by) VALUES (?,?,?,?)", customerId, tagId, now, ctx.staffId());
    }
    audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "客户", "customer", String.valueOf(customerId), "打标签",
        Map.of(), Map.of("tagIds", tagIds), Map.of(), ctx.ip(), null, false));
  }

  @Transactional
  public void removeTag(AdminContext ctx, long customerId, long tagId) {
    checkScope(ctx, customerId);
    jdbc.update("DELETE FROM customer_tag_link WHERE customer_id = ? AND tag_id = ?", customerId, tagId);
    audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "客户", "customer", String.valueOf(customerId), "去标签",
        Map.of("tagId", tagId), Map.of(), Map.of(), ctx.ip(), null, false));
  }

  @Transactional
  public void addFollowUp(AdminContext ctx, long customerId, String content) {
    checkScope(ctx, customerId);
    String text = content == null ? "" : content.strip();
    if (text.isEmpty()) throw new BizException(400, "FOLLOW_UP_EMPTY", "跟进内容不能为空");
    if (text.length() > 2000) throw new BizException(400, "FOLLOW_UP_TOO_LONG", "跟进内容最多 2000 字");
    jdbc.update("INSERT INTO customer_follow_up (customer_id, staff_id, content, created_at) VALUES (?,?,?,?)",
        customerId, ctx.staffId(), text, LocalDateTime.now());
    audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "客户", "customer", String.valueOf(customerId), "写跟进",
        Map.of(), Map.of("chars", text.length()), Map.of(), ctx.ip(), null, false));
  }

  /** 分配销售 / 批量改销售（XS-04）：写 customer.sales_id，并给每个客户补一段归属流水 */
  @Transactional
  public Map<String, Object> assign(AdminContext ctx, List<Long> customerIds, Long salesId, String reason) {
    if (customerIds == null || customerIds.isEmpty()) throw new BizException(400, "CUSTOMER_IDS_EMPTY", "要选客户");
    if (customerIds.size() > 200) throw new BizException(400, "TOO_MANY_CUSTOMERS", "一次最多 200 个客户");
    if (salesId != null) {
      Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM staff WHERE id = ? AND status = 'ACTIVE'", Integer.class, salesId);
      if (n == null || n == 0) throw new BizException(400, "SALES_NOT_FOUND", "销售不存在或已停用");
    }
    LocalDateTime now = LocalDateTime.now();
    int changed = 0;
    for (Long cid : customerIds) {
      Object raw = jdbc.query("SELECT sales_id FROM customer WHERE id = ?", rs -> rs.next() ? rs.getObject(1) : null, cid);
      Long before = raw == null ? null : ((Number) raw).longValue();
      int n = jdbc.update("UPDATE customer SET sales_id = ?, updated_by_type = 'STAFF', updated_by = ?, updated_at = ? WHERE id = ?", salesId, ctx.staffId(), now, cid);
      if (n == 0) continue;
      jdbc.update("UPDATE sales_assignment_log SET effective_to_mt5_utc = ? WHERE customer_id = ? AND effective_to_mt5_utc IS NULL", now, cid);
      jdbc.update("INSERT INTO sales_assignment_log (customer_id, sales_id, source, effective_from_server, effective_from_offset, created_at) VALUES (?,?,?,?,?,?)",
          cid, salesId, "ADMIN", now.toLocalDate().toString(), 0, now);
      audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "客户", "customer", String.valueOf(cid), "改销售",
          Map.of("salesId", before == null ? "" : before), Map.of("salesId", salesId == null ? "" : salesId), Map.of(), ctx.ip(), reason, true));
      changed++;
    }
    return Map.of("changed", changed);
  }

  /** 离职交接（XS-07）：把 fromStaff 名下所有客户转给 toStaff，记一行交接单 */
  @Transactional
  public Map<String, Object> handover(AdminContext ctx, long fromStaff, long toStaff, String reason) {
    if (fromStaff == toStaff) throw new BizException(400, "SAME_STAFF", "交接双方不能是同一个人");
    if (reason == null || reason.strip().isEmpty()) throw new BizException(400, "REASON_REQUIRED", "交接要写原因");
    LocalDateTime now = LocalDateTime.now();
    List<Long> ids = jdbc.queryForList("SELECT id FROM customer WHERE sales_id = ?", Long.class, fromStaff);
    for (Long cid : ids) {
      jdbc.update("UPDATE customer SET sales_id = ?, updated_by_type = 'STAFF', updated_by = ?, updated_at = ? WHERE id = ?", toStaff, ctx.staffId(), now, cid);
      jdbc.update("UPDATE sales_assignment_log SET effective_to_mt5_utc = ? WHERE customer_id = ? AND effective_to_mt5_utc IS NULL", now, cid);
      jdbc.update("INSERT INTO sales_assignment_log (customer_id, sales_id, source, effective_from_server, effective_from_offset, created_at) VALUES (?,?,?,?,?,?)",
          cid, toStaff, "HANDOVER", now.toLocalDate().toString(), 0, now);
    }
    jdbc.update("INSERT INTO customer_handover (from_staff, to_staff, customer_cnt, reason, created_by, created_at) VALUES (?,?,?,?,?,?)",
        fromStaff, toStaff, ids.size(), reason.strip(), ctx.staffId(), now);
    audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "客户", "customer_handover", String.valueOf(toStaff), "离职交接",
        Map.of("fromStaff", fromStaff), Map.of("toStaff", toStaff, "customers", ids.size()), Map.of(), ctx.ip(), reason.strip(), true));
    return Map.of("customers", ids.size(), "fromStaff", fromStaff, "toStaff", toStaff);
  }
}
