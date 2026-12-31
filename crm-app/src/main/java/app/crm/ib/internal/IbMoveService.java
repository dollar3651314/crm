package app.crm.ib.internal;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalCenter;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.common.web.Paging;
import app.crm.customer.api.CustomerNo;
import app.crm.ib.api.IbTrees;
import app.crm.ib.api.ReviewScopeOps;
import app.crm.ib.api.ReviewScopeOps.Kind;
import app.crm.ib.api.ReviewScopeOps.Order;
import app.crm.ib.api.ReviewScopeOps.Scope;
import app.crm.ib.internal.IbMoveRepo.Affected;
import app.crm.ib.internal.IbMoveRepo.Draft;
import app.crm.ib.internal.IbMoveRepo.Moving;
import app.crm.rebate.api.MoveQuota;
import app.crm.rebate.api.NewIbQuota;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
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
 * IB 换上级（第 5 批 B5-7；说明书 R-10-06～R-10-10a、R-10-14、R-10-15；流程 ⑩-5～⑩-9；技术方案 6.6、6.6a）：
 * IB 详情"换上级"选新上级（"连同下线"默认勾）→ 影响清单（几个 IB、层级从几变几）→ 每条受影响的链重填一张额度表（上限按新顶级 IB 的方案）→
 * 写原因提交（IB-02）→ 审批中心（类型 {@link #TYPE}，IB-03，不能是发起人）→ 通过那一刻的写在 {@link IbMoveHandler}。
 *
 * <p>发起事务（契约 H 规矩第 4 条）：第一句按主键锁涉及的顶级 IB 行（{@link IbTrees#lockTop(java.util.Collection)}，不带 CTE，LockOrder 规则 13）
 * → {@link ReviewScopeOps#register}（在审互斥，冲突 409）→ 用锁住后读到的结构（{@link IbTrees#lockedParents()}）再算一遍，和页面预览时的不一样 → 409 请刷新重填。
 */
@Service
public class IbMoveService {
  public static final String TYPE = "IB_MOVE";
  static final String CATEGORY = "IB 结构";
  static final String OBJECT = "ib_move_order";
  static final int REASON_MAX = 500;
  static final Paging.CursorCols CURSOR = new Paging.CursorCols("ib_move_order", "x", "created_at", "id");

  private final JdbcTemplate jdbc;
  private final IbMoveRepo repo;
  private final ApprovalCenter approvals;
  private final MoveQuota quota;
  private final NewIbQuota plans;
  private final IbTrees trees;
  private final ReviewScopeOps scopes;
  private final Audit audit;
  private final Clock clock;
  private final TransactionTemplate tx;
  private final ApplicationEventPublisher events;

  public IbMoveService(JdbcTemplate jdbc, IbMoveRepo repo, @Lazy ApprovalCenter approvals, MoveQuota quota, NewIbQuota plans, IbTrees trees,
      ReviewScopeOps scopes, Audit audit, Clock clock, PlatformTransactionManager txm, ApplicationEventPublisher events) {
    this.jdbc = jdbc;
    this.repo = repo;
    this.approvals = approvals;
    this.quota = quota;
    this.plans = plans;
    this.trees = trees;
    this.scopes = scopes;
    this.audit = audit;
    this.clock = clock;
    this.tx = new TransactionTemplate(txm);
    this.events = events;
  }

  // ------------------------------------------------------------------ 小件

  /** 页面填的 IB：本人的客户号或推广码 → ib_node.id；找不到 → 400 IB_NOT_FOUND（页面不给人看内部 id，同 PR #43 审查） */
  long resolveIb(String ref, String what) {
    if (ref == null || ref.isBlank()) throw new BizException(400, "IB_REQUIRED", "要填" + what + "的客户号或推广码");
    var no = CustomerNo.normalize(ref);
    if (no.isPresent()) {
      List<Long> l = jdbc.queryForList("SELECT n.id FROM ib_node n JOIN customer c ON c.id = n.customer_id WHERE c.customer_no = ?", Long.class, no.get());
      if (!l.isEmpty()) return l.get(0);
    }
    String key = ref.strip().replace(" ", "").replace("-", "").toUpperCase(Locale.ROOT);
    List<Long> l = jdbc.queryForList("SELECT id FROM ib_node WHERE promo_code = ?", Long.class, key);
    if (!l.isEmpty()) return l.get(0);
    throw new BizException(400, "IB_NOT_FOUND", "没有这个 IB：请填" + what + "的客户号或推广码");
  }

  /** IB 给页面看：客户号、名字、层级 */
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

  /** 普通读的"IB → 上级"：被搬 IB 的子树、它往上的链、新上级往上的链（发起前、预览用） */
  Map<Long, Long> plainParents(long ib, long newParent) {
    Map<Long, Long> out = new HashMap<>();
    for (IbTrees.Node n : trees.subtree(ib)) out.put(n.id(), n.parentId());
    for (long b : new long[] {ib, newParent}) {
      List<Long> chain = trees.chainOf(b);
      for (int i = 0; i < chain.size(); i++) out.put(chain.get(i), i == 0 ? null : chain.get(i - 1));
    }
    return out;
  }

  /** 要改默认上级的客户（被搬 IB 本人 → 新上级；不连同下线时直属下级本人 → 原上级） */
  List<Moving> movingCustomers(IbMoves.Result r) {
    Set<Long> ids = new TreeSet<>();
    ids.add(r.ib());
    ids.add(r.newParent());
    if (r.oldParent() != null) ids.add(r.oldParent());
    if (!r.withSubtree()) ids.addAll(r.children());
    Map<Long, IbTrees.Node> n = trees.nodes(ids);
    List<Moving> out = new ArrayList<>();
    out.add(new Moving(n.get(r.ib()).customerId(), r.oldParent(), r.newParent(), n.get(r.newParent()).customerId()));
    if (!r.withSubtree()) {
      for (Long c : r.children()) {
        out.add(new Moving(n.get(c).customerId(), r.ib(), r.oldParent(), r.oldParent() == null ? null : n.get(r.oldParent()).customerId()));
      }
    }
    return out;
  }

  List<Affected> affected(IbMoves.Result r) {
    List<Affected> out = new ArrayList<>();
    r.levels().forEach((ib, lv) -> out.add(new Affected(ib, lv[0], lv[1], r.parents().containsKey(ib))));
    return out;
  }

  static List<NewIbQuota.Row> rowsOf(List<IbApplyService.RowReq> in) {
    return IbApplyService.rowsOf(in);
  }

  // ------------------------------------------------------------------ 预览（弹窗 + 重填页）

  /**
   * 换上级预览：被搬 IB、原上级、新上级、影响清单（层级从几变几）、方案（新顶级 IB 的）、跨不跨树、每条受影响的链一张表（预填）、压着的在审单。
   * 成环、超过 5 级、新上级没方案 → 400（页面提示，不能下一步）。
   */
  public Map<String, Object> preview(String ibRef, String parentRef, boolean withSubtree) {
    long ib = resolveIb(ibRef, "要换上级的 IB ");
    long np = resolveIb(parentRef, "新上级 ");
    IbMoves.Result r = IbMoves.compute(plainParents(ib, np), ib, np, withSubtree);
    MoveQuota.Prefill p = quota.prefill(np, r.chains());
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("ib", ibView(ib));
    out.put("oldParent", ibView(r.oldParent()));
    out.put("newParent", ibView(np));
    out.put("withSubtree", withSubtree);
    out.put("plan", Map.of("id", p.planId(), "name", p.planName()));
    Long oldPlan = plans.planOf(ib);
    out.put("crossTree", !Objects.equals(oldPlan, p.planId()));
    out.put("affected", affectedView(affected(r)));
    out.put("chains", chainsView(p.chains(), Map.of()));
    List<Map<String, Object>> pending = new ArrayList<>();
    for (ReviewScopeOps.Conflict c : scopes.activeOn(r.scopeIbs())) pending.add(Map.of("orderType", c.order().type(), "orderNo", c.order().no()));
    out.put("pending", pending);
    return out;
  }

  List<Map<String, Object>> affectedView(List<Affected> l) {
    List<Map<String, Object>> out = new ArrayList<>();
    for (Affected a : l) {
      Map<String, Object> m = new LinkedHashMap<>(Objects.requireNonNullElse(ibView(a.ib()), Map.of()));
      m.put("from", a.from());
      m.put("to", a.to());
      m.put("parentChanged", a.parentChanged());
      out.add(m);
    }
    return out;
  }

  List<Map<String, Object>> chainsView(List<MoveQuota.Chain> chains, Map<String, BigDecimal> caps) {
    List<Map<String, Object>> out = new ArrayList<>();
    for (MoveQuota.Chain c : chains) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("bottom", ibView(c.bottom()));
      List<Map<String, Object>> members = new ArrayList<>();
      for (Long id : c.members()) members.add(ibView(id));
      m.put("members", members);
      m.put("rows", IbApplyService.rowsView(c.rows(), caps));
      out.add(m);
    }
    return out;
  }

  // ------------------------------------------------------------------ 发起

  /** 一条链的重填：链底（IB 客户号）、每格一行（值按这条链的新人员，顶级 → 链底） */
  public record ChainReq(String bottom, List<IbApplyService.RowReq> rows) {}

  /** 发起：被搬 IB、新上级（客户号 / 推广码）、连同下线（默认 true）、每条链的额度、原因、幂等号 */
  public record SubmitReq(String ib, String parent, Boolean withSubtree, List<ChainReq> chains, String reason, String requestId) {}

  public Map<String, Object> submit(AdminContext ctx, SubmitReq req) {
    if (req == null) throw new BizException(400, "IB_REQUIRED", "要选 IB");
    String requestId = req.requestId() == null || req.requestId().isBlank() ? null : req.requestId().strip();
    if (requestId != null && requestId.length() > 64) throw new BizException(400, "REQUEST_ID_INVALID", "请求号太长");
    if (requestId != null) {
      IbMoveRepo.Order done = repo.byRequest(requestId);
      if (done != null) return Map.of("no", done.no(), "status", done.status());
    }
    String why = req.reason() == null ? "" : req.reason().strip();
    if (why.isEmpty()) throw new BizException(400, "REASON_REQUIRED", "要写原因");
    if (why.codePointCount(0, why.length()) > REASON_MAX) throw new BizException(400, "REASON_TOO_LONG", "原因最多 500 个字", Map.of("max", REASON_MAX));
    long ib = resolveIb(req.ib(), "要换上级的 IB ");
    long np = resolveIb(req.parent(), "新上级 ");
    boolean withSubtree = req.withSubtree() == null || req.withSubtree();
    IbMoves.Result r0 = IbMoves.compute(plainParents(ib, np), ib, np, withSubtree);
    Long plan = plans.planOf(np);
    if (plan == null) throw new BizException(400, "PARENT_NO_PLAN", "新上级还没有返佣方案，先给它的顶级 IB 应用方案");
    // 页面按链底的客户号给每条链的额度；受影响的链一条都不能少（R-10-08）
    Map<Long, List<IbApplyService.RowReq>> given = new HashMap<>();
    for (ChainReq c : req.chains() == null ? List.<ChainReq>of() : req.chains()) {
      if (c == null) continue;
      given.put(resolveIb(c.bottom(), "链底 IB "), c.rows());
    }
    List<MoveQuota.Chain> chains = new ArrayList<>();
    for (Map.Entry<Long, List<Long>> e : r0.chains().entrySet()) {
      if (!given.containsKey(e.getKey())) {
        throw new BizException(400, "CHAIN_MISSING", "受影响的每条链都要重填额度", Map.of("chain", String.valueOf(ibView(e.getKey()).get("ibNo"))));
      }
      chains.add(new MoveQuota.Chain(e.getKey(), e.getValue(), rowsOf(given.get(e.getKey()))));
    }
    // 逐条校验：哪条链不对，错误里带这条链链底的客户号（不给 ib_node 的 id）
    List<MoveQuota.Chain> checked = new ArrayList<>();
    for (MoveQuota.Chain c : chains) {
      try {
        checked.addAll(quota.check(plan, List.of(c)));
      } catch (BizException e) {
        if (e.status() != 400) throw e;
        Map<String, Object> extra = new LinkedHashMap<>(e.extra());
        extra.put("chain", String.valueOf(ibView(c.bottom()).get("ibNo")));
        throw new BizException(400, e.code(), e.getMessage(), extra);
      }
    }
    List<Moving> customers = movingCustomers(r0);
    Draft draft = new Draft(affected(r0), checked, customers);
    String no = approvals.allocateNo();
    LocalDateTime now = ClockConfig.utc(clock);
    Set<Long> customerIds = new TreeSet<>();
    for (Moving m : customers) customerIds.add(m.customer());
    // #177 方向 B（C3）：跟着走的客户默认上级要改成新上级的客户（外键给它加共享锁），审批中心锁审批单之前和这些客户一起按升序先锁上
    //（连同下线 / 不连同下线时各客户的新上级可能不同：直属下级挂回原上级），全部写进 payload
    Set<Long> toCustomers = new TreeSet<>();
    for (Moving m : customers) if (m.toCustomer() != null) toCustomers.add(m.toCustomer());
    String payload = "{\"ib\":" + ib + ",\"plan\":" + plan + ",\"customers\":" + customerIds + ",\"toCustomers\":" + toCustomers + "}";
    try {
      tx.executeWithoutResult(st -> {
        // 第一句：按主键锁两棵树的顶级（不带 CTE，快照定在拿到锁之后，LockOrder 规则 13）；锁住后发现已不是顶级 → 409 重来
        if (!trees.lockTop(r0.tops())) throw new BizException(409, ReviewScopeOps.STRUCTURE_BUSY, "结构正在变化，请稍后再试");
        Order order = new Order(TYPE, no);
        scopes.register(order, Kind.IB_MOVE, new Scope(r0.scopeIbs(), r0.scopeChains(), Set.of()));
        // 锁住后的结构再算一遍：和预览时不一样（等锁期间别人改了结构）→ 请刷新重填
        IbMoves.Result r = IbMoves.compute(trees.lockedParents(), ib, np, withSubtree);
        if (!r.chains().equals(r0.chains()) || !r.scopeIbs().equals(r0.scopeIbs())) {
          throw new BizException(409, ReviewScopeOps.STRUCTURE_CHANGED, "结构刚变了，请刷新后重填");
        }
        repo.insert(no, requestId, ib, r.oldParent(), np, withSubtree, plan, draft, why, ctx.staffId(), now);
        approvals.createWithNo(no, TYPE, no, summary(ib, np, withSubtree), payload, Approval.BY_STAFF, ctx.staffId(), ctx.name(),
            Actor.staff(ctx.staffId(), ctx.name()), ctx.ip());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("ib", ibView(ib).get("ibNo"));
        after.put("oldParent", r.oldParent() == null ? "无" : ibView(r.oldParent()).get("ibNo"));
        after.put("newParent", ibView(np).get("ibNo"));
        after.put("withSubtree", withSubtree);
        after.put("chains", checked.size());
        audit.write(new Audit.Entry(Actor.staff(ctx.staffId(), ctx.name()), CATEGORY, OBJECT, no, "发起 IB 换上级", Map.of(), after, Map.of(), ctx.ip(), why,
            true));
        events.publishEvent(new IbMoveNotices.Submitted(no, ctx.staffId()));
      });
    } catch (DuplicateKeyException e) {
      if (requestId != null) {
        IbMoveRepo.Order done = repo.byRequest(requestId);
        if (done != null) return Map.of("no", done.no(), "status", done.status());
      }
      throw e;
    }
    return Map.of("no", no, "status", IbMoveRepo.PENDING);
  }

  String summary(long ib, long np, boolean withSubtree) {
    return "IB " + ibView(ib).get("ibNo") + " 换上级到 " + ibView(np).get("ibNo") + (withSubtree ? "（连同下线）" : "（不连同下线）");
  }

  // ------------------------------------------------------------------ 单子：详情、列表

  /** 一张换上级单（审批页、IB 详情用） */
  public Map<String, Object> detail(String no) {
    IbMoveRepo.Order o = repo.byNo(no);
    if (o == null) throw new BizException(404, "MOVE_NOT_FOUND", "没有这张单");
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("no", o.no());
    out.put("status", o.status());
    out.put("ib", ibView(o.ibId()));
    out.put("oldParent", ibView(o.oldParentIbId()));
    out.put("newParent", ibView(o.newParentIbId()));
    out.put("withSubtree", o.withSubtree());
    out.put("plan", Map.of("id", o.planId(), "name", String.valueOf(plans.planName(o.planId()))));
    out.put("affected", affectedView(o.draft().affected()));
    Map<String, BigDecimal> caps = new LinkedHashMap<>();
    try {
      for (NewIbQuota.Row r : plans.prefill(null, o.planId(), List.of()).rows()) caps.put(r.cell().key(), r.cap());
    } catch (BizException e) {
      // 方案没有生效版本：没有上限
    }
    out.put("chains", chainsView(o.draft().chains(), caps));
    out.put("reason", app.crm.common.text.WalletMask.mask(o.reason())); // LB-11（crm-scope-fix#3）
    out.put("rejectReason", app.crm.common.text.WalletMask.mask(o.rejectReason()));
    out.put("initiator", jdbc.queryForList("SELECT name FROM staff WHERE id = ?", String.class, o.initiatorStaffId()).stream().findFirst().orElse(null));
    out.put("createdAt", o.createdAt().toString().replace('T', ' '));
    out.put("effectiveServer", o.effectiveServer() == null ? null : o.effectiveServer().toString().replace('T', ' '));
    List<Map<String, Object>> apr = jdbc.query("SELECT id, status FROM approval WHERE approval_no = ?",
        (rs, i) -> Map.<String, Object>of("id", rs.getLong(1), "status", rs.getString(2)), no);
    out.put("approvalId", apr.isEmpty() ? null : apr.get(0).get("id"));
    out.put("approvalStatus", apr.isEmpty() ? null : apr.get(0).get("status"));
    return out;
  }

  /** 换上级单列表（分页；状态可筛） */
  public Paging.Page<Map<String, Object>> list(String status, Integer size, String after) {
    Paging pg = Paging.of(size, after);
    StringBuilder where = new StringBuilder(" WHERE 1 = 1");
    List<Object> args = new ArrayList<>();
    if (status != null && !status.isBlank()) {
      String s = status.strip().toUpperCase(Locale.ROOT);
      if (!Set.of(IbMoveRepo.PENDING, IbMoveRepo.APPROVED, IbMoveRepo.REJECTED, IbMoveRepo.WITHDRAWN).contains(s)) {
        throw new BizException(400, "BAD_STATUS", "状态不对");
      }
      where.append(" AND x.status = ?");
      args.add(s);
    }
    Long total = jdbc.queryForObject("SELECT COUNT(*) FROM ib_move_order x" + where, Long.class, args.toArray());
    List<Object> pageArgs = new ArrayList<>(args);
    String keyset = pg.keyset(CURSOR, false, pageArgs);
    pageArgs.add(pg.fetch());
    List<Map<String, Object>> rows = jdbc.query("SELECT x.id, x.created_at, x.order_no, x.status, x.with_subtree, x.effective_server, c.customer_no, c.name,"
        + " oc.customer_no AS old_no, nc.customer_no AS new_no, s.name AS initiator, a.id AS approval_id FROM ib_move_order x"
        + " JOIN ib_node n ON n.id = x.ib_id JOIN customer c ON c.id = n.customer_id"
        + " LEFT JOIN ib_node o ON o.id = x.old_parent_ib_id LEFT JOIN customer oc ON oc.id = o.customer_id"
        + " JOIN ib_node np ON np.id = x.new_parent_ib_id JOIN customer nc ON nc.id = np.customer_id"
        + " LEFT JOIN staff s ON s.id = x.initiator_staff_id LEFT JOIN approval a ON a.approval_no = x.order_no" + where + keyset
        + " ORDER BY x.created_at DESC, x.id DESC LIMIT ?", (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong("id"));
          m.put("at", rs.getObject("created_at", LocalDateTime.class));
          m.put("no", rs.getString("order_no"));
          m.put("status", rs.getString("status"));
          m.put("ibNo", rs.getString("customer_no"));
          m.put("ibName", rs.getString("name"));
          m.put("oldParentNo", rs.getString("old_no"));
          m.put("newParentNo", rs.getString("new_no"));
          m.put("withSubtree", rs.getBoolean("with_subtree"));
          m.put("initiator", rs.getString("initiator"));
          m.put("approvalId", rs.getObject("approval_id", Long.class));
          LocalDateTime eff = rs.getObject("effective_server", LocalDateTime.class);
          m.put("effectiveServer", eff == null ? null : eff.toString().replace('T', ' '));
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
    return new Paging.Page<>(items, total == null ? 0 : total, pg.size(), next, Map.of());
  }
}
