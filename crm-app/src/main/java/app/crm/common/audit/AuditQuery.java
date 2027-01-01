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
 *
 * <p><b>只看"资金"类的人能看到哪些名字</b>（Amos 2026-12-11 定，一条规则）：只给<b>资金类记录的经办人名字</b>（每行的 {@code actorName}、
 * 筛选项里的经办人——筛选项本来就只从资金类记录里取）。别处的员工名、角色名一律不给：{@code objectName}（员工、角色由 AuditNames 不给）、
 * 改前改后和附带信息里的值（{@link #FUNDS_VIEW_KEYS} 白名单以外的字段换成 {@link #HIDDEN}，名字类的字段不进白名单）。
 * 关键字也不搜改前改后（不然搜一个名字看有没有结果，就能猜出藏起来的值）。超管不受影响。
 * 排序：按时间，同一时刻按 id（LB-4）。游标翻页见 {@link Paging}（PR #18 测试审查 🟡2：不用快照号，翻页不重复）；总数、统计卡都只算看得到的行。
 *
 * <p>坏参数一律 400（PR #18 测试审查 🟡5、🟢6）：经办人编号最多 18 位；类别、对象类型、动作最多 {@link #FILTER_MAX} 个字，对象编号最多 64 个字。统计卡：记录、今天、高危操作、看证件（SJ-8）。查询超时 {@link #TIMEOUT_SECONDS} 秒。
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
  /** 按经办人筛的索引（V5）；筛选项查经办人时不许用它，见 {@link #options} */
  static final String ACTOR_INDEX = "idx_audit_actor_at";
  /** 经办人编号最多 18 位：19 位可能超过 Long 上限（PR #18 测试审查 🟡5） */
  private static final Pattern ACTOR = Pattern.compile("(STAFF|SYSTEM|SERVER_CMD|TEST_ADMIN|CUSTOMER)(?::(\\d{1,18}))?");
  /** 类别、对象类型、动作筛选最多几个字（和关键字一样；🟢6） */
  public static final int FILTER_MAX = 50;
  /** 游标翻页的列（时间列必须是 DATETIME(3)，见 Paging.CursorCols） */
  public static final Paging.CursorCols CURSOR = new Paging.CursorCols("audit_log", "a", "at_utc", "id");
  /** 对象编号最多几个字（audit_log.object_id 是 VARCHAR(64)） */
  public static final int OBJECT_ID_MAX = 64;

  /**
   * 不是超管时，改前改后、附带信息里只照原样给这些字段（白名单，Amos 2026-12-11：资金类只给经办人名字，别的名字不给）；别的字段的值换成 {@link #HIDDEN}。
   * 只许放不会是人名、角色名的字段（金额、币种、状态、单号这类，不放 why 这类自由文字）；资金模块（第 4 批）加字段时在这里登记，AuditPageTest 的"资金类名字规则"盯着。
   * 白名单字段也只照原样给"短值"（数字、布尔、null、大写枚举 / 单号 / 金额 / 时间这类短串），对象、数组、别的字符串一样换成 {@link #HIDDEN}
   * （PR #20 审查 🟡1：字段名在白名单里，套在里面的名字不能跟着出去）。
   * crm-a-batch#2（遗留资金 A 第 4 条，PR #20 复审 🟢2）：再按字段限定值的形状（{@link #FUNDS_SHAPES}：金额只许数字、状态 / 类型只许大写枚举、
   * 编号只许整数、截止时间只许时间格式……；以前的"短值"规则由形状取代，每种形状都比它窄，只多放了带负号的金额和带空格的时间），形状不对的照样换成 {@link #HIDDEN}；字段名本身也过滤，见 {@link #FUNDS_SAFE_KEY}。
   */
  public static final java.util.Set<String> FUNDS_VIEW_KEYS = java.util.Set.of("status", "amount", "currency", "no", "type", "deadline", "left",
      "suspendId", "approvalsReleased", "sessionsRevoked", "direction", "source", "reconDiffId", "actualAmount", "debtAmount",
      "approvalStatus");
  /** 值的形状：大写枚举（状态、类型、方向、来源、币种） */
  private static final java.util.regex.Pattern ENUM = java.util.regex.Pattern.compile("[A-Z][A-Z0-9_]{0,39}");
  /** 值的形状：金额（字符串写法，最多 18 位整数、8 位小数） */
  private static final java.util.regex.Pattern MONEY = java.util.regex.Pattern.compile("-?[0-9]{1,18}(\\.[0-9]{1,8})?");
  /** 值的形状：单号（大写字母、数字、- _） */
  private static final java.util.regex.Pattern DOC_NO = java.util.regex.Pattern.compile("[A-Z0-9][A-Z0-9_\\-]{0,39}");
  /** 值的形状：时间（"2026-12-13 10:00"、"2026-12-11T10:00:00"、带秒小数和 Z） */
  private static final java.util.regex.Pattern TIME =
      java.util.regex.Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}([ T][0-9]{2}:[0-9]{2}(:[0-9]{2}(\\.[0-9]{1,9})?)?Z?)?");

  /** 一种值的形状：数字、布尔、字符串各自许不许，字符串许的话按哪个正则 */
  record Shape(boolean number, boolean integerOnly, boolean bool, java.util.regex.Pattern text) {
    boolean ok(tools.jackson.databind.JsonNode v) {
      if (v.isNull()) return true;
      if (v.isNumber()) return number && (!integerOnly || v.isIntegralNumber());
      if (v.isBoolean()) return bool;
      return v.isString() && text != null && text.matcher(v.asString()).matches();
    }
  }

  private static final Shape S_ENUM = new Shape(false, false, false, ENUM);
  private static final Shape S_MONEY = new Shape(true, false, false, MONEY);
  private static final Shape S_ID = new Shape(true, true, false, java.util.regex.Pattern.compile("[0-9]{1,19}"));
  /** 件数（释放了几张审批单、撤了几个会话、还剩几个挂起）：整数；老数据里有写成真假的，也照给 */
  private static final Shape S_COUNT = new Shape(true, true, true, null);

  /** 白名单每个字段的值形状（和 {@link #FUNDS_VIEW_KEYS} 一一对应，类加载时核对） */
  static final Map<String, Shape> FUNDS_SHAPES = Map.ofEntries(Map.entry("status", S_ENUM), Map.entry("approvalStatus", S_ENUM),
      Map.entry("type", S_ENUM), Map.entry("direction", S_ENUM), Map.entry("source", S_ENUM), Map.entry("currency", S_ENUM),
      Map.entry("amount", S_MONEY), Map.entry("actualAmount", S_MONEY), Map.entry("debtAmount", S_MONEY),
      Map.entry("no", new Shape(false, false, false, DOC_NO)), Map.entry("deadline", new Shape(false, false, false, TIME)),
      Map.entry("suspendId", S_ID), Map.entry("reconDiffId", S_ID),
      Map.entry("left", S_COUNT), Map.entry("approvalsReleased", S_COUNT), Map.entry("sessionsRevoked", S_COUNT));

  static {
    // 白名单加字段必须同时定它的形状（漏了启动就失败，所有用到审计查询的用例都会红）
    if (!FUNDS_SHAPES.keySet().equals(FUNDS_VIEW_KEYS)) throw new IllegalStateException("FUNDS_VIEW_KEYS 和 FUNDS_SHAPES 的字段要一一对应");
  }

  /**
   * 白名单以外的字段名能不能留着（值照样藏）：只留代码里写的那种英文小驼峰名（小写字母开头，只有字母和数字，最多 40 个字）。
   * 别的（中文、带空格、带 @ 之类，可能是拿人名、角色名、邮箱当了键）整个并成一项 {@link #HIDDEN_KEYS}，值 {@link #HIDDEN}。
   */
  static final java.util.regex.Pattern FUNDS_SAFE_KEY = java.util.regex.Pattern.compile("[a-z][A-Za-z0-9]{0,39}");
  /** 藏起来的字段名并成的那一项（前端 auditLabels.json 的 fields 里有它的中英文） */
  public static final String HIDDEN_KEYS = "hiddenFields";
  /** 藏起来的值（前端 auditText 认这个字，显示"已隐藏 / hidden"） */
  public static final String HIDDEN = "已隐藏";
  private static final tools.jackson.databind.json.JsonMapper JSON = tools.jackson.databind.json.JsonMapper.builder().build();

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

  private static Where where(Viewer v, Filter f, DayRange r) {
    List<Object> args = new ArrayList<>();
    // 数据范围放在最前面、和筛选无关（SJ-8）
    StringBuilder w = new StringBuilder(v.superAdmin() ? " WHERE 1 = 1" : " WHERE a.category = '" + FUNDS + "'");
    w.append(" AND a.at_utc >= ? AND a.at_utc < ?");
    args.add(Timestamp.valueOf(r.startUtc()));
    args.add(Timestamp.valueOf(r.endUtc()));
    cap(f.category(), FILTER_MAX, "类别");
    cap(f.objectType(), FILTER_MAX, "对象类型");
    cap(f.objectId(), OBJECT_ID_MAX, "对象编号");
    cap(f.action(), FILTER_MAX, "动作");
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
      // 不是超管不搜改前改后：那里的名字对他是藏起来的，搜得到就能猜出来（Amos 2026-12-11 资金类名字规则）
      String json = v.superAdmin() ? " OR CAST(a.before_json AS CHAR CHARACTER SET utf8mb4) LIKE ?" + e + " OR CAST(a.after_json AS CHAR CHARACTER SET utf8mb4) LIKE ?" + e
          : "";
      w.append(" AND (a.actor_name LIKE ?" + e + " OR a.object_id LIKE ?" + e + " OR a.action LIKE ?" + e + " OR a.reason LIKE ?" + e + json + ")");
      for (int i = 0; i < (v.superAdmin() ? 6 : 4); i++) args.add(like);
    }
    return new Where(w.toString(), args);
  }

  /** 筛选值超长 400（按码点数，和关键字一样） */
  private static void cap(String s, int max, String what) {
    if (s != null && s.strip().codePointCount(0, s.strip().length()) > max) throw new BizException(400, "BAD_FILTER", what + "最多 " + max + " 个字");
  }

  private static String blank(String s) {
    return s == null || s.isBlank() ? null : s;
  }

  public Page<Map<String, Object>> list(Viewer v, Filter f, Paging p) {
    boolean asc = sortAsc(f.sort());
    DayRange r = DayRange.of(f.span(), f.from(), f.to(), clock);
    Where w = where(v, f, r);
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
    String keyset = p.keyset(CURSOR, asc, args);
    args.add(p.fetch());
    String dir = asc ? "ASC" : "DESC";
    List<Paging.Cursor> cursors = new ArrayList<>();
    List<Map<String, Object>> items = jdbc.query("SELECT a.id, a.actor_type, a.actor_id, a.actor_name, a.at_utc, a.category, a.object_type, a.object_id,"
        + " a.action, a.before_json, a.after_json, a.extra_json, a.ip, a.reason, a.high_risk FROM audit_log a" + w.sql() + keyset + " ORDER BY a.at_utc " + dir
        + ", a.id " + dir + " LIMIT ?", (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          cursors.add(new Paging.Cursor(rs.getTimestamp("at_utc").toLocalDateTime(), rs.getLong("id")));
          m.put("id", rs.getLong("id"));
          m.put("at", wall(rs.getTimestamp("at_utc").toLocalDateTime()));
          m.put("actorType", rs.getString("actor_type"));
          m.put("actorId", rs.getObject("actor_id") == null ? null : rs.getLong("actor_id"));
          m.put("actorName", rs.getString("actor_name"));
          m.put("category", rs.getString("category"));
          m.put("objectType", rs.getString("object_type"));
          m.put("objectId", rs.getString("object_id"));
          m.put("action", rs.getString("action"));
          m.put("before", v.superAdmin() ? rs.getString("before_json") : fundsView(rs.getString("before_json")));
          m.put("after", v.superAdmin() ? rs.getString("after_json") : fundsView(rs.getString("after_json")));
          m.put("extra", v.superAdmin() ? rs.getString("extra_json") : fundsView(rs.getString("extra_json")));
          m.put("ip", rs.getString("ip"));
          m.put("reason", app.crm.common.text.WalletMask.mask(rs.getString("reason"))); // LB-11：审计页原因统一在出口打码（crm-scope-fix#2）
          m.put("highRisk", rs.getBoolean("high_risk"));
          return m;
        }, args.toArray());
    String next = null;
    if (items.size() > p.size()) {
      items = new ArrayList<>(items.subList(0, p.size()));
      next = cursors.get(p.size() - 1).encode();
    }
    addObjectNames(items, v);
    return new Page<>(items, (long) stats.get("records"), p.size(), next, stats);
  }

  /** KycService.revoke 写的动作名（object_id 是客户号） */
  static final String KYC_REVOKE = "撤销认证";
  /** 越权访问的审计类别（CustomerProfileService、RiskRestrictionService、AdminAuthService 同名常量） */
  static final String DENIED = "账号与权限";

  /**
   * 客户档案"操作记录"块（B6-11a，流程 20 客户档案 KH-09；原型 内部后台.html 第 1403 行）：这位客户相关的审批、资金、改资料、改上级、看证件，
   * 来自审计日志和资金流水，按时间倒序。只回 时间、经办人、类别、动作、对象（不回改前改后、附带信息、原因、IP：原型只显示"做了什么"）。
   * <p>"相关"的认法：审计对象是这位客户本人（customer），或是他的资金单（fund_tx）、KYC 申请（kyc_application）、开户单（mt_open_order）、
   * 改杠杆单（mt_leverage_order）、风控限制（restriction）、他自己提交的审批单（approval，发起人是这位客户）；资金流水每张单一行（建单时刻、单号、类型、金额、状态）。
   * 员工发起、对象不是上面几种的（例如改上级审批）认不出来，记在待办清单。
   * <p>"撤销认证"例外：KycService.revoke 写审计时 object_id 填的是客户号、不是认证单号（老数据都这样，不改写法），所以按客户号认、不按认证单号认；
   * 不然认证单号撞上别的客户号时，B 的撤销认证会出现在 A 的档案里、B 自己反而看不到（#133 审查 🔴1，问题索引"审计 object_id 不一定是 object_type 那张表的 id"）。
   * <p>越权访问（类别"账号与权限"）不列：那是员工被拦下的记录，不是对这位客户做了什么（Amos 12-22 确认）。
   * <p>{@code kycReview}：看的人有没有 KH-05（看 KYC 审核结果）。没有就不列 KYC 审批单的记录（领取、通过、驳回的经办人就是审核人、动作就是审核结果，
   * 都归 KH-05 管；#122 行为扫描 SensitiveExitScanTest 抓到运营、财务看得到审核人）。
   * <p>游标：两种来源合在一起按 (时刻, sid) 倒序，sid = 审计 id × 2 或 资金单 id × 2 + 1，保证唯一。能不能看这位客户由调用方先核（数据范围）。
   */
  public Page<Map<String, Object>> forCustomer(long customerId, boolean kycReview, Paging p) {
    String cid = String.valueOf(customerId);
    String rel = "(a.object_type = 'customer' AND a.object_id = ?)"
        + " OR (a.object_type = 'fund_tx' AND a.object_id IN (SELECT CAST(f.id AS CHAR) FROM fund_tx f WHERE f.customer_id = ?))"
        + " OR (a.object_type = 'kyc_application' AND a.action = '" + KYC_REVOKE + "' AND a.object_id = ?)"
        + " OR (a.object_type = 'kyc_application' AND a.action <> '" + KYC_REVOKE + "' AND a.object_id IN (SELECT CAST(k.id AS CHAR) FROM kyc_application k WHERE k.customer_id = ?))"
        + " OR (a.object_type = 'mt_open_order' AND a.object_id IN (SELECT CAST(o.id AS CHAR) FROM mt_open_order o WHERE o.customer_id = ?))"
        + " OR (a.object_type = 'mt_leverage_order' AND a.object_id IN (SELECT CAST(l.id AS CHAR) FROM mt_leverage_order l WHERE l.customer_id = ?))"
        + " OR (a.object_type = 'restriction' AND a.object_id IN (SELECT CAST(r.id AS CHAR) FROM restriction r WHERE r.customer_id = ?))"
        + " OR (a.object_type = 'approval' AND a.object_id IN (SELECT CAST(ap.id AS CHAR) FROM approval ap WHERE ap.initiator_type = 'CUSTOMER' AND ap.initiator_id = ?"
        + (kycReview ? "" : " AND ap.type <> 'KYC'") + "))";
    String union = "SELECT a.at_utc AS at, a.id * 2 AS sid, 'AUDIT' AS src, a.actor_name AS actor, a.actor_type AS actor_type, a.category AS category, a.action AS action,"
        + " a.object_type AS object_type, a.object_id AS object_id, NULL AS tx_no, NULL AS tx_type, NULL AS amount, NULL AS status FROM audit_log a WHERE (" + rel + ") AND a.category <> '" + DENIED + "'"
        + " UNION ALL SELECT f.created_at, f.id * 2 + 1, 'FUND', NULL, NULL, '" + FUNDS + "', NULL, 'fund_tx', CAST(f.id AS CHAR), f.tx_no, f.type, f.amount, f.status"
        + " FROM fund_tx f WHERE f.customer_id = ?";
    // 参数顺序：客户本人（字符串，object_id 是字符串列）、资金单子查询的客户号、撤销认证（字符串）、五个子查询的客户号、资金流水的客户号
    List<Object> base = new ArrayList<>(List.of(cid, customerId, cid, customerId, customerId, customerId, customerId, customerId, customerId));
    Long total = jdbc.queryForObject("SELECT COUNT(*) FROM (" + union + ") t", Long.class, base.toArray());
    List<Object> args = new ArrayList<>(base);
    String keyset = "";
    if (p.after() != null) {
      keyset = " WHERE (t.at < ? OR (t.at = ? AND t.sid < ?))";
      args.add(Timestamp.valueOf(p.after().at()));
      args.add(Timestamp.valueOf(p.after().at()));
      args.add(p.after().id());
    }
    args.add(p.fetch());
    List<Paging.Cursor> cursors = new ArrayList<>();
    List<Map<String, Object>> items = jdbc.query("SELECT * FROM (" + union + ") t" + keyset + " ORDER BY t.at DESC, t.sid DESC LIMIT ?", (rs, i) -> {
      Map<String, Object> m = new LinkedHashMap<>();
      cursors.add(new Paging.Cursor(rs.getTimestamp("at").toLocalDateTime(), rs.getLong("sid")));
      m.put("at", wall(rs.getTimestamp("at").toLocalDateTime()));
      m.put("source", rs.getString("src"));
      m.put("actorName", rs.getString("actor"));
      // 经办人类型（STAFF / SYSTEM / …）：页面按类型翻"系统 · 定时器"这类名字（crm-regression-fix-b#1 第 17 项：英文模式客户档案操作记录写"系统"）；资金流水那半是 null
      m.put("actorType", rs.getString("actor_type"));
      m.put("category", rs.getString("category"));
      m.put("action", rs.getString("action"));
      m.put("objectType", rs.getString("object_type"));
      m.put("objectId", rs.getString("object_id"));
      if ("FUND".equals(rs.getString("src"))) {
        m.put("txNo", rs.getString("tx_no"));
        m.put("txType", rs.getString("tx_type"));
        m.put("amount", rs.getBigDecimal("amount"));
        m.put("status", rs.getString("status"));
      }
      return m;
    }, args.toArray());
    String next = null;
    if (items.size() > p.size()) {
      items = new ArrayList<>(items.subList(0, p.size()));
      next = cursors.get(p.size() - 1).encode();
    }
    return new Page<>(items, total == null ? 0 : total, p.size(), next, Map.of());
  }

  /**
   * 不是超管看到的改前改后 / 附带信息：顶层字段只有 {@link #FUNDS_VIEW_KEYS} 里、值又是短值的照原样给，别的字段的值换成 {@link #HIDDEN}（字段名留着，看得出改了什么）；
   * 不是 JSON 对象的整个换成 {@link #HIDDEN}。
   */
  public static String fundsView(String json) {
    if (json == null) return null;
    tools.jackson.databind.JsonNode n = JSON.readTree(json);
    if (!n.isObject()) return JSON.writeValueAsString(HIDDEN);
    tools.jackson.databind.node.ObjectNode out = JSON.createObjectNode();
    boolean hiddenKeys = false;
    for (var e : n.properties()) {
      String k = e.getKey();
      if (FUNDS_VIEW_KEYS.contains(k) && shortValue(k, e.getValue())) out.set(k, e.getValue());
      else if (FUNDS_SAFE_KEY.matcher(k).matches() && !HIDDEN_KEYS.equals(k)) out.put(k, HIDDEN);
      else hiddenKeys = true;
    }
    if (hiddenKeys) out.put(HIDDEN_KEYS, HIDDEN);
    return JSON.writeValueAsString(out);
  }

  /** 白名单字段的值能不能照原样给：合这个字段的形状（{@link #FUNDS_SHAPES}）；对象、数组、别的字符串都不行 */
  private static boolean shortValue(String key, tools.jackson.databind.JsonNode v) {
    Shape shape = FUNDS_SHAPES.get(key);
    return shape != null && shape.ok(v);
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
    Where w = where(v, new Filter(null, null, null, null, null, null, null, null, null, null, null), r);
    List<String> cats = new ArrayList<>(v.superAdmin() ? CATEGORIES : List.of(FUNDS));
    if (v.superAdmin()) {
      for (String c : jdbc.queryForList("SELECT DISTINCT a.category FROM audit_log a" + w.sql(), String.class, w.args().toArray())) {
        if (!cats.contains(c)) cats.add(c);
      }
    }
    List<Object> args = new ArrayList<>(w.args());
    args.add(OPTIONS_MAX);
    // 不许走 idx_audit_actor_at（运维安全审查 🟡1，50 万行实测）：优化器按它整个索引扫描做 GROUP BY、每行回表取名字，超管查 12 个月 6.6 秒、超时；
    // 不让它用这个索引就按时间范围 / 类别范围读，0.33 秒。由 AuditOptionsPlanTest 灌 10 万行看执行计划和耗时守住。
    List<Map<String, Object>> actors = jdbc.query(actorsSql(w.sql()), (rs, i) -> {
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

  /**
   * 给定对象里，哪些有过某个动作的审计（#346 复审 crm-review#83 🟡1：调账"执行失败已核"，待办只数没核过的；读审计只许在这个类里）。
   * 按 500 个一组查，走 idx_audit_obj_at（object_type, object_id 打头）。
   */
  public java.util.Set<String> objectIdsWithAction(String objectType, java.util.Collection<String> objectIds, String action) {
    java.util.Set<String> out = new java.util.HashSet<>();
    List<String> ids = new java.util.ArrayList<>(objectIds);
    for (int i = 0; i < ids.size(); i += 500) {
      List<String> chunk = ids.subList(i, Math.min(ids.size(), i + 500));
      List<Object> args = new java.util.ArrayList<>();
      args.add(objectType);
      args.addAll(chunk);
      args.add(action);
      out.addAll(jdbc.queryForList("SELECT DISTINCT a.object_id FROM audit_log a WHERE a.object_type = ? AND a.object_id IN ("
          + String.join(",", java.util.Collections.nCopies(chunk.size(), "?")) + ") AND a.action = ?", String.class, args.toArray()));
    }
    return out;
  }

  /** 筛选项里查经办人的 SQL（where 是 {@link #where} 拼好的，第一个条件是数据范围）；公开给执行计划测试 AuditOptionsPlanTest 用 */
  /**
   * 某个对象最近一次某个动作的审计：时间（服务器时间）、经办人、原因；没有回空。B6-11b 解禁弹窗要显示"禁用于什么时候、经办人、原因"
   * （原型 custUnban；读审计只许在这个类里）。走 idx_audit_obj_at。
   */
  public java.util.Optional<Map<String, Object>> latest(String objectType, String objectId, String action) {
    List<Map<String, Object>> l = jdbc.query("SELECT a.at_utc, a.actor_name, a.reason FROM audit_log a WHERE a.object_type = ? AND a.object_id = ? AND a.action = ?"
        + " ORDER BY a.at_utc DESC, a.id DESC LIMIT 1", (rs, i) -> {
          Map<String, Object> m = new java.util.LinkedHashMap<>();
          m.put("at", app.crm.common.time.ServerTime.toWall(rs.getTimestamp(1).toLocalDateTime().toInstant(java.time.ZoneOffset.UTC))
              .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
          m.put("actorName", rs.getString(2));
          m.put("reason", app.crm.common.text.WalletMask.mask(rs.getString(3))); // LB-11（crm-scope-fix#2）
          return m;
        }, objectType, objectId, action);
    return l.stream().findFirst();
  }

  public static String actorsSql(String where) {
    return "SELECT a.actor_type, a.actor_id, MAX(a.actor_name) AS name FROM audit_log a IGNORE INDEX (" + ACTOR_INDEX + ")" + where
        + " GROUP BY a.actor_type, a.actor_id ORDER BY MAX(a.id) DESC LIMIT ?";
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
