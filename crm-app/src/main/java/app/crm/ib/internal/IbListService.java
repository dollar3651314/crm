package app.crm.ib.internal;

import app.crm.common.error.BizException;
import app.crm.common.web.Paging;
import app.crm.customer.api.CustomerNo;
import app.crm.ib.api.IbTrees;
import app.crm.ib.api.ReviewScopeOps;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 后台 IB 列表和详情下钻（第 5 批 B5-7；说明书 R-10-01～R-10-04）：只读、普通读。页面只认 IB 本人的客户号，不给 ib_node 内部 id（同 PR #43 审查）。
 * 本月手数、本月返佣两列和"单独挂靠"的第二种情况（这个 IB 的客户有账号挂到别处）还没做，进《待统一修复清单》。
 */
@Service
public class IbListService {
  static final Paging.CursorCols CURSOR = new Paging.CursorCols("ib_node", "n", "created_at", "id");
  static final Paging.CursorCols CUSTOMER_CURSOR = new Paging.CursorCols("customer", "c", "created_at", "id");

  private final JdbcTemplate jdbc;
  private final IbTrees trees;
  private final ReviewScopeOps scopes;
  private final java.time.Clock clock;

  public IbListService(JdbcTemplate jdbc, IbTrees trees, ReviewScopeOps scopes, java.time.Clock clock) {
    this.jdbc = jdbc;
    this.trees = trees;
    this.scopes = scopes;
    this.clock = clock;
  }

  private static final String ROW = "SELECT n.id, n.created_at, c.customer_no, c.name, n.level, n.status, c.status AS customer_status, n.promo_code, pc.customer_no AS parent_no,"
      + " pc.name AS parent_name, p.name AS plan_name, s.name AS sales_name,"
      + " (SELECT COUNT(*) FROM customer d WHERE d.parent_ib_id = n.customer_id AND NOT EXISTS (SELECT 1 FROM ib_node k WHERE k.customer_id = d.id)) AS customers,"
      + " (SELECT COUNT(*) FROM ib_node k WHERE k.parent_ib_id = n.id) AS sub_ibs"
      + " FROM ib_node n JOIN customer c ON c.id = n.customer_id LEFT JOIN ib_node pn ON pn.id = n.parent_ib_id LEFT JOIN customer pc ON pc.id = pn.customer_id"
      + " LEFT JOIN rebate_plan p ON p.id = n.plan_id LEFT JOIN staff s ON s.id = c.sales_id";

  /** 客户被禁用期间这个 IB 实际停着（推广码失效、门户登不上，crm-regression-fix-b#1 第 10 项）：列表显示真实状态，不显示 ib_node 上的"正常" */
  static final String CUSTOMER_DISABLED = "CUSTOMER_DISABLED";

  /** 列表上的状态：IB 本身停用 → SUSPENDED；IB 正常但客户被禁用 → CUSTOMER_DISABLED；其余照 ib_node */
  static String shownStatus(String node, String customer) {
    if ("SUSPENDED".equals(node)) return node;
    return app.crm.customer.api.Customers.DISABLED.equals(customer) ? CUSTOMER_DISABLED : node;
  }

  private static Map<String, Object> row(java.sql.ResultSet rs) throws java.sql.SQLException {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("id", rs.getLong("id"));
    m.put("at", rs.getObject("created_at", LocalDateTime.class));
    m.put("ibNo", rs.getString("customer_no"));
    m.put("name", rs.getString("name"));
    m.put("level", rs.getInt("level"));
    m.put("status", shownStatus(rs.getString("status"), rs.getString("customer_status")));
    m.put("promoCode", rs.getString("promo_code"));
    m.put("parentNo", rs.getString("parent_no"));
    m.put("parentName", rs.getString("parent_name"));
    m.put("plan", rs.getString("plan_name"));
    m.put("customers", rs.getLong("customers"));
    m.put("subIbs", rs.getLong("sub_ibs"));
    m.put("sales", rs.getString("sales_name"));
    return m;
  }

