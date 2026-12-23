package app.crm.customer.internal;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.ApprovalCenter;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * IB 账号归属与默认上级（B2-6）。第 2 轮 🔴E：不再自建 promo_code 表，推广码沿用 ib 模块的 {@code PromoCodes}（码跟 IB 节点走）。
 * 🔴F：换归属先建 {@code MT_OWN} 审批单，IB-03 通过后才关旧段、开新段。
 */
@Service
public class IbPromoService {
  public static final String DEFAULT_PARENT_KEY = "IB_DEFAULT_PARENT";
  public static final String OWNER_TYPE = "MT_OWN";

  private final JdbcTemplate jdbc;
  private final Audit audit;
  private final ApprovalCenter approvals;
  private final Clock clock;

  private final app.crm.common.param.SysParams params;
  private final app.crm.ib.api.AccountAttrs attrs;

  public IbPromoService(JdbcTemplate jdbc, Audit audit, @Lazy ApprovalCenter approvals, Clock clock, app.crm.common.param.SysParams params,
      app.crm.ib.api.AccountAttrs attrs) {
    this.attrs = attrs;
    this.params = params;
    this.jdbc = jdbc;
    this.audit = audit;
    this.approvals = approvals;
    this.clock = clock;
  }

  private void requireIb(long ibId) {
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM ib_node WHERE id = ? AND status = 'ACTIVE'", Integer.class, ibId);
    if (n == null || n == 0) throw new BizException(404, "IB_NOT_FOUND", "IB 不存在或已暂停");
  }

  public String defaultParent() {
    List<String> v = jdbc.query("SELECT param_value FROM sys_param WHERE param_key = ?", (rs, i) -> rs.getString(1), DEFAULT_PARENT_KEY);
    return v.isEmpty() ? "" : v.get(0);
  }

  /** 默认上级：customerId（库里存的值，空串 = 没设）、customerNo、name（查不到是空串） */
  public Map<String, Object> defaultParentItem() {
    String v = defaultParent();
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("customerId", v);
    m.put("customerNo", "");
    m.put("name", "");
    if (!v.isEmpty()) {
      jdbc.query("SELECT customer_no, name FROM customer WHERE id = ?", rs -> {
        m.put("customerNo", rs.getString(1));
        m.put("name", rs.getString(2) == null ? "" : rs.getString(2));
      }, Long.parseLong(v));
    }
    return m;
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
    params.set(DEFAULT_PARENT_KEY, id == null ? "" : String.valueOf(id), ctx.staffId());
    audit.write(new Audit.Entry(Actor.staff(ctx.staffId(), ctx.name()), "IB 结构", "sys_param", DEFAULT_PARENT_KEY, "改默认上级",
        Map.of("value", defaultParent()), Map.of("value", id == null ? "" : id), Map.of(), ctx.ip(), reason, true));
  }

  /** 账号当前归属；没有段返回 null */
  public Map<String, Object> owner(long login) {
    List<Map<String, Object>> rows = jdbc.query(
        "SELECT o.login, o.ib_id, c.name AS ib_name, COALESCE(o.effective_from_mt5_utc, o.created_at), c.customer_no, n.promo_code FROM account_attr_log o"
            + " JOIN ib_node n ON n.id = o.ib_id"
            + " JOIN customer c ON c.id = n.customer_id WHERE o.login = ? AND o.effective_to_mt5_utc IS NULL",
        (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("login", rs.getLong(1));
          m.put("ibId", rs.getLong(2));
          m.put("ibName", rs.getString(3));
          m.put("effectiveFrom", String.valueOf(rs.getTimestamp(4).toLocalDateTime()));
          // 页面显示用客户号 / 推广码（PR #43 审查 🟡），ibId 只留给接口调用
          m.put("ibNo", rs.getString(5));
          m.put("ibPromoCode", rs.getString(6));
          return m;
        }, login);
    return rows.isEmpty() ? null : rows.get(0);
  }

