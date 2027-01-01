package app.crm.ib.internal;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalCenter;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.common.web.DataScope;
import app.crm.common.web.Paging;
import app.crm.customer.api.CustomerNo;
import app.crm.customer.api.Customers;
import app.crm.ib.api.IbTrees;
import app.crm.ib.api.ReviewScopeOps;
import app.crm.ib.internal.IbApplyRepo.App;
import app.crm.ib.internal.IbApplyRepo.Draft;
import app.crm.rebate.api.NewIbQuota;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Lazy;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 升级为 IB（第 5 批 B5-6；说明书 07 的 R-07-01～R-07-17；流程 ⑦）：后台客户档案发起 → 审批中心（类型 {@link #TYPE}，审核权限 SP-08）三步审核 → 通过。
 * 通过那一刻的写在 {@link IbApplyHandler}（审批事务里）；这里是发起、审核人保存三步的草稿、页面要的预填和详情、IB 申请列表。
 *
 * <p>三步：① 上级（预填发起人选的 / 邀请人，可改成"无"= 成为顶级，超过 5 级拦）→ ② 方案（有上级 = 上级的方案只读；顶级 = 可选）→
 * ③ 链路额度（行 = 方案的每个格子，列 = 顶级 → 新 IB，每格合计 ≤ 上限）。发起和保存都按这时的方案上限校验（普通读），通过时在审批事务里按锁住时的上限再校验。
 */
@Service
public class IbApplyService {
  /** 审批类型（V42 插的 approval_type） */
  public static final String TYPE = "IB_APPLY";
  /** 审计类别（说明书 33：IB 结构） */
  static final String CATEGORY = "IB 结构";
  static final String OBJECT = "ib_application";
  static final int MAX_LEVEL = 5;
  static final int REASON_MAX = 500;
  /** 页面没传方案时成为顶级 IB 默认不选（必须选） */

  private final JdbcTemplate jdbc;
  private final IbApplyRepo repo;
  private final ApprovalCenter approvals;
  private final NewIbQuota quota;
  private final IbTrees trees;
  private final ReviewScopeOps scopes;
  private final Customers customers;
  private final Audit audit;
  private final Clock clock;
  private final TransactionTemplate tx;
  private final ApplicationEventPublisher events;

  public IbApplyService(JdbcTemplate jdbc, IbApplyRepo repo, @Lazy ApprovalCenter approvals, NewIbQuota quota, IbTrees trees, ReviewScopeOps scopes,
      Customers customers, Audit audit, Clock clock, PlatformTransactionManager txm, ApplicationEventPublisher events) {
    this.events = events;
    this.jdbc = jdbc;
    this.repo = repo;
    this.approvals = approvals;
    this.quota = quota;
    this.trees = trees;
    this.scopes = scopes;
    this.customers = customers;
    this.audit = audit;
    this.clock = clock;
    this.tx = new TransactionTemplate(txm);
  }

  // ------------------------------------------------------------------ 公共小件

  /** 页面填的上级：IB 本人的客户号或推广码；空 / "无" = 成为顶级（返回 null）。找不到、已暂停 → 400 IB_NOT_FOUND */
  Long resolveParent(String ref) {
    if (ref == null || ref.isBlank()) return null;
    var no = CustomerNo.normalize(ref);
    if (no.isPresent()) {
      List<Long> l = jdbc.queryForList("SELECT n.id FROM ib_node n JOIN customer c ON c.id = n.customer_id WHERE c.customer_no = ? AND n.status = 'ACTIVE'",
          Long.class, no.get());
      if (!l.isEmpty()) return l.get(0);
    }
    String key = ref.strip().replace(" ", "").replace("-", "").toUpperCase(Locale.ROOT);
    List<Long> l = jdbc.queryForList("SELECT id FROM ib_node WHERE promo_code = ? AND status = 'ACTIVE'", Long.class, key);
    if (!l.isEmpty()) return l.get(0);
    throw new BizException(400, "IB_NOT_FOUND", "没有这个 IB：请填 IB 的客户号或推广码");
  }

  /** IB 给页面看：客户号、名字（不给 ib_node 内部 id，同 PR #43 审查） */
  Map<String, Object> ibView(Long ibId) {
    if (ibId == null) return null;
    List<Map<String, Object>> l = jdbc.query("SELECT c.customer_no, c.name, n.level FROM ib_node n JOIN customer c ON c.id = n.customer_id WHERE n.id = ?",
        (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("ibNo", rs.getString(1));
          m.put("name", rs.getString(2));
          m.put("level", rs.getInt(3));
          return m;
        }, ibId);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 客户在不在看的人的数据范围里（R-07-02：销售名下 / 主管本团队 / 运营超管全部） */
  boolean inScope(AdminContext ctx, long customerId) {
    DataScope.Clause scope = ctx.scope("c.sales_id");
    List<Object> args = new ArrayList<>();
    args.add(customerId);
    args.addAll(scope.args());
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM customer c WHERE c.id = ? AND " + scope.sql(), Integer.class, args.toArray());
    return n != null && n > 0;
  }

  /** 不在范围 → 和不存在一样 404；客户存在的另记一条"越权访问"审计（AC-31-02 同款，借第二个连接，所以只在事务外调） */
  void checkScope(AdminContext ctx, long customerId, String api) {
    if (inScope(ctx, customerId)) return;
    Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE id = ?", Integer.class, customerId);
    if (exists != null && exists > 0) {
      audit.writeAlone(new Audit.Entry(Actor.staff(ctx.staffId(), ctx.name()), "账号与权限", "customer", String.valueOf(customerId), "越权访问", null, null,
          Map.of("api", api, "why", "不在数据范围"), ctx.ip(), null, false));
    }
    throw new BizException(404, "CUSTOMER_NOT_FOUND", "客户不存在");
  }

  boolean isIb(long customerId) {
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM ib_node WHERE customer_id = ?", Integer.class, customerId);
    return n != null && n > 0;
  }

  /** 链：顶级 → 上级（上级为 null 时空）；超过 5 级 → 400 TOO_DEEP */
  List<Long> chainFor(Long parentIbId) {
    if (parentIbId == null) return List.of();
    List<Long> chain = trees.chainOf(parentIbId);
    if (chain.isEmpty()) throw new BizException(400, "IB_NOT_FOUND", "没有这个 IB");
    if (chain.size() + 1 > MAX_LEVEL) throw new BizException(400, "TOO_DEEP", "超过 5 级", Map.of("level", chain.size() + 1));
    return chain;
  }

  /** 方案：有上级 = 上级的方案（只读）；顶级 = 页面选的 */
  long planFor(Long parentIbId, Long planId) {
    if (parentIbId != null) {
      Long p = quota.planOf(parentIbId);
      if (p == null) throw new BizException(400, "PARENT_NO_PLAN", "所选上级还没有返佣方案，先给它的顶级 IB 应用方案");
      return p;
    }
    if (planId == null) throw new BizException(400, "PLAN_REQUIRED", "成为顶级 IB 要选一个方案");
    if (quota.activePlans().stream().noneMatch(o -> o.id() == planId)) throw new BizException(400, "PLAN_NOT_ACTIVE", "这个方案还没有生效的版本");
    return planId;
  }

  /** 客户的默认上级（customer.parent_ib_id 存上级 IB 的客户 id）→ ib_node.id；没有返回 null */
  Long defaultParentNode(Long parentCustomerId) {
    if (parentCustomerId == null) return null;
    List<Long> l = jdbc.queryForList("SELECT id FROM ib_node WHERE customer_id = ?", Long.class, parentCustomerId);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 客户的交易账号和当前归属：跟着客户（归属 = 默认上级）的、单独挂靠到别处的（R-07-08、AC-07-53） */
  /** KH-15（看客户的交易账号，31 §2）：预填、申请详情里的交易账号（登录号、用户组）只给有它的人；没覆盖的用户组提示照给（审批要用） */
  static final String ACCOUNTS_PERM = "KH-15";

  List<Map<String, Object>> accounts(long customerId, Long defaultNode) {
    List<Map<String, Object>> out = new ArrayList<>();
    jdbc.query("SELECT a.login, a.group_name, (SELECT o.ib_id FROM account_attr_log o WHERE o.login = a.login AND o.effective_to_mt5_utc IS NULL"
        + " ORDER BY o.id DESC LIMIT 1) AS owner FROM mt_account a WHERE a.customer_id = ? ORDER BY a.login", rs -> {
          Map<String, Object> m = new LinkedHashMap<>();
          Long owner = rs.getObject("owner", Long.class);
          m.put("login", rs.getLong("login"));
          m.put("group", rs.getString("group_name"));
          m.put("follows", java.util.Objects.equals(owner, defaultNode));
          m.put("owner", ibView(owner));
          out.add(m);
        }, customerId);
    return out;
  }

  static List<NewIbQuota.Row> rowsOf(List<RowReq> in) {
    List<NewIbQuota.Row> out = new ArrayList<>();
    if (in == null) return out;
    for (RowReq r : in) {
      if (r == null) continue;
      List<BigDecimal> v = new ArrayList<>();
      for (String x : r.values() == null ? List.<String>of() : r.values()) {
        if (x == null || x.isBlank()) {
          v.add(null);
          continue;
        }
        // 严格写法（crm-accept-fix#1：科学计数、全角数字都拒），提示照旧
        if (!app.crm.common.money.Amounts.wellFormed(x.strip())) throw new BizException(400, "AMOUNT_INVALID", "额度要填数字");
        v.add(new BigDecimal(x.strip()));
      }
      out.add(new NewIbQuota.Row(new NewIbQuota.Cell(r.group(), r.symbolGroup(), r.symbol()), null, v));
    }
    return out;
  }

  static List<Map<String, Object>> rowsView(List<NewIbQuota.Row> rows, Map<String, BigDecimal> caps) {
    List<Map<String, Object>> out = new ArrayList<>();
    for (NewIbQuota.Row r : rows) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("key", r.cell().key());
      m.put("group", r.cell().group());
      m.put("symbolGroup", r.cell().symbolGroup());
      m.put("symbol", r.cell().symbol());
      m.put("label", r.cell().label());
      BigDecimal cap = r.cap() != null ? r.cap() : caps.get(r.cell().key());
      m.put("cap", cap == null ? null : cap.toPlainString());
      List<String> v = new ArrayList<>();
      BigDecimal sum = BigDecimal.ZERO;
      boolean filled = false;
      for (BigDecimal x : r.values()) {
        v.add(x == null ? null : x.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString());
        if (x != null) {
          sum = sum.add(x);
          filled = true;
        }
      }
      m.put("values", v);
      m.put("sum", filled ? sum.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString() : null);
      m.put("over", filled && cap != null && sum.compareTo(cap) > 0);
      out.add(m);
    }
    return out;
  }

  /** 方案上限：格子键 → 上限（方案没有生效版本时空） */
  Map<String, BigDecimal> capsOf(long planId) {
    Map<String, BigDecimal> out = new LinkedHashMap<>();
    try {
      for (NewIbQuota.Row r : quota.prefill(null, planId, List.of()).rows()) out.put(r.cell().key(), r.cap());
    } catch (BizException e) {
      // 方案没有生效版本：没有上限，页面按"上限已变"显示
    }
    return out;
  }

  /** 方案没覆盖的用户组（R-07-09 黄色提示，不拦；AC-07-16） */
  static List<String> uncovered(List<Map<String, Object>> accounts, Map<String, BigDecimal> caps) {
    Set<String> groups = new TreeSet<>();
    for (String k : caps.keySet()) groups.add(k.substring(0, k.indexOf('|')));
    Set<String> out = new TreeSet<>();
    for (Map<String, Object> a : accounts) {
      String g = (String) a.get("group");
      if (g != null && !groups.contains(g)) out.add(g);
    }
    return List.copyOf(out);
  }

  // ------------------------------------------------------------------ 预填（发起向导、审核人改上级时）

  /** 一行额度（页面）：格子 + 每层一个值（字符串，空 = 没填） */
  public record RowReq(String group, String symbolGroup, String symbol, List<String> values) {}

  /**
   * 三步向导的预填：客户、按钮状态（没认证 / 已是 IB / 已有在审，R-07-03）、上级（不传 = 客户的默认上级；传空串 = "无"）、层级、方案、链上的人、每格一行。
   * 上级超过 5 级时不抛错，回 {@code tooDeep: true}（页面提示"超过 5 级"、不能下一步）。
   */
  public Map<String, Object> preview(AdminContext ctx, long customerId, String parentRef, Long planId) {
    checkScope(ctx, customerId, "GET /api/admin/ib/apply/preview");
    Customers.Customer c = customers.get(customerId);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("customer", Map.of("no", c.no(), "name", c.name() == null ? "" : c.name()));
    boolean verified = customers.kycVerified(customerId);
    out.put("verified", verified);
    out.put("isIb", isIb(customerId));
    App open = repo.openOf(customerId);
    out.put("pending", open == null ? null : pendingView(open));
    Long defaultNode = defaultParentNode(c.parentIbId());
    out.put("defaultParent", ibView(defaultNode));
    Long parent = parentRef == null ? defaultNode : resolveParent(parentRef);
    out.put("parent", ibView(parent));
    List<Long> chain;
    try {
      chain = chainFor(parent);
    } catch (BizException e) {
      if (!"TOO_DEEP".equals(e.code())) throw e;
      out.put("tooDeep", true);
      out.put("level", trees.chainOf(parent).size() + 1);
      return out;
    }
    out.put("tooDeep", false);
    out.put("level", chain.size() + 1);
    out.put("plans", parent == null ? quota.activePlans().stream().map(p -> Map.<String, Object>of("id", p.id(), "name", p.name())).toList() : List.of());
    if (parent == null && planId == null) {
      out.put("plan", null);
      out.put("members", List.of());
      out.put("rows", List.of());
      if (ctx.has(ACCOUNTS_PERM)) out.put("accounts", accounts(customerId, defaultNode));
      out.put("parentChanged", !java.util.Objects.equals(parent, defaultNode));
      out.put("uncoveredGroups", List.of());
      return out;
    }
    NewIbQuota.Draft d = quota.prefill(parent, planId, chain);
    out.put("plan", Map.of("id", d.planId(), "name", d.planName()));
    out.put("members", membersView(chain));
    out.put("rows", rowsView(d.rows(), Map.of()));
    List<Map<String, Object>> acc = accounts(customerId, defaultNode);
    if (ctx.has(ACCOUNTS_PERM)) out.put("accounts", acc);
    out.put("parentChanged", !java.util.Objects.equals(parent, defaultNode));
    Map<String, BigDecimal> caps = new LinkedHashMap<>();
    for (NewIbQuota.Row r : d.rows()) caps.put(r.cell().key(), r.cap());
    // 没覆盖的用户组名也归 KH-15（组名能看出账号挂在哪个组；#122 🟡2 主会话定的默认：审批人都有 KH-15，待 Amos 确认）
    if (ctx.has(ACCOUNTS_PERM)) out.put("uncoveredGroups", uncovered(acc, caps));
    return out;
  }

  List<Map<String, Object>> membersView(List<Long> chain) {
    List<Map<String, Object>> out = new ArrayList<>();
    for (Long id : chain) out.add(ibView(id));
    return out;
  }

  Map<String, Object> pendingView(App a) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("no", a.no());
    Map<String, Object> apr = approvalOf(a.no());
    m.put("status", apr == null ? a.status() : apr.get("status"));
    m.put("approvalId", apr == null ? null : apr.get("id"));
    m.put("initiatorStaffId", a.initiatorStaffId());
    return m;
  }

  /** 审批单的状态、领取人（普通读，页面用） */
  Map<String, Object> approvalOf(String no) {
    List<Map<String, Object>> l = jdbc.query("SELECT id, status, claimed_by, claimed_by_name, claimed_at FROM approval WHERE approval_no = ?", (rs, i) -> {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("id", rs.getLong(1));
      m.put("status", rs.getString(2));
      m.put("claimedBy", rs.getObject(3, Long.class));
      m.put("claimedByName", rs.getString(4));
      m.put("claimedAt", rs.getObject(5, LocalDateTime.class));
      return m;
    }, no);
    return l.isEmpty() ? null : l.get(0);
  }

  // ------------------------------------------------------------------ 发起

  /** 发起：customerId、上级（客户号 / 推广码，空 = 顶级）、方案（顶级才用）、每格一行、原因、幂等号 */
  public record SubmitReq(Long customerId, String parent, Long planId, List<RowReq> rows, String reason, String requestId) {}

  public Map<String, Object> submit(AdminContext ctx, SubmitReq req) {
    if (req == null || req.customerId() == null) throw new BizException(400, "CUSTOMER_REQUIRED", "要选客户");
    long customerId = req.customerId();
    checkScope(ctx, customerId, "POST /api/admin/ib/apply");
    String requestId = req.requestId() == null || req.requestId().isBlank() ? null : req.requestId().strip();
    if (requestId != null && requestId.length() > 64) throw new BizException(400, "REQUEST_ID_INVALID", "请求号太长");
    if (requestId != null) {
      App done = repo.byRequest(requestId);
      if (done != null) return Map.of("no", done.no(), "status", done.status());
    }
    String why = req.reason() == null ? "" : req.reason().strip();
    if (why.isEmpty()) throw new BizException(400, "REASON_REQUIRED", "要写原因");
    if (why.codePointCount(0, why.length()) > REASON_MAX) throw new BizException(400, "REASON_TOO_LONG", "原因最多 500 个字", Map.of("max", REASON_MAX));
    if (!customers.kycVerified(customerId)) throw new BizException(400, "NOT_VERIFIED", "先完成认证");
    if (isIb(customerId)) throw new BizException(409, "ALREADY_IB", "这位客户已经是 IB");
    if (repo.openOf(customerId) != null) throw new BizException(409, "APPLY_PENDING", "已有在审申请");
    Long parent = resolveParent(req.parent());
    List<Long> chain = chainFor(parent);
    long plan = planFor(parent, req.planId());
    List<NewIbQuota.Row> rows = quota.check(plan, chain.size() + 1, rowsOf(req.rows()));
    Customers.Customer c = customers.get(customerId);
    // #177 方向 B（C3）：通过时要把客户的默认上级改成所选上级的客户（外键给它加共享锁），审批中心锁审批单之前要先把它和客户一起按升序锁上；
    // 所选上级建单后不变，它的客户号写进审批单 payload（审批事务里不能先普通读）
    Long parentCustomer = parent == null ? null : repo.customerOfNode(parent);
    String no = approvals.allocateNo();
    LocalDateTime now = ClockConfig.utc(clock);
    try {
      tx.executeWithoutResult(st -> {
        // 同一客户同时发起只能一张（R-07-03）：先锁客户行排队，锁住后再核一遍（锁是事务里第一句，之后的普通读看到的是锁住后的最新数据）；
        // 不排队直接插，几个人同时撞唯一键时 InnoDB 会互相死锁（真并发用例里测到过），回 500 而不是"已有在审申请"
        Customers.Locked locked = customers.lockAndRead(customerId);
        if (!locked.kycVerified()) throw new BizException(400, "NOT_VERIFIED", "先完成认证");
        if (isIb(customerId)) throw new BizException(409, "ALREADY_IB", "这位客户已经是 IB");
        if (repo.openOf(customerId) != null) throw new BizException(409, "APPLY_PENDING", "已有在审申请");
        repo.insert(no, requestId, customerId, IbApplyRepo.SRC_ADMIN, null, ctx.staffId(), parent, plan, new Draft(chain, rows), why, now);
        approvals.createWithNo(no, TYPE, no, summary(c), payload(customerId, parent, parentCustomer), Approval.BY_STAFF, ctx.staffId(), ctx.name(),
            Actor.staff(ctx.staffId(), ctx.name()), ctx.ip());
        audit.write(new Audit.Entry(Actor.staff(ctx.staffId(), ctx.name()), CATEGORY, OBJECT, no, "发起升级为 IB", Map.of(),
            draftAudit(parent, plan, chain, rows), Map.of("customer", c.no()), ctx.ip(), why, false));
        events.publishEvent(new IbApplyNotices.Submitted(no, customerId, IbApplyRepo.SRC_ADMIN, null));
      });
    } catch (DuplicateKeyException e) {
      if (requestId != null) {
        App done = repo.byRequest(requestId);
        if (done != null) return Map.of("no", done.no(), "status", done.status());
      }
      throw new BizException(409, "APPLY_PENDING", "已有在审申请");
    }
    return Map.of("no", no, "status", IbApplyRepo.PENDING);
  }

  static String summary(Customers.Customer c) {
    return "客户 " + c.no() + (c.name() == null || c.name().isBlank() ? "" : " " + c.name()) + " 升级为 IB";
  }

  Map<String, Object> draftAudit(Long parent, long plan, List<Long> chain, List<NewIbQuota.Row> rows) {
    Map<String, Object> m = new LinkedHashMap<>();
    Map<String, Object> p = ibView(parent);
    m.put("parent", p == null ? "无" : p.get("ibNo"));
    m.put("plan", quota.planName(plan));
    m.put("level", chain.size() + 1);
    List<String> cells = new ArrayList<>();
    for (NewIbQuota.Row r : rows) {
      if (r.values().stream().allMatch(x -> x == null)) continue;
      cells.add(r.cell().label() + "：" + String.join(" / ", r.values().stream().map(BigDecimal::toPlainString).toList()));
    }
    m.put("rates", String.join("；", cells));
    return m;
  }

  // ------------------------------------------------------------------ 审核人：详情、保存三步

  /** 审核页 / IB 申请页看的一张单；SP-08 或发起人能看 */
  public Map<String, Object> detail(AdminContext ctx, String no) {
    App a = repo.byNo(no);
    if (a == null || !(ctx.has("SP-08") || (a.initiatorStaffId() != null && a.initiatorStaffId() == ctx.staffId()))) {
      throw new BizException(404, "APPLY_NOT_FOUND", "没有这张申请");
    }
    Customers.Customer c = customers.get(a.customerId());
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("no", a.no());
    out.put("customerId", a.customerId());
    out.put("status", a.status());
    Map<String, Object> apr = approvalOf(a.no());
    out.put("approvalStatus", apr == null ? null : apr.get("status"));
    out.put("approvalId", apr == null ? null : apr.get("id"));
    out.put("claimedByName", apr == null ? null : apr.get("claimedByName"));
    boolean claimedByMe = apr != null && Approval.CLAIMED.equals(apr.get("status")) && java.util.Objects.equals(apr.get("claimedBy"), ctx.staffId());
    out.put("editable", claimedByMe && IbApplyRepo.PENDING.equals(a.status()));
    out.put("rev", a.rev());
    out.put("source", a.source());
    out.put("inviter", ibView(a.inviterIbId()));
    // AC-01-09：邀请链接注册时推广码一栏改填了别人的码 → 审批页写"注册时手填了 B1001"（上级、销售照手填的码；拟定上级仍是邀请人）
    out.put("typedPromoCode", IbApplyRepo.SRC_INVITE.equals(a.source()) ? jdbc.queryForList("SELECT promo_code FROM customer WHERE id = ? AND ref_source = ?",
        String.class, a.customerId(), Customers.REF_CODE).stream().findFirst().orElse(null) : null);
    out.put("customer", Map.of("no", c.no(), "name", c.name() == null ? "" : c.name()));
    boolean verified = customers.kycVerified(a.customerId());
    out.put("verified", verified);
    out.put("reason", app.crm.common.text.WalletMask.mask(a.reason())); // LB-11（crm-scope-fix#3）
    out.put("rejectReason", app.crm.common.text.WalletMask.mask(a.rejectReason()));
    Long defaultNode = defaultParentNode(c.parentIbId());
    out.put("defaultParent", ibView(defaultNode));
    out.put("parent", ibView(a.parentIbId()));
    out.put("parentChanged", !java.util.Objects.equals(a.parentIbId(), defaultNode));
    out.put("level", a.draft().members().size() + 1);
    out.put("plan", Map.of("id", a.planId(), "name", String.valueOf(quota.planName(a.planId()))));
    out.put("plans", a.parentIbId() == null ? quota.activePlans().stream().map(p -> Map.<String, Object>of("id", p.id(), "name", p.name())).toList()
        : List.of());
    out.put("members", membersView(a.draft().members()));
    Map<String, BigDecimal> caps = capsOf(a.planId());
    List<Map<String, Object>> rows = rowsView(a.draft().rows(), caps);
    out.put("rows", rows);
    List<Map<String, Object>> acc = accounts(a.customerId(), defaultNode);
    if (ctx.has(ACCOUNTS_PERM)) out.put("accounts", acc);
    // 没覆盖的用户组名也归 KH-15（组名能看出账号挂在哪个组；#122 🟡2 主会话定的默认：审批人都有 KH-15，待 Amos 确认）
    if (ctx.has(ACCOUNTS_PERM)) out.put("uncoveredGroups", uncovered(acc, caps));
    out.put("ib", a.ibId() == null ? null : ibView(a.ibId()));
    out.put("effectiveServer", a.effectiveServer() == null ? null : a.effectiveServer().toString().replace('T', ' '));
    // "通过"灰不灰：页面提示用，真正以审批事务里的判断为准（IbApplyHandler）
    List<Map<String, Object>> blockers = new ArrayList<>();
    if (!verified) blockers.add(Map.of("code", "NOT_VERIFIED"));
    if (rows.stream().anyMatch(r -> Boolean.TRUE.equals(r.get("over")))) blockers.add(Map.of("code", "OVER_CAP"));
    if (caps.isEmpty()) blockers.add(Map.of("code", "CAP_CHANGED"));
    if (a.parentIbId() != null) {
      List<Long> now = trees.chainOf(a.parentIbId());
      if (!now.equals(a.draft().members())) blockers.add(Map.of("code", "STRUCTURE_CHANGED"));
      Long parentPlan = quota.planOf(a.parentIbId());
      if (parentPlan == null || parentPlan != a.planId()) blockers.add(Map.of("code", "CAP_CHANGED"));
      Set<Long> ibs = new LinkedHashSet<>(now);
      for (ReviewScopeOps.Conflict x : scopes.activeOn(ibs)) {
        if (x.order().no().equals(a.no())) continue;
        blockers.add(Map.of("code", ReviewScopeOps.CONFLICT, "orderNo", x.order().no()));
        break;
      }
    }
    out.put("blockers", blockers);
    List<Map<String, Object>> history = new ArrayList<>();
    for (App r : repo.rejectedOf(a.customerId())) {
      if (r.no().equals(a.no())) continue;
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("no", r.no());
      m.put("reason", app.crm.common.text.WalletMask.mask(r.rejectReason())); // LB-11（crm-scope-fix#3）
      m.put("at", r.finishedAt() == null ? null : r.finishedAt().toString().replace('T', ' '));
      Map<String, Object> ra = approvalByNo(r.no());
      m.put("by", ra == null ? null : ra.get("finishedByName"));
      history.add(m);
    }
    out.put("rejectedBefore", history);
    return out;
  }

  /** 以前那张单是谁驳回的（审批步骤里的名字） */
  Map<String, Object> approvalByNo(String no) {
    List<Map<String, Object>> l = jdbc.query("SELECT s.staff_name FROM approval a JOIN approval_step s ON s.approval_id = a.id WHERE a.approval_no = ?"
        + " AND s.result = 'REJECTED' ORDER BY s.id DESC LIMIT 1", (rs, i) -> Map.<String, Object>of("finishedByName", rs.getString(1)), no);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 审核人保存三步（只有领取人、审核中能改；rev 对不上 → 409 STALE） */
  public record DraftReq(String parent, Long planId, List<RowReq> rows, Integer rev) {}

  /** 审批单 payload：客户、所选上级 IB 节点和它的客户号（审批事务里不能先普通读，#177 方向 B C3；#183 审查 🟡5 加 parentIb 好在锁后核对） */
  static String payload(long customerId, Long parentIb, Long parentCustomer) {
    return "{\"customerId\":" + customerId + ",\"parentIb\":" + parentIb + (parentCustomer == null ? "" : ",\"parentCustomer\":" + parentCustomer) + "}";
  }

  public Map<String, Object> saveDraft(AdminContext ctx, String no, DraftReq req) {
    App a = repo.byNo(no);
    if (a == null || !ctx.has("SP-08")) throw new BizException(404, "APPLY_NOT_FOUND", "没有这张申请");
    if (!IbApplyRepo.PENDING.equals(a.status())) throw new BizException(409, "NOT_PENDING", "这张申请已经不在审核中");
    Map<String, Object> apr = approvalOf(no);
    LocalDateTime now = ClockConfig.utc(clock);
    boolean mine = apr != null && Approval.CLAIMED.equals(apr.get("status")) && java.util.Objects.equals(apr.get("claimedBy"), ctx.staffId())
        && apr.get("claimedAt") != null && now.isBefore(((LocalDateTime) apr.get("claimedAt")).plusMinutes(approvals.claimMinutes()));
    if (!mine) throw new BizException(409, "NOT_CLAIMED", "先领取这张单（或领取已被释放，请重新领取）");
    if (req == null || req.rev() == null) throw new BizException(400, "REV_REQUIRED", "缺少版本号，请刷新");
    Long parent = resolveParent(req.parent());
    List<Long> chain = chainFor(parent);
    long plan = planFor(parent, req.planId());
    List<NewIbQuota.Row> rows = quota.check(plan, chain.size() + 1, rowsOf(req.rows()));
    Map<String, Object> before = draftAudit(a.parentIbId(), a.planId(), a.draft().members(), a.draft().rows());
    Map<String, Object> after = draftAudit(parent, plan, chain, rows);
    // #183 审查 🟡5：审批单 payload 记着所选上级和它的客户号（通过时先按升序锁），改了上级要同一事务里一起改；节点 → 客户号建好后不变，事务外读
    Long parentCustomer = parent == null ? null : repo.customerOfNode(parent);
    // #347 审查 crm-review#78 🟡1：上级节点查不到就不写，说清楚（resolveParent 只认现有节点，正常走不到）
    if (parent != null && parentCustomer == null) throw new BizException(409, "PARENT_NODE_MISSING", "所选上级 IB 的节点查不到，没有保存：请换一个上级，或联系技术处理");
    // 2026-12-23（#177）之前建的旧单 payload 里没有上级的客户号，审批时会回 OLD_APPLY_RESAVE；这里保存一次就补上（上级没变也写）
    boolean oldPayload = parent != null && Boolean.FALSE.equals(jdbc.queryForObject(
        "SELECT JSON_CONTAINS_PATH(payload_json, 'one', '$.parentCustomer') FROM approval WHERE approval_no = ?", Boolean.class, no));
    tx.executeWithoutResult(st -> {
      if (!repo.saveDraft(no, req.rev(), parent, plan, new Draft(chain, rows), now)) throw new BizException(409, "STALE", "单子刚被改过，请刷新");
      if (oldPayload || !java.util.Objects.equals(parent, a.parentIbId())) approvals.updatePayload(TYPE, no, payload(a.customerId(), parent, parentCustomer));
      audit.write(new Audit.Entry(Actor.staff(ctx.staffId(), ctx.name()), CATEGORY, OBJECT, no, "改 IB 申请", before, after, Map.of(), ctx.ip(), null, false));
    });
    return detail(ctx, no);
  }

  // ------------------------------------------------------------------ IB 申请列表（SP-08）

  static final Paging.CursorCols CURSOR = new Paging.CursorCols("ib_application", "x", "created_at", "id");

  public Paging.Page<Map<String, Object>> list(String status, String source, Integer size, String after) {
    return list(status, source, null, null, null, size, after);
  }

  /**
   * IB 申请列表，按发起时间段筛（第 6 批 B6-9d，LB-2 / AC-35-06 L8；"前端显式发"：span / from / to 都不给就不筛，页面总发、默认近 30 天；给了 stats 回起止）。
   * EXPLAIN 实测（测试库 76 张，2026-12-22）：按状态筛走 {@code idx_ib_application_status (status, created_at)}（range，倒序读）；不按状态时本表没有
   * created_at 打头的索引，扫 idx_ib_application_customer + filesort（量小：每个客户最多一张在审；要不要加索引记待统一修复）。
   */
  public Paging.Page<Map<String, Object>> list(String status, String source, String span, String from, String to, Integer size, String after) {
    Paging pg = Paging.of(size, after);
    StringBuilder where = new StringBuilder(" WHERE 1 = 1");
    List<Object> args = new ArrayList<>();
    app.crm.common.web.DayRange range = app.crm.common.web.DayRange.ofOptional(span, from, to, clock);
    if (range != null) {
      where.append(range.sql("x.created_at"));
      args.addAll(range.args());
    }
    if (status != null && !status.isBlank()) {
      String s = status.strip().toUpperCase(Locale.ROOT);
      if (!Set.of(IbApplyRepo.PENDING, IbApplyRepo.APPROVED, IbApplyRepo.REJECTED, IbApplyRepo.WITHDRAWN).contains(s)) {
        throw new BizException(400, "BAD_STATUS", "状态不对");
      }
      where.append(" AND x.status = ?");
      args.add(s);
    }
    if (source != null && !source.isBlank()) {
      String s = source.strip().toUpperCase(Locale.ROOT);
      if (!Set.of(IbApplyRepo.SRC_ADMIN, IbApplyRepo.SRC_INVITE).contains(s)) throw new BizException(400, "BAD_SOURCE", "来源不对");
      where.append(" AND x.source = ?");
      args.add(s);
    }
    // crm-proto-gap-2 H11（原型 ibapps）：统计卡 申请 / 待审 / 已通过 / 已驳回 / 已撤回，和总数同一个筛选、不受翻页影响
    Map<String, Object> agg = jdbc.queryForMap("SELECT COUNT(*) AS total, COALESCE(SUM(x.status = 'PENDING'), 0) AS pending,"
        + " COALESCE(SUM(x.status = 'APPROVED'), 0) AS approved, COALESCE(SUM(x.status = 'REJECTED'), 0) AS rejected,"
        + " COALESCE(SUM(x.status = 'WITHDRAWN'), 0) AS withdrawn FROM ib_application x" + where, args.toArray());
    Long total = ((Number) agg.get("total")).longValue();
    Map<String, Object> stats = new LinkedHashMap<>();
    for (String k : List.of("total", "pending", "approved", "rejected", "withdrawn")) stats.put(k, ((Number) agg.get(k)).longValue());
    List<Object> pageArgs = new ArrayList<>(args);
    String keyset = pg.keyset(CURSOR, false, pageArgs);
    pageArgs.add(pg.fetch());
    List<Map<String, Object>> rows = jdbc.query("SELECT x.id, x.order_no, x.status, x.source, x.created_at, c.customer_no, c.name, s.name AS initiator,"
        + " pc.customer_no AS parent_no, pc.name AS parent_name, ic.customer_no AS inviter_no, a.id AS approval_id, a.status AS approval_status, a.claimed_by_name"
        + " FROM ib_application x JOIN customer c ON c.id = x.customer_id LEFT JOIN staff s ON s.id = x.initiator_staff_id"
        + " LEFT JOIN ib_node pn ON pn.id = x.parent_ib_id LEFT JOIN customer pc ON pc.id = pn.customer_id"
        + " LEFT JOIN ib_node inode ON inode.id = x.inviter_ib_id LEFT JOIN customer ic ON ic.id = inode.customer_id"
        + " LEFT JOIN approval a ON a.approval_no = x.order_no" + where + keyset + " ORDER BY x.created_at DESC, x.id DESC LIMIT ?", (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong("id"));
          m.put("at", rs.getObject("created_at", LocalDateTime.class));
          m.put("no", rs.getString("order_no"));
          m.put("status", rs.getString("status"));
          m.put("approvalStatus", rs.getString("approval_status"));
          m.put("approvalId", rs.getObject("approval_id", Long.class));
          m.put("claimedByName", rs.getString("claimed_by_name"));
          m.put("source", rs.getString("source"));
          m.put("customerNo", rs.getString("customer_no"));
          m.put("customerName", rs.getString("name"));
          m.put("initiator", rs.getString("initiator"));
          m.put("parentNo", rs.getString("parent_no"));
          m.put("parentName", rs.getString("parent_name"));
          m.put("inviterNo", rs.getString("inviter_no"));
          m.put("createdAt", rs.getObject("created_at", LocalDateTime.class).toString().replace('T', ' '));
          return m;
        }, pageArgs.toArray());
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
    return new Paging.Page<>(items, total, pg.size(), next, app.crm.common.web.DayRange.withRange(stats, range));
  }
}