  /** 一页（游标翻页，按成为 IB 的先后倒序）；where 是调用方拼好的条件（参数在 args） */
  private Paging.Page<Map<String, Object>> page(String where, List<Object> args, Integer size, String after) {
    Paging pg = Paging.of(size, after);
    Long total = jdbc.queryForObject("SELECT COUNT(*) FROM ib_node n JOIN customer c ON c.id = n.customer_id" + where, Long.class, args.toArray());
    List<Object> pageArgs = new ArrayList<>(args);
    String keyset = pg.keyset(CURSOR, false, pageArgs);
    pageArgs.add(pg.fetch());
    List<Map<String, Object>> rows = jdbc.query(ROW + where + keyset + " ORDER BY n.created_at DESC, n.id DESC LIMIT ?", (rs, i) -> row(rs),
        pageArgs.toArray());
    String next = null;
    if (rows.size() > pg.size()) {
      Map<String, Object> last = rows.get(pg.size() - 1);
      next = new Paging.Cursor((LocalDateTime) last.get("at"), (Long) last.get("id")).encode();
      rows = rows.subList(0, pg.size());
    }
    List<Map<String, Object>> items = new ArrayList<>();
    for (Map<String, Object> r : rows) {
      Map<String, Object> m = new LinkedHashMap<>(r);
      m.remove("at");
      m.remove("id");
      items.add(m);
    }
    return new Paging.Page<>(items, total == null ? 0 : total, pg.size(), next, Map.of());
  }

  /** IB 列表（R-10-01）：q 搜姓名 / 客户号 / 推广码；筛层级、方案、状态 */
  public Paging.Page<Map<String, Object>> list(String q, Integer level, Long planId, String status, Integer size, String after) {
    return list(q, level, planId, status, size, after, null, null, null);
  }

  /**
   * 同上，按成为 IB 的时间筛（第 6 批 B6-9g LB-2 / AC-35-06 L19）。IB 列表是目录，页面默认"全部"、不带时间参数（LB-2 例外，主会话 12-22 定、报 Amos 作默认，
   * 同 L11 员工）；选了时间段才带 span / from / to。"全部"（span=all）真不限时间（目录不受 12 个月上限）。
   * EXPLAIN：became_ib_at_utc 没有索引，按时间段筛是在 ib_node 上全表扫再过滤（IB 数量是几百到几千，不加索引）；排序和翻页还按 created_at 走原来的写法。
   */
  public Paging.Page<Map<String, Object>> list(String q, Integer level, Long planId, String status, Integer size, String after,
      String span, String from, String to) {
    boolean timed = !(span == null || span.isBlank()) || !(from == null || from.isBlank()) || !(to == null || to.isBlank());
    app.crm.common.web.DayRange range = timed ? app.crm.common.web.DayRange.ofAllowingAll(span, from, to, clock) : null;
    StringBuilder w = new StringBuilder(" WHERE 1 = 1");
    List<Object> args = new ArrayList<>();
    if (q != null && !q.isBlank()) {
      String key = q.strip();
      var no = CustomerNo.normalize(key);
      // 转义符用 !（crm-accept-fix#1 🟢1：以前用反斜杠，sql_mode 有 NO_BACKSLASH_ESCAPES 时不是转义符，见 Like）
      w.append(" AND (c.name LIKE ?" + app.crm.common.web.Like.ESCAPE + " OR n.promo_code = ?");
      args.add("%" + app.crm.common.web.Like.escape(key) + "%");
      args.add(key.replace(" ", "").replace("-", "").toUpperCase(Locale.ROOT));
      if (no.isPresent()) {
        w.append(" OR c.customer_no = ?");
        args.add(no.get());
      }
      w.append(")");
    }
    if (level != null) {
      if (level < 1 || level > IbMoves.MAX_LEVEL) throw new BizException(400, "BAD_LEVEL", "层级是 1～5");
      w.append(" AND n.level = ?");
      args.add(level);
    }
    if (planId != null) {
      w.append(" AND n.plan_id = ?");
      args.add(planId);
    }
    if (status != null && !status.isBlank()) {
      String s = status.strip().toUpperCase(Locale.ROOT);
      if (!Set.of("ACTIVE", "SUSPENDED").contains(s)) throw new BizException(400, "BAD_STATUS", "状态不对");
      // 筛"正常"不含客户被禁用的；筛"已停用"连客户被禁用的一起（和列表显示的状态一致）
      if ("ACTIVE".equals(s)) w.append(" AND n.status = 'ACTIVE' AND c.status <> 'DISABLED'");
      else w.append(" AND (n.status = 'SUSPENDED' OR c.status = 'DISABLED')");
    }
    if (range != null) {
      w.append(range.sql("n.became_ib_at_utc"));
      args.addAll(range.args());
    }
    Paging.Page<Map<String, Object>> pg = page(w.toString(), args, size, after);
    // 筛"方案"的下拉：IB 在用的方案（IB-01 不一定有返佣方案的权限，不另调方案接口）
    List<Map<String, Object>> plans = jdbc.query("SELECT DISTINCT p.id, p.name FROM rebate_plan p JOIN ib_node n ON n.plan_id = p.id ORDER BY p.id",
        (rs, i) -> Map.of("id", rs.getLong(1), "name", rs.getString(2)));
    return new Paging.Page<>(pg.items(), pg.total(), pg.size(), pg.next(),
        app.crm.common.web.DayRange.withRange(new LinkedHashMap<>(Map.of("plans", plans)), range));
  }