  /**
   * 页面上填的新上级 → ib_node.id：先按 IB 本人的客户号（CustomerNo.normalize：分段、大小写、易混字符都认）找，再按推广码（存大写）找；都找不到 400 IB_NOT_FOUND。
   */
  public long resolveIb(String ref) {
    StringBuilder b = new StringBuilder();
    for (char ch : ref.strip().toCharArray()) if (ch != ' ' && ch != '-') b.append(Character.toUpperCase(ch));
    String key = b.toString();
    var no = app.crm.customer.api.CustomerNo.normalize(ref);
    if (no.isPresent()) {
      List<Long> byNo = jdbc.query("SELECT n.id FROM ib_node n JOIN customer c ON c.id = n.customer_id WHERE c.customer_no = ?", (rs, i) -> rs.getLong(1),
          no.get());
      if (!byNo.isEmpty()) return byNo.get(0);
    }
    List<Long> byPromo = jdbc.query("SELECT id FROM ib_node WHERE promo_code = ?", (rs, i) -> rs.getLong(1), key);
    if (!byPromo.isEmpty()) return byPromo.get(0);
    throw new app.crm.common.error.BizException(400, "IB_NOT_FOUND", "没有这个 IB：请填 IB 的客户号或推广码");
  }

  public List<Map<String, Object>> accountsOf(long ibId) {
    return jdbc.query("SELECT login, COALESCE(effective_from_mt5_utc, created_at) FROM account_attr_log WHERE ib_id = ? AND effective_to_mt5_utc IS NULL ORDER BY login",
        (rs, i) -> Map.of("login", rs.getLong(1), "effectiveFrom", String.valueOf(rs.getTimestamp(2).toLocalDateTime())), ibId);
  }

  /** 换上级 / 改单个账号归属（IB-02 发起）：只建审批单，IB-03 通过后才生效（🔴F） */
  @Transactional
  public Map<String, Object> assignOwner(AdminContext ctx, long login, long ibId, String reason) {
    requireIb(ibId);
    List<Long[]> acct = jdbc.query("SELECT login, customer_id FROM mt_account WHERE login = ?", (rs, i) -> new Long[] {rs.getLong(1), rs.getObject(2, Long.class)},
        login);
    if (acct.isEmpty()) throw new BizException(404, "ACCOUNT_NOT_FOUND", "交易账号不存在");
    Long owner = acct.get(0)[1];
    String why = reason == null ? "" : reason.strip();
    if (why.isEmpty()) throw new BizException(400, "REASON_REQUIRED", "换归属要写原因");
    jdbc.update("INSERT INTO ib_owner_request (login, ib_id, status, reason, created_by, created_at) VALUES (?,?,'PENDING',?,?,?)",
        login, ibId, why, ctx.staffId(), ClockConfig.utc(clock));
    long reqId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    Map<String, Object> before = owner(login);
    approvals.create(OWNER_TYPE, String.valueOf(reqId), "账号 " + login + " 归属改为 " + ibId + "（申请 " + reqId + "）",
        // customerId：发起时账号的主人（审批时先锁这位客户，再核对没变；规则 15 #29）
        "{\"login\":" + login + ",\"ibId\":" + ibId + ",\"customerId\":" + owner + "}", "STAFF", ctx.staffId(), ctx.name(),
        new Actor(Audit.ActorType.STAFF, ctx.staffId(), ctx.name()), ctx.ip());
    audit.write(new Audit.Entry(Actor.staff(ctx.staffId(), ctx.name()), "IB 结构", "account_attr_log", String.valueOf(login), "申请改账号归属",
        before == null ? Map.of() : Map.of("ibId", before.get("ibId")), Map.of("ibId", ibId), Map.of("request", reqId), ctx.ip(), why, true));
    return Map.of("status", "PENDING", "login", login);
  }

  /** 审批通过后真正写段（MtOwnerApprovalHandler 调，同一个事务） */
  public void applyOwner(long requestId, long login, long ibId) {
    LocalDateTime now = ClockConfig.utc(clock);
    // 第 5 批 B5-2：归属段改写 account_attr_log（ib 模块，生效时刻用 EffectiveTime.forReview），ib_account_owner 停写
    // 规则 14：申请单是 lockSubject 普通读的（快照早于加锁），先按"还在待审"条件改状态，改不到 = 已被别人处理，不写段
    if (jdbc.update("UPDATE ib_owner_request SET status='APPROVED', finished_at=? WHERE id=? AND status='PENDING'", now, requestId) == 0) {
      throw new BizException(409, "REQUEST_STATE", "这张归属申请已经不在待审状态");
    }
    attrs.reassign(login, ibId, "OWNER_REQUEST");
    audit.write(new Audit.Entry(Actor.system(), "IB 结构", "account_attr_log", String.valueOf(login), "改账号归属生效",
        Map.of(), Map.of("ibId", ibId), Map.of("request", requestId), null, null, true));
  }

  public void finishRequest(long requestId, String status) {
    jdbc.update("UPDATE ib_owner_request SET status=?, finished_at=? WHERE id=? AND status='PENDING'", status, ClockConfig.utc(clock), requestId);
  }
}
