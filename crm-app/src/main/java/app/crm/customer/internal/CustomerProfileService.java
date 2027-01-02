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
import java.util.Locale;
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
  /**
   * 待分配池的口径（B6-10 审查 🟡2，说明书 32 的 TZ-9）：没有销售、没被禁用。分配页列表（{@code unassigned=true}）和首页待办 {@code SALES_POOL}
   * 都走 {@link #poolCount} / 本条件，两边数字一样；数据范围照常叠加（只看名下 / 团队的人数不到池里的客户）。
   */
  static final String POOL = "c.sales_id IS NULL AND c.status <> 'DISABLED'";

  private final JdbcTemplate jdbc;
  private final Audit audit;
  private final SalesRules sales;
  private final Clock clock;
  /** 改销售、离职交接（写销售分配段，经生效时刻函数取时间；arch/EffectiveTimeOnlyTest 管，这个类不碰 EffectiveTime） */
  private final SalesAssignService assigns;

  private final app.crm.ib.api.IbLiaisons liaisons;

  /** 员工站内信（B6-10：E-33 转入销售、E-34 离职交接接手人） */
  private final app.crm.notify.api.Notices notices;

  public CustomerProfileService(JdbcTemplate jdbc, Audit audit, SalesRules sales, Clock clock, app.crm.ib.api.IbLiaisons liaisons,
      app.crm.notify.api.Notices notices, SalesAssignService assigns) {
    this.assigns = assigns;
    this.notices = notices;
    this.liaisons = liaisons;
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
    DataScope.Clause scope = ctx.scope("c.sales_id");
    List<Object> args = new ArrayList<>(scope.args());
    args.add(customerId);
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM customer c WHERE " + scope.sql() + " AND c.id = ?", Integer.class, args.toArray());
    if (n == null || n == 0) throw new BizException(404, "CUSTOMER_NOT_FOUND", "客户不存在");
  }

  /**
   * 打开档案 / 调档案接口时的数据范围检查（AC-31-02）：客户存在但不在范围里 → 单独事务记一条审计"越权访问"（接口、原因"不在数据范围"），
   * 再回和"不存在"一样的 404（不让人探出客户存在）。只在不开事务的读接口里用（{@link Audit#writeAlone} 借第二个连接，事务里不许调，约定第 33 条）；
   * 搜索只是搜不到，不记（AC-31-02）。
   */
  public void checkVisible(AdminContext ctx, long customerId, String api) {
    try {
      checkScope(ctx, customerId);
    } catch (BizException e) {
      Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE id = ?", Integer.class, customerId);
      if (exists != null && exists > 0) {
        audit.writeAlone(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), DENIED_CATEGORY, "customer", String.valueOf(customerId), "越权访问",
            null, null, Map.of("api", api, "why", "不在数据范围"), ctx.ip(), null, false));
      }
      throw e;
    }
  }

  /** 越权访问审计的类别：和权限点被拒（AdminInterceptor）同一个 */
  static final String DENIED_CATEGORY = "账号与权限";

  /** 夏令时结束那一小时整批 409 DST_SWITCHING（AC-12-51～54）：在开事务之前判（见 {@link SalesAssignService#dstFreeze}） */
  private void checkDst() {
    if (assigns.dstFreeze()) throw new BizException(409, "DST_SWITCHING", "夏令时切换中，请 09:00 后再批");
  }

  /** 现在是不是夏令时结束那一小时（前端把确认按钮置灰用；和后端拒的口径同一个，见 {@link SalesAssignService#dstFreeze}） */
  public boolean dstFreeze() {
    return assigns.dstFreeze();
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
    return list(ctx, q, status, tagId, hasFollowUp, null, null, null, size, after);
  }

  /** 兼容旧调用（不按"已认证"筛） */
  public Paging.Page<Map<String, Object>> list(AdminContext ctx, String q, String status, Long tagId, Boolean hasFollowUp, Long salesId,
      Boolean unassigned, Integer size, String after) {
    return list(ctx, q, status, tagId, hasFollowUp, salesId, unassigned, null, size, after);
  }

  /**
   * 列表：q（客户号 / 邮箱 / 姓名）、status、tagId、hasFollowUp、salesId（某位销售名下）、unassigned（待分配池：没有销售）。
   * 按 id 倒序；游标是"注册时间_id"（Paging.Cursor，后台第 2 批页面：原来回的是光 id，第 2 页带回去 400 BAD_PAGE），翻页只按 id 比。
   * 统计卡：verified = 筛选后已认证的人数（kyc_verified_at 不空）。行里带销售名、上级 IB 名、认证时间、最后登录、最近一次跟进。
   */
  public Paging.Page<Map<String, Object>> list(AdminContext ctx, String q, String status, Long tagId, Boolean hasFollowUp, Long salesId,
      Boolean unassigned, Boolean verified, Integer size, String after) {
    return list(ctx, q, status, tagId, hasFollowUp, salesId, unassigned, verified, null, null, null, size, after);
  }

  /**
   * 第 6 批 B6-9（说明书 35 LB-2、AC-35-06 L1）：按注册时间（{@code c.created_at}，UTC）筛。span / from / to 都空 = 不按时间筛
   * （待分配池、销售跟进也调这个接口，不能悄悄变成近 30 天）；客户列表页总是显式发 span（默认 30d）。规则见 {@link app.crm.common.web.DayRange}
   * （"全部" = 最近 12 个月、自定义最长 12 个月）。索引以 EXPLAIN 实测（测试库，数据很少，2026-12-21）为准：不带名下 / 团队范围走 {@code idx_customer_created}，
   * 带名下范围走 {@code idx_customer_sales} 再排序（{@code (sales_id, created_at, id)} 复合索引主会话记进待统一修复）。
   */
  public Paging.Page<Map<String, Object>> list(AdminContext ctx, String q, String status, Long tagId, Boolean hasFollowUp, Long salesId,
      Boolean unassigned, Boolean verified, String span, String from, String to, Integer size, String after) {
    return list(ctx, q, status, tagId, hasFollowUp, salesId, unassigned, verified, span, from, to, null, size, after);
  }

  /** 客户列表的新筛选（crm-proto-gap-2 H6，原型 customers）：来源（注册来源 ref_source）、国家（两位代码）、上级 IB（客户号，精确） */
  public record MoreFilter(String source, String country, String parentIb, Boolean badPromo) {
    public MoreFilter(String source, String country, String parentIb) {
      this(source, country, parentIb, null);
    }
  }

  /** 注册来源的取值（{@link app.crm.customer.api.Customers} 的 REF_*） */
  static final java.util.Set<String> SOURCES = java.util.Set.of(app.crm.customer.api.Customers.REF_LINK, app.crm.customer.api.Customers.REF_CODE,
      app.crm.customer.api.Customers.REF_NATURAL, app.crm.customer.api.Customers.REF_INVITE);

  /** 入金到账（和资金记录、出金风险标记"近 24 小时入金"同一口径：DEPOSIT 的 RECEIVED / DONE；已冲正的不算） */
  static final String FUNDED = "EXISTS (SELECT 1 FROM fund_tx d WHERE d.customer_id = c.id AND d.type = 'DEPOSIT' AND d.status IN ('RECEIVED','DONE'))";

  /**
   * crm-proto-gap-2 H6（原型 customers）：再加 来源 / 国家 / 上级 IB 三个筛选；统计卡加 今日新增（注册在服务器今天）、已入金（有到账入金的人数）、
   * 钱包余额合计（主钱包）；行里加 MT5 账号数、钱包余额（主钱包）。统计和总数一样：按筛完的全部行算、不受翻页影响、只算数据范围里的（销售只算名下）。
   * 坏值（来源不认识、国家不是两位字母、上级 IB 客户号超过 32 个字）回 400 {@code BAD_FILTER}。
   */
  public Paging.Page<Map<String, Object>> list(AdminContext ctx, String q, String status, Long tagId, Boolean hasFollowUp, Long salesId,
      Boolean unassigned, Boolean verified, String span, String from, String to, MoreFilter extra, Integer size, String after) {
    app.crm.common.web.DayRange range = app.crm.common.web.DayRange.ofOptional(span, from, to, clock);
    Paging p = Paging.of(size, after);
    Long before = p.after() == null ? null : p.after().id();
    StringBuilder where = new StringBuilder(" WHERE 1=1");
    List<Object> args = new ArrayList<>();
    DataScope.Clause scope = ctx.scope("c.sales_id");
    where.append(" AND ").append(scope.sql());
    args.addAll(scope.args());
    if (q != null && !q.isBlank()) {
      String key = q.strip();
      if (key.contains("@")) {
        // crm-batch-b#1（遗留 客户与门户 B2，验收 N2.6，Amos 01-01 定"要"）：带 @ 的按邮箱完整匹配（不区分大小写、不模糊）；
        // 仍在上面的数据范围里（看不到的客户按不存在），列表里邮箱照旧打码
        where.append(" AND c.email_lc = ?");
        args.add(key.toLowerCase(Locale.ROOT));
      } else {
        // 🟢4：客户号精确；姓名只做前缀；crm-batch-b#1 加注册时用的推广码（完整，去空格、横杠，不区分大小写，和 IB 列表同一个规范）
        where.append(" AND (c.customer_no = ? OR c.name LIKE ?" + app.crm.common.web.Like.ESCAPE + " OR c.promo_code = ?)");
        // 客户号先规范化（小写、全角、分段空格、O/I/L 都认，crm-regression-fix-b#1 第 5 项）；认不出就按原样比（旧号、半截号查不到也不报错）
        args.add(app.crm.customer.api.CustomerNo.normalize(key).orElse(key));
        // 姓名里的 % _ 按字面找（crm-accept-fix#1 🟢1：以前搜 "%" 等于不筛、"_" 匹配任意一个字）
        args.add(app.crm.common.web.Like.escape(key) + "%");
        args.add(key.replace(" ", "").replace("-", "").toUpperCase(Locale.ROOT));
      }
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
    if (Boolean.TRUE.equals(unassigned)) where.append(" AND ").append(POOL);
    if (range != null) {
      where.append(" AND c.created_at >= ? AND c.created_at < ?");
      args.add(range.startUtc());
      args.add(range.endUtc());
    }
    // AC-35-05：按"已认证"筛（kyc_verified_at 不空；false = 还没认证）
    if (Boolean.TRUE.equals(verified)) where.append(" AND c.kyc_verified_at IS NOT NULL");
    else if (Boolean.FALSE.equals(verified)) where.append(" AND c.kyc_verified_at IS NULL");
    moreFilterSql(extra, where, args);
    // 总数、统计卡不受游标影响：游标条件最后拼、只进取这一页的查询（原来带着游标数，第 2 页的"共 N 条"会变少）
    List<Object> countArgs = new ArrayList<>(args);
    String countWhere = where.toString();
    if (before != null) {
      where.append(" AND c.id < ?");
      args.add(before);
    }
    Integer total = jdbc.queryForObject("SELECT COUNT(*) FROM customer c" + countWhere, Integer.class, countArgs.toArray());
    Integer verifiedCnt = jdbc.queryForObject("SELECT COUNT(*) FROM customer c" + countWhere + " AND c.kyc_verified_at IS NOT NULL", Integer.class,
        countArgs.toArray());
    // H6：今日新增（注册时间落在服务器今天）、已入金人数、主钱包余额合计，和总数同一个筛选
    java.time.Instant now = clock.instant();
    java.time.LocalDate today = app.crm.common.time.ServerTime.serverDay(now);
    List<Object> statArgs = new ArrayList<>();
    statArgs.add(LocalDateTime.ofInstant(app.crm.common.time.ServerTime.dayStartUtc(today), java.time.ZoneOffset.UTC));
    statArgs.add(LocalDateTime.ofInstant(app.crm.common.time.ServerTime.dayEndUtc(today), java.time.ZoneOffset.UTC));
    statArgs.addAll(countArgs);
    Map<String, Object> agg = jdbc.queryForMap("SELECT COALESCE(SUM(c.created_at >= ? AND c.created_at < ?), 0) AS today_new, COALESCE(SUM(" + FUNDED + "), 0) AS funded,"
        + " COALESCE(SUM((SELECT w.balance FROM wallet w WHERE w.customer_id = c.id AND w.kind = 'MAIN')), 0) AS wallet_sum FROM customer c" + countWhere,
        statArgs.toArray());
    List<Object> pageArgs = new ArrayList<>(args);
    pageArgs.add(p.size() + 1);
    List<Map<String, Object>> items = jdbc.query(
        "SELECT c.id, c.customer_no, c.email, c.name, c.country_code, c.status, c.sales_id, c.created_at,"
            + " c.ref_source, c.kyc_verified_at, c.last_login_at, s.name AS sales_name, pc.name AS parent_ib_name, pc.customer_no AS parent_ib_no,"
            + " (SELECT GROUP_CONCAT(t.name ORDER BY t.name) FROM customer_tag_link l JOIN customer_tag t ON t.id = l.tag_id WHERE l.customer_id = c.id) AS tags,"
            + " (SELECT f.content FROM customer_follow_up f WHERE f.customer_id = c.id ORDER BY f.created_at DESC, f.id DESC LIMIT 1) AS last_fu,"
            + " (SELECT MAX(f.created_at) FROM customer_follow_up f WHERE f.customer_id = c.id) AS last_fu_at,"
            + " (SELECT COUNT(*) FROM mt_account a WHERE a.customer_id = c.id) AS mt_accounts,"
            + " (SELECT w.balance FROM wallet w WHERE w.customer_id = c.id AND w.kind = 'MAIN') AS wallet_balance"
            + " FROM customer c LEFT JOIN staff s ON s.id = c.sales_id LEFT JOIN customer pc ON pc.id = c.parent_ib_id" + where + " ORDER BY c.id DESC LIMIT ?",
        (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong("id"));
          m.put("customerNo", rs.getString("customer_no"));
          m.put("email", maskEmail(rs.getString("email")));
          m.put("name", rs.getString("name"));
          m.put("countryCode", rs.getString("country_code"));
          m.put("status", rs.getString("status"));
          m.put("salesId", rs.getObject("sales_id"));
          m.put("tags", rs.getString("tags") == null ? List.of() : List.of(rs.getString("tags").split(",")));
          m.put("createdAt", String.valueOf(rs.getTimestamp("created_at").toLocalDateTime()));
          m.put("refSource", rs.getString("ref_source"));
          m.put("salesName", rs.getString("sales_name"));
          m.put("parentIbName", rs.getString("parent_ib_name"));
          m.put("parentIbNo", rs.getString("parent_ib_no"));
          m.put("kycVerifiedAt", time(rs.getTimestamp("kyc_verified_at")));
          m.put("lastLoginAt", time(rs.getTimestamp("last_login_at")));
          m.put("lastFollowUp", app.crm.common.text.WalletMask.mask(rs.getString("last_fu")));
          m.put("lastFollowUpAt", time(rs.getTimestamp("last_fu_at")));
          m.put("mtAccounts", rs.getLong("mt_accounts"));
          java.math.BigDecimal bal = rs.getBigDecimal("wallet_balance");
          m.put("walletBalance", (bal == null ? java.math.BigDecimal.ZERO : bal).setScale(2, java.math.RoundingMode.UNNECESSARY).toPlainString());
          return m;
        }, pageArgs.toArray());
    boolean more = items.size() > p.size();
    List<Map<String, Object>> pageItems = more ? items.subList(0, p.size()) : items;
    String next = null;
    if (more && !pageItems.isEmpty()) {
      Map<String, Object> last = pageItems.get(pageItems.size() - 1);
      next = new Paging.Cursor(LocalDateTime.parse((String) last.get("createdAt")), ((Number) last.get("id")).longValue()).encode();
    }
    Map<String, Object> stats = new LinkedHashMap<>();
    stats.put("verified", verifiedCnt == null ? 0 : verifiedCnt);
    // 界面改版 PR2（后端展示项第 2 节）：认证通过率 = 已认证数 ÷ 总数（同一数据范围、同一筛选），一位小数的百分数；总数 0 → null（页面"—"）
    stats.put("verifiedRate", app.crm.common.metrics.DisplayMetrics.ratePct(verifiedCnt == null ? 0 : verifiedCnt, total == null ? 0 : total));
    stats.put("todayNew", ((Number) agg.get("today_new")).longValue());
    stats.put("funded", ((Number) agg.get("funded")).longValue());
    stats.put("walletSum", new java.math.BigDecimal(String.valueOf(agg.get("wallet_sum"))).setScale(2, java.math.RoundingMode.UNNECESSARY).toPlainString());
    // B6-9：按时间段查时回实际的服务器日起止，页面写"x 至 y（服务器日期）"
    if (range != null) {
      stats.put("from", range.from() == null ? null : range.from().toString());
      stats.put("to", range.to().toString());
    }
    return new Paging.Page<>(pageItems, total == null ? 0 : total, p.size(), next, stats);
  }

  /** H6 的三个筛选拼进 where（参数追加进 args）；坏值 400 BAD_FILTER */
  /**
   * 上级 IB 筛选：上级是这个客户号的客户。customer.parent_ib_id 存的是上级的<b>客户 id</b>（不是 ib_node.id），所以和 customer.id 比；
   * 写成一整句（不拼在 AND 后面）让 ParentIbIdSpaceTest 解析得了、核得到两边是同一种 id
   */
  static final String BY_PARENT_IB_NO = "SELECT k.id FROM customer k JOIN customer x ON x.id = k.parent_ib_id WHERE x.customer_no = ?";

  static void moreFilterSql(MoreFilter f, StringBuilder where, List<Object> args) {
    if (f == null) return;
    String src = f.source() == null ? "" : f.source().strip();
    if (!src.isEmpty()) {
      if (!SOURCES.contains(src)) throw new app.crm.common.error.BizException(400, "BAD_FILTER", "来源只能是推广链接、推广码、自然流量、IB 邀请");
      where.append(" AND c.ref_source = ?");
      args.add(src);
    }
    String cc = f.country() == null ? "" : f.country().strip();
    if (!cc.isEmpty()) {
      if (!cc.matches("[A-Za-z]{2}")) throw new app.crm.common.error.BizException(400, "BAD_FILTER", "国家填两位字母代码，例如 TH");
      where.append(" AND c.country_code = ?");
      args.add(cc.toUpperCase(java.util.Locale.ROOT));
    }
    String ib = f.parentIb() == null ? "" : f.parentIb().strip();
    if (!ib.isEmpty()) {
      if (ib.length() > 32) throw new app.crm.common.error.BizException(400, "BAD_FILTER", "上级 IB 填客户号");
      where.append(" AND c.id IN (").append(BY_PARENT_IB_NO).append(")");
      args.add(ib);
    }
    // crm-proto-gap-2 新 13：注册时填了无效推广码的
    if (Boolean.TRUE.equals(f.badPromo())) where.append(" AND c.bad_promo_reason IS NOT NULL");
  }

  /** 待分配池人数（首页待办 SALES_POOL 用）：和列表 unassigned=true 同一个条件、同一个数据范围 */
  public long poolCount(AdminContext ctx) {
    DataScope.Clause scope = ctx.scope("c.sales_id");
    Long n = jdbc.queryForObject("SELECT COUNT(*) FROM customer c WHERE " + scope.sql() + " AND " + POOL, Long.class, scope.args().toArray());
    return n == null ? 0 : n;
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
    checkVisible(ctx, id, "GET /api/admin/customers/{id}");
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
      // crm-proto-gap-2 新 13：注册时手填、但无效的推广码原文和原因（只在后台看）
      m.put("badPromoCode", rs.getString("bad_promo_code"));
      m.put("badPromoReason", rs.getString("bad_promo_reason"));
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
    // 上级 IB 显示名字 + 客户号（PR #43 审查 🟡：不再给人看 ib_node 的内部 id）。
    // B223：customer.parent_ib_id 存的是上级 IB 的<b>客户 id</b>，直接连 customer；以前拿它连 ib_node.id，会把 ib_node.id 碰巧相等的另一位 IB
    // （可能在数据范围外）的姓名、客户号显示成上级。上级的客户 id 也不再回给前端（前端按 parentIbNo 判断有没有上级）。
    Object parentCustomerId = c.remove("parentIbId");
    List<String[]> parent = parentCustomerId == null ? List.of()
        : jdbc.query("SELECT pc.name, pc.customer_no FROM customer pc WHERE pc.id = ?", (rs, i) -> new String[] {rs.getString(1), rs.getString(2)},
            parentCustomerId);
    c.put("parentIbName", parent.isEmpty() ? null : parent.get(0)[0]);
    c.put("parentIbNo", parent.isEmpty() ? null : parent.get(0)[1]);
    c.put("ibId", jdbc.query("SELECT id FROM ib_node WHERE customer_id = ?", rs -> rs.next() ? rs.getLong(1) : null, id));
    c.put("ibPromoCode", jdbc.query("SELECT promo_code FROM ib_node WHERE customer_id = ?", rs -> rs.next() ? rs.getString(1) : null, id));
    if (!ctx.has("KH-02")) c.put("email", maskEmail((String) c.get("email")));
    c.put("tags", jdbc.query("SELECT t.id, t.name FROM customer_tag_link l JOIN customer_tag t ON t.id = l.tag_id WHERE l.customer_id = ? ORDER BY t.name",
        (rs, i) -> Map.of("id", rs.getLong(1), "name", rs.getString(2)), id));
    c.put("followUps", followUps(id));
    // KH-15（看客户的交易账号，31 §2）：没有的员工，交易账号和 MT5 侧改动这两块整块不回（只守接口入口 KH-01 不够）
    if (!ctx.has("KH-15")) return c;
    c.put("accounts", jdbc.query("SELECT login, group_name, leverage, status FROM mt_account WHERE customer_id = ? ORDER BY login",
        (rs, i) -> Map.of("login", rs.getLong(1), "group", rs.getString(2), "leverage", rs.getInt(3), "status", rs.getString(4)), id));
    // AC-15-02：近 30 天 MT5 侧直接改了这位客户账号的（同步发现的外部改动，mt_change.source = MT5），档案顶上黄条；最多 5 条
    c.put("mt5Changes", jdbc.query("SELECT ch.login, ch.kind, ch.before_value, ch.after_value, ch.detected_at FROM mt_change ch"
        + " JOIN mt_account a ON a.login = ch.login WHERE a.customer_id = ? AND ch.source = 'MT5' AND ch.detected_at >= ?"
        + " ORDER BY ch.detected_at DESC, ch.id DESC LIMIT 5", (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("login", rs.getLong(1));
          m.put("kind", rs.getString(2));
          m.put("before", rs.getString(3));
          m.put("after", rs.getString(4));
          m.put("detectedAt", time(rs.getTimestamp(5)));
          return m;
        }, id, ClockConfig.utc(clock).minusDays(30)));
    return c;
  }

  /** 登录记录保留天数（流程 20 客户档案：保留 180 天）：接口只回这段时间里的 */
  public static final int LOGIN_LOG_DAYS = 180;

  /**
   * 客户档案"登录记录"块（B6-11a，KH-08；原型 内部后台.html 第 1399 行）：门户登录的时刻（服务器时间）、IP、成功 / 失败和原因，按时间倒序、游标翻页，
   * 只回最近 {@link #LOGIN_LOG_DAYS} 天。"设备"按登录时的 User-Agent 记（crm-batch-b#1，V80 之前的记录是空）；"国家 / 地区"没存，回 null（Amos 01-01 定：接了 CDN 再用 CDN 给的地区）。
   * 能不能看这位客户由调用方先核（{@link #checkVisible}）。
   */
  public app.crm.common.web.Paging.Page<Map<String, Object>> loginLogs(long customerId, app.crm.common.web.Paging p) {
    java.time.LocalDateTime since = ClockConfig.utc(clock).minusDays(LOGIN_LOG_DAYS);
    Long total = jdbc.queryForObject("SELECT COUNT(*) FROM customer_login_log l WHERE l.customer_id = ? AND l.at_utc >= ?", Long.class, customerId, since);
    List<Object> args = new java.util.ArrayList<>(List.of(customerId, since));
    String keyset = p.keyset(LOGIN_CURSOR, false, args);
    args.add(p.fetch());
    List<app.crm.common.web.Paging.Cursor> cursors = new java.util.ArrayList<>();
    List<Map<String, Object>> items = jdbc.query("SELECT l.id, l.at_utc, l.ip, l.device, l.ok, l.reason FROM customer_login_log l WHERE l.customer_id = ? AND l.at_utc >= ?"
        + keyset + " ORDER BY l.at_utc DESC, l.id DESC LIMIT ?", (rs, i) -> {
          java.time.LocalDateTime at = rs.getTimestamp("at_utc").toLocalDateTime();
          cursors.add(new app.crm.common.web.Paging.Cursor(at, rs.getLong("id")));
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("at", app.crm.common.time.ServerTime.toWall(at.toInstant(java.time.ZoneOffset.UTC))
              .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
          m.put("ip", rs.getString("ip"));
          m.put("country", null);
          m.put("device", rs.getString("device"));
          m.put("ok", rs.getBoolean("ok"));
          m.put("reason", rs.getString("reason"));
          return m;
        }, args.toArray());
    String next = null;
    if (items.size() > p.size()) {
      items = new java.util.ArrayList<>(items.subList(0, p.size()));
      next = cursors.get(p.size() - 1).encode();
    }
    return new app.crm.common.web.Paging.Page<>(items, total == null ? 0 : total, p.size(), next, Map.of());
  }

  static final app.crm.common.web.Paging.CursorCols LOGIN_CURSOR = new app.crm.common.web.Paging.CursorCols("customer_login_log", "l", "at_utc", "id");

  public List<Map<String, Object>> followUps(long customerId) {
    return jdbc.query("SELECT f.id, f.staff_id, s.name AS staff_name, f.content, f.created_at FROM customer_follow_up f"
        + " LEFT JOIN staff s ON s.id = f.staff_id WHERE f.customer_id = ? ORDER BY f.created_at DESC, f.id DESC",
        (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong(1));
          m.put("staffId", rs.getObject(2));
          m.put("staffName", rs.getString(3));
          m.put("content", app.crm.common.text.WalletMask.mask(rs.getString(4)));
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

  /** 兼容旧调用：不核对改前的销售（事务在 {@link SalesAssignService} 上） */
  public Map<String, Object> assign(AdminContext ctx, List<Long> customerIds, Long salesId, String reason) {
    return assign(ctx, customerIds, salesId, reason, null);
  }

  /** 分配销售 / 批量改销售（XS-04），见 {@link SalesAssignService#assign} */
  public Map<String, Object> assign(AdminContext ctx, List<Long> customerIds, Long salesId, String reason, Map<Long, Long> expectedSales) {
    checkDst();
    return assigns.assign(ctx, customerIds, salesId, reason, expectedSales);
  }

  /** 离职交接（XS-07），见 {@link SalesAssignService#handover} */
  public Map<String, Object> handover(AdminContext ctx, long fromStaff, long toStaff, String reason) {
    checkDst();
    return assigns.handover(ctx, fromStaff, toStaff, reason);
  }

  /**
   * 离职交接的核对清单（AC-12-54、R-12-11）：确认之前列出名下客户数、作为对接销售的 IB 数（B5-9 起有，{@code ib_node.liaison_sales_id}）。
   * 未完成跟进数：跟进的完成状态库里还没有列，这里回 null，页面写"还没有这项数据"。
   */
  public Map<String, Object> handoverPreview(long fromStaff) {
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE sales_id = ?", Integer.class, fromStaff);
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("customers", n == null ? 0 : n);
    m.put("ibs", liaisons.countOf(fromStaff));
    m.put("openFollowUps", null);
    m.put("dstFreeze", dstFreeze());
    return m;
  }
}