  /** IB 本人客户号 → ib_node.id；不是 IB → 404 */
  long nodeOf(String customerNo) {
    var no = CustomerNo.normalize(customerNo);
    List<Long> l = no.isEmpty() ? List.of()
        : jdbc.queryForList("SELECT n.id FROM ib_node n JOIN customer c ON c.id = n.customer_id WHERE c.customer_no = ?", Long.class, no.get());
    if (l.isEmpty()) throw new BizException(404, "IB_NOT_FOUND", "没有这个 IB");
    return l.get(0);
  }

  /** IB 详情（R-10-02）：本人一行、面包屑（顶级 → 本人）、压着的在审单 */
  public Map<String, Object> detail(String customerNo) {
    long id = nodeOf(customerNo);
    Map<String, Object> out = new LinkedHashMap<>(jdbc.query(ROW + " WHERE n.id = ?", (rs, i) -> row(rs), id).get(0));
    out.remove("at");
    out.remove("id");
    List<Map<String, Object>> crumbs = new ArrayList<>();
    for (Long c : trees.chainOf(id)) {
      jdbc.query("SELECT c.customer_no, c.name FROM ib_node n JOIN customer c ON c.id = n.customer_id WHERE n.id = ?",
          rs -> {
            crumbs.add(Map.of("ibNo", rs.getString(1), "name", rs.getString(2) == null ? "" : rs.getString(2)));
          }, c);
    }
    out.put("breadcrumb", crumbs);
    List<Map<String, Object>> pending = new ArrayList<>();
    for (ReviewScopeOps.Conflict c : scopes.activeOn(List.of(id))) pending.add(Map.of("orderType", c.order().type(), "orderNo", c.order().no()));
    out.put("pending", pending);
    return out;
  }

  /** 直属下级 IB（R-10-03），分页 */
  public Paging.Page<Map<String, Object>> subIbs(String customerNo, Integer size, String after) {
    long id = nodeOf(customerNo);
    List<Object> args = new ArrayList<>();
    args.add(id);
    return page(" WHERE n.parent_ib_id = ?", args, size, after);
  }

  /** 直属客户（R-10-04）：默认上级是这个 IB、本人不是 IB 的客户；交易账号数；有账号挂到别处 → 单独挂靠 */
  public Paging.Page<Map<String, Object>> customers(String customerNo, Integer size, String after) {
    long id = nodeOf(customerNo);
    Paging pg = Paging.of(size, after);
    Long ibCustomer = jdbc.queryForObject("SELECT customer_id FROM ib_node WHERE id = ?", Long.class, id);
    String where = " WHERE c.parent_ib_id = ? AND NOT EXISTS (SELECT 1 FROM ib_node k WHERE k.customer_id = c.id)";
    Long total = jdbc.queryForObject("SELECT COUNT(*) FROM customer c" + where, Long.class, ibCustomer);
    List<Object> args = new ArrayList<>();
    args.add(id);
    args.add(ibCustomer);
    String keyset = pg.keyset(CUSTOMER_CURSOR, false, args);
    args.add(pg.fetch());
    List<Map<String, Object>> rows = jdbc.query("SELECT c.id, c.created_at, c.customer_no, c.name,"
        + " (SELECT COUNT(*) FROM mt_account a WHERE a.customer_id = c.id) AS accounts,"
        + " EXISTS (SELECT 1 FROM mt_account a JOIN account_attr_log o ON o.login = a.login AND o.effective_to_mt5_utc IS NULL"
        + "   WHERE a.customer_id = c.id AND NOT (o.ib_id <=> ?)) AS split"
        + " FROM customer c" + where + keyset + " ORDER BY c.created_at DESC, c.id DESC LIMIT ?", (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong("id"));
          m.put("at", rs.getObject("created_at", LocalDateTime.class));
          m.put("customerNo", rs.getString("customer_no"));
          m.put("name", rs.getString("name"));
          m.put("accounts", rs.getLong("accounts"));
          m.put("split", rs.getBoolean("split"));
          return m;
        }, args.toArray());
    String next = null;
    if (rows.size() > pg.size()) {
      Map<String, Object> last = rows.get(pg.size() - 1);
      next = new Paging.Cursor((LocalDateTime) last.get("at"), (Long) last.get("id")).encode();
      rows = rows.subList(0, pg.size());
    }
    List<Map<String, Object>> items = new ArrayList<>();
    for (Map<String, Object> r : rows) {
      Map<String, Object> m = new LinkedHashMap<>(r);
      m.remove("at");
      m.remove("id");
      items.add(m);
    }
    return new Paging.Page<>(items, total == null ? 0 : total, pg.size(), next, Map.of());
  }
}
