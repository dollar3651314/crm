package app.crm.rebate.internal;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalCenter;
import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.web.Paging;
import app.crm.ib.api.IbTrees;
import app.crm.ib.api.ReviewScopeOps;
import app.crm.ib.api.ReviewScopeOps.Kind;
import app.crm.ib.api.ReviewScopeOps.Order;
import app.crm.ib.api.ReviewScopeOps.Scope;
import app.crm.rebate.internal.Cells.Cap;
import app.crm.rebate.internal.Cells.Cell;
import app.crm.rebate.internal.Cells.Quota;
import app.crm.rebate.internal.Cells.Rate;
import app.crm.rebate.internal.PlanRepo.ChainVersion;
import app.crm.rebate.internal.PlanRepo.Plan;
import app.crm.rebate.internal.PlanRepo.Version;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 返佣方案与链路额度的发起一侧（说明书 09 R-09-01～R-09-16；技术方案 6.6a、6.8；第 5 批 B5-1）。
 *
 * <p><b>发起事务的顺序</b>（锁顺序 客户行 → IB 节点（顶级）→ IB 节点（其余）→ 在审登记 → 版本 → … → 审批单；LockOrder 规则 8 / 9）：
 * 事务外先普通读算好范围和校验（给用户的出错提示）；进事务后第一件事是 {@link ReviewScopeOps#register}（锁顶级、判冲突、登记），
 * 再锁方案行（{@link PlanRepo#lockPlan}），之后普通读重算范围，和事务外算的不一样 → 409 {@link ReviewScopeOps#STRUCTURE_BUSY}（整个事务回滚，页面提示稍后再试）。
 * <b>注意快照并不晚于加锁</b>：RR 下事务的快照在第一句普通读时定；register 里锁顶级那句 {@code FOR UPDATE OF t} 的 CTE 部分（往上找顶级）是普通读，
 * 在等锁之前就把快照定了，所以锁住之后的普通读可能看不到等锁期间别人提交的改动（RR 快照早于加锁，同类第 3 次，项目索引问题索引）。
 * 事务里这份重算只能尽早发现变化；真正兜底的是：唯一键（同一方案 / 同一条链同时一个待复核版本）、带条件的更新（{@code submitDraft} 只改草稿）、
 * 在审登记的加锁读判冲突，以及复核通过时锁住后按加锁读到的结构重算（{@link RebateReview}）。审批单号在事务外取（项目地图第 33 条）。
 */
@Service
public class RebateService {
  public static final String RB_PLAN = "RB_PLAN";
  public static final String RB_QUOTA = "RB_QUOTA";
  public static final String RB_APPLY = "RB_APPLY";
  static final String CATEGORY = "返佣";
  static final String OBJ_PLAN = "rebate_plan";
  static final String OBJ_CHAIN = "chain_quota";
  public static final String PENDING_EXISTS = "PENDING_EXISTS";
  static final int REASON_MAX = 500;

  private final PlanRepo repo;
  private final IbTrees trees;
  private final ReviewScopeOps scopes;
  private final ApprovalCenter approvals;
  private final Audit audit;
  private final Clock clock;
  private final TransactionTemplate tx;

  public RebateService(PlanRepo repo, IbTrees trees, ReviewScopeOps scopes, ApprovalCenter approvals, Audit audit, Clock clock, PlatformTransactionManager txm) {
    this.repo = repo;
    this.trees = trees;
    this.scopes = scopes;
    this.approvals = approvals;
    this.audit = audit;
    this.clock = clock;
    this.tx = new TransactionTemplate(txm);
  }

  LocalDateTime now() {
    return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
  }

  private <T> T inTx(Supplier<T> body) {
    try {
      return tx.execute(s -> body.get());
    } catch (DuplicateKeyException e) {
      // 生成列唯一键兜底（同一方案 / 同一条链同时一个待复核版本，6.8）；方案名唯一
      throw new BizException(409, PENDING_EXISTS, "已有待复核版本，等复核完再提交");
    }
  }

  private static String reason(String r) {
    if (r == null || r.isBlank()) throw new BizException(400, "REASON_REQUIRED", "原因必填");
    String s = r.strip();
    if (s.codePointCount(0, s.length()) > REASON_MAX) throw new BizException(400, "REASON_TOO_LONG", "原因最多 " + REASON_MAX + " 个字");
    return s;
  }

  private static BizException busy() {
    return new BizException(409, ReviewScopeOps.STRUCTURE_BUSY, "结构正在变化，请稍后再试");
  }

  private Audit.Actor actor(AdminContext ctx) {
    return Audit.Actor.staff(ctx.staffId(), ctx.name());
  }

  private Plan plan(long planId) {
    Plan p = repo.plan(planId);
    if (p == null) throw new BizException(404, "PLAN_NOT_FOUND", "没有这个方案");
    return p;
  }

  /** 格子只能选镜像里在用的用户组、产品组、产品（R-09-03、R-08-09） */
  void checkCellsExist(List<Cap> caps) {
    Set<String> groups = new TreeSet<>(repo.groups());
    Map<String, String> symbols = repo.liveSymbols();
    Set<String> symbolGroups = new TreeSet<>();
    for (String path : symbols.values()) {
      String g = PlanRepo.symbolGroupOf(path);
      if (!g.isEmpty()) symbolGroups.add(g);
    }
    for (Cap c : caps) {
      if (!groups.contains(c.cell().group())) throw new BizException(400, "GROUP_UNKNOWN", "没有这个用户组：" + c.cell().group());
      if (!c.cell().symbol().isEmpty() && !symbols.containsKey(c.cell().symbol())) {
        throw new BizException(400, "SYMBOL_UNAVAILABLE", "没有这个产品或已在 MT5 删除：" + c.cell().symbol());
      }
      if (!c.cell().symbolGroup().isEmpty() && !symbolGroups.contains(c.cell().symbolGroup())) {
        throw new BizException(400, "SYMBOL_GROUP_UNKNOWN", "没有这个产品组：" + c.cell().symbolGroup());
      }
    }
  }

  // ------------------------------------------------------------------ 新建、存草稿

  /** 新建方案（⑨-1～⑨-3）：存成草稿 v1 */
  public long create(AdminContext ctx, String name, List<Cap> cells) {
    String n = name == null ? "" : name.strip();
    if (n.isEmpty() || n.codePointCount(0, n.length()) > 64) throw new BizException(400, "NAME_INVALID", "方案名称必填（最多 64 个字）");
    List<Cap> caps = Cells.caps(cells);
    checkCellsExist(caps);
    if (repo.nameTaken(n)) throw new BizException(409, "NAME_TAKEN", "已有同名方案");
    LocalDateTime now = now();
    try {
      return tx.execute(s -> {
        long id = repo.insertPlan(n, ctx.staffId(), now);
        long vid = repo.insertPlanVersion(id, 1, "DRAFT", Cells.capsJson(caps), null, null, null, ctx.staffId(), now);
        audit.write(new Audit.Entry(actor(ctx), CATEGORY, OBJ_PLAN, String.valueOf(id), "新建返佣方案", null,
            Map.of("name", n, "version", 1, "versionId", vid, "cells", caps.size()), null, ctx.ip(), null, false));
        return id;
      });
    } catch (DuplicateKeyException e) {
      throw new BizException(409, "NAME_TAKEN", "已有同名方案");
    }
  }

  /** 存草稿（改上限、加格子）：有待复核版本时不让存（R-09-04） */
  public void saveDraft(AdminContext ctx, long planId, List<Cap> cells) {
    plan(planId);
    List<Cap> caps = Cells.caps(cells);
    checkCellsExist(caps);
    LocalDateTime now = now();
    inTx(() -> {
      if (repo.lockPlan(planId) == null) throw new BizException(404, "PLAN_NOT_FOUND", "没有这个方案");
      Version open = repo.openVersion(planId);
      if (open != null && "PENDING".equals(open.status())) throw pendingExists(open);
      long vid;
      if (open != null) {
        repo.updateDraft(open.id(), Cells.capsJson(caps), now);
        vid = open.id();
      } else {
        vid = repo.insertPlanVersion(planId, repo.nextPlanVersionNo(planId), "DRAFT", Cells.capsJson(caps), null, null, null, ctx.staffId(), now);
      }
      audit.write(new Audit.Entry(actor(ctx), CATEGORY, OBJ_PLAN, String.valueOf(planId), "保存方案草稿", null, Map.of("versionId", vid, "cells", caps.size()),
          null, ctx.ip(), null, false));
      return null;
    });
  }

  private static BizException pendingExists(Version v) {
    return new BizException(409, PENDING_EXISTS, "已有待复核版本（" + v.approvalNo() + "），等复核完再改",
        v.approvalNo() == null ? Map.of() : Map.of("orderNo", v.approvalNo()));
  }

  // ------------------------------------------------------------------ 提交方案复核

  /** 一条链要提交的额度（页面每条链一张表） */
  public record ChainInput(long bottomIbId, List<Rate> rates) {}

  /** 这些链在这些上限下超额的（链底 → 超额的格子和合计） */
  Map<Long, Map<Cell, BigDecimal>> overChains(Map<Long, ChainVersion> chains, Map<Cell, BigDecimal> caps) {
    Map<Long, Map<Cell, BigDecimal>> out = new LinkedHashMap<>();
    for (ChainVersion c : chains.values()) {
      Map<Cell, BigDecimal> o = Cells.over(c.quota(), caps);
      if (!o.isEmpty()) out.put(c.bottom(), o);
    }
    return out;
  }

  private Map<Long, ChainVersion> chainsUsing(long planId) {
    return repo.activeChains(repo.ibsUsing(planId));
  }

  /** 校验每条要提交的链，返回 链底 → 额度 */
  private Map<Long, Quota> quotas(List<ChainInput> chains, Map<Long, List<Long>> members, Map<Cell, BigDecimal> caps, Map<Long, IbTrees.Node> names) {
    Map<Long, Quota> out = new LinkedHashMap<>();
    for (ChainInput c : chains == null ? List.<ChainInput>of() : chains) {
      if (c == null) throw new BizException(400, "CHAIN_INVALID", "链不完整");
      List<Long> m = members.get(c.bottomIbId());
      if (m == null) throw new BizException(400, "CHAIN_NOT_EXPECTED", "这条链不在这次要改的范围里：" + c.bottomIbId());
      if (out.put(c.bottomIbId(), Cells.quota(m, c.rates(), caps, chainName(m, names))) != null) {
        throw new BizException(400, "CHAIN_DUPLICATE", "同一条链提交了两次");
      }
    }
    return out;
  }

  static String chainName(List<Long> members, Map<Long, IbTrees.Node> names) {
    List<String> l = new ArrayList<>();
    for (Long id : members) l.add(names.containsKey(id) ? names.get(id).name() : String.valueOf(id));
    return String.join(" → ", l);
  }

  /**
   * 提交方案复核（⑨-4）：cells 为空时提交现有草稿。调低上限后超额的链（R-09-08）必须在 chains 里带全、都改到新上限内，
   * 方案和这些链一起复核、一起生效；这时按"方案调低上限"登记在审互斥（链、成员、方案）。返回审批单号。
   */
  public Map<String, Object> submit(AdminContext ctx, long planId, List<Cap> cells, String why, List<ChainInput> chains) {
    Plan p = plan(planId);
    String reason = reason(why);
    Version open = repo.openVersion(planId);
    if (open != null && "PENDING".equals(open.status())) throw pendingExists(open);
    List<Cap> caps;
    if (cells != null && !cells.isEmpty()) {
      caps = Cells.caps(cells);
      checkCellsExist(caps);
    } else {
      if (open == null) throw new BizException(400, "CELLS_REQUIRED", "没有草稿，先填格子上限");
      caps = open.caps();
    }
    Map<Cell, BigDecimal> capMap = Cells.capMap(caps);
    Map<Long, Map<Cell, BigDecimal>> over = repo.activeVersion(planId) == null ? Map.of() : overChains(chainsUsing(planId), capMap);
    Map<Long, List<Long>> members = new LinkedHashMap<>();
    for (Long b : over.keySet()) members.put(b, trees.chainOf(b));
    Set<Long> allIbs = new TreeSet<>();
    members.values().forEach(allIbs::addAll);
    Map<Long, IbTrees.Node> names = trees.nodes(allIbs);
    Map<Long, Quota> q = quotas(chains, members, capMap, names);
    if (!q.keySet().equals(over.keySet())) {
      List<Map<String, Object>> list = new ArrayList<>();
      for (Map.Entry<Long, Map<Cell, BigDecimal>> e : over.entrySet()) {
        if (q.containsKey(e.getKey())) continue;
        list.add(Map.of("bottomIbId", e.getKey(), "chain", chainName(members.get(e.getKey()), names), "cells", e.getValue().keySet().stream().map(Cell::key).toList()));
      }
      throw new BizException(400, "OVER_CHAINS", "还有 " + list.size() + " 条链超上限", Map.of("chains", list));
    }
    String no = approvals.allocateNo();
    LocalDateTime now = now();
    String summary = trim("方案 " + p.name() + (q.isEmpty() ? "" : "（一起改 " + q.size() + " 条链）") + " · " + reason);
    Set<Long> tops = new TreeSet<>();
    for (List<Long> m : members.values()) tops.add(m.get(0));
    return inTx(() -> {
      // 第一句只按主键锁这些超额链的顶级 IB（不带 CTE、不定快照）：register 锁顶级那句是递归 CTE，等锁前就定了快照，
      // 等锁期间 IB 申请"通过"新挂上的超额链，下面 over2 的普通读会看不到（问题索引"RR 快照早于加锁"第 4 次，LockOrder 规则 13）
      if (!trees.lockTop(tops)) throw busy();
      if (!q.isEmpty()) scopes.register(new Order(RB_PLAN, no), Kind.PLAN_LOWER_CAP, new Scope(allIbs, q.keySet(), Set.of(planId)));
      if (repo.lockPlan(planId) == null) throw new BizException(404, "PLAN_NOT_FOUND", "没有这个方案");
      Version fresh = repo.openVersion(planId);
      if (fresh != null && "PENDING".equals(fresh.status())) throw pendingExists(fresh);
      Map<Long, Map<Cell, BigDecimal>> over2 = repo.activeVersion(planId) == null ? Map.of() : overChains(chainsUsing(planId), capMap);
      if (!over2.keySet().equals(over.keySet())) throw new BizException(409, ReviewScopeOps.STRUCTURE_BUSY, "超额的链有变化，请刷新后重填");
      for (Long b : q.keySet()) if (!trees.chainOf(b).equals(members.get(b))) throw busy();
      long vid;
      if (fresh != null) {
        if (!repo.submitDraft(fresh.id(), Cells.capsJson(caps), reason, RB_PLAN, no, now)) throw busy();
        vid = fresh.id();
      } else {
        vid = repo.insertPlanVersion(planId, repo.nextPlanVersionNo(planId), "PENDING", Cells.capsJson(caps), reason, RB_PLAN, no, ctx.staffId(), now);
      }
      for (Map.Entry<Long, Quota> e : q.entrySet()) {
        repo.insertChainVersion(e.getKey(), repo.nextChainVersionNo(e.getKey()), "PENDING", "PLAN", planId, Cells.quotaJson(e.getValue()), reason, RB_PLAN, no,
            ctx.staffId(), now);
      }
      approvals.createWithNo(no, RB_PLAN, String.valueOf(vid), summary, payload(planId, null, q.keySet(), customers(names.values())), Approval.BY_STAFF, ctx.staffId(),
          ctx.name(), actor(ctx), ctx.ip());
      audit.write(new Audit.Entry(actor(ctx), CATEGORY, OBJ_PLAN, String.valueOf(planId), "提交方案复核", null,
          Map.of("approvalNo", no, "versionId", vid, "chains", q.size()), null, ctx.ip(), reason, false));
      return Map.<String, Object>of("approvalNo", no, "versionId", vid);
    });
  }

  static String trim(String s) {
    return s.codePointCount(0, s.length()) > 200 ? s.substring(0, s.offsetByCodePoints(0, 199)) + "…" : s;
  }

  static List<Long> customers(Collection<IbTrees.Node> nodes) {
    return nodes.stream().map(IbTrees.Node::customerId).distinct().sorted().toList();
  }

  /** 审批单 payload（发起后不变；复核时 {@link RebateReview.Payload} 读它）：方案、顶级 IB、这张单要改的链底、涉及的客户 */
  static String payload(long planId, Long topIbId, Collection<Long> bottoms, List<Long> customers) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("planId", planId);
    if (topIbId != null) m.put("topIbId", topIbId);
    m.put("bottoms", new ArrayList<>(new TreeSet<>(bottoms)));
    m.put("customers", customers);
    return Cells.JSON.writeValueAsString(m);
  }

  // ------------------------------------------------------------------ 应用到 IB / 更换方案

  /** 应用到 IB 的上限：方案有生效中版本用它；还是草稿方案用草稿（R-09-12，一起复核、一起生效） */
  private Version capsSource(long planId) {
    Version active = repo.activeVersion(planId);
    if (active != null) return active;
    Version open = repo.openVersion(planId);
    if (open == null) throw new BizException(409, "PLAN_EMPTY", "这个方案还没有内容");
    if ("PENDING".equals(open.status())) throw pendingExists(open);
    return open;
  }

  /**
   * 子树里压着的在审单：编辑页红条和提交被拒都是同一句"有在审的单（单号），先等它处理完"（AC-09-09 / AC-09-59 统一，Amos 2026-12-20 定）。
   * 有好几张时先报链路额度 / 调低上限那张（R-09-10 说的就是它），其余按登记先后。
   */
  private void blockedByPending(Collection<Long> subtree) {
    ReviewScopeOps.Conflict c = firstPending(subtree);
    if (c != null) {
      throw new BizException(409, ReviewScopeOps.CONFLICT, "有在审的单（" + c.order().no() + "），先等它处理完",
          Map.of("orderType", c.order().type(), "orderNo", c.order().no()));
    }
  }

  private ReviewScopeOps.Conflict firstPending(Collection<Long> subtree) {
    List<ReviewScopeOps.Conflict> active = scopes.activeOn(subtree);
    for (ReviewScopeOps.Conflict c : active) {
      if (c.kind() == Kind.CHAIN_QUOTA || c.kind() == Kind.PLAN_LOWER_CAP) return c;
    }
    return active.isEmpty() ? null : active.get(0);
  }

  /** 子树现在的结构：IB 编号、链（链底 → 成员，顶级 → 链底）、现在用的方案 */
  record Shape(List<Long> ibs, Map<Long, List<Long>> chains, Set<Long> plans, Map<Long, IbTrees.Node> nodes) {}

  Shape shape(long topIbId) {
    List<IbTrees.Node> sub = trees.subtree(topIbId);
    Map<Long, Long> parents = new LinkedHashMap<>();
    Map<Long, IbTrees.Node> nodes = new LinkedHashMap<>();
    Set<Long> plans = new TreeSet<>();
    for (IbTrees.Node n : sub) {
      parents.put(n.id(), n.parentId());
      nodes.put(n.id(), n);
      if (n.planId() != null) plans.add(n.planId());
    }
    // 链 = 子树里每个非顶级 IB 为链底、从顶级到它的一串（AC-09-02 / 03 的"3 条链"：A 子树 B、C、D 各一条，顶级自己不算一条）
    Map<Long, List<Long>> chains = new LinkedHashMap<>();
    for (Long b : new TreeSet<>(parents.keySet())) {
      if (b == topIbId) continue;
      chains.put(b, IbTrees.chainIn(parents, b));
    }
    return new Shape(new ArrayList<>(new TreeSet<>(parents.keySet())), chains, plans, nodes);
  }

  /**
   * 应用到 IB / 更换方案（⑨-6b、R-09-10～R-09-12）：只能选顶级；子树每条链一张表都要提交，改到新上限内；
   * 方案还是草稿时方案版本一起进这张单。按"更换方案"登记在审互斥（整棵子树；新方案 + 子树现在用的方案，Amos 12-20 定：A）。
   */
  public Map<String, Object> apply(AdminContext ctx, long planId, Long topIbId, String why, List<ChainInput> chains) {
    Plan p = plan(planId);
    String reason = reason(why);
    if (topIbId == null) throw new BizException(400, "TOP_REQUIRED", "先选一个顶级 IB");
    IbTrees.Node top = trees.node(topIbId);
    if (top == null) throw new BizException(404, "IB_NOT_FOUND", "没有这个 IB");
    if (top.parentId() != null) throw new BizException(400, "TOP_ONLY", "只能选顶级 IB");
    Version src = capsSource(planId);
    Map<Cell, BigDecimal> caps = Cells.capMap(src.caps());
    Shape s = shape(topIbId);
    blockedByPending(s.ibs());
    Map<Long, Quota> q = quotas(chains, s.chains(), caps, s.nodes());
    if (!q.keySet().equals(s.chains().keySet())) {
      throw new BizException(400, "CHAINS_INCOMPLETE", "子树里每条链都要提交（" + s.chains().size() + " 条）", Map.of("expected", s.chains().keySet()));
    }
    boolean bundle = !"ACTIVE".equals(src.status());
    Set<Long> plans = new TreeSet<>(s.plans());
    plans.add(planId);
    String no = approvals.allocateNo();
    LocalDateTime now = now();
    String summary = trim("把 " + p.name() + " 应用到 " + top.name() + "（" + q.size() + " 条链" + (bundle ? "，方案一起复核" : "") + "）· " + reason);
    return inTx(() -> {
      // 事务第一句：只按主键锁这个顶级（不带 CTE、不定快照）。下面 register 锁顶级那句的递归 CTE 是普通读，要是它在等锁，快照就定在等锁之前，
      // 等锁期间 IB 申请"通过"新加的下级之后的普通读（shape）都看不到，两边都会成功（第 5 批 B5-6 真并发用例测到过，问题索引"RR 快照早于加锁"第 4 次）
      if (!trees.lockTop(topIbId)) throw busy();
      scopes.register(new Order(RB_APPLY, no), Kind.PLAN_CHANGE, new Scope(new LinkedHashSet<>(s.ibs()), Set.of(), plans));
      if (repo.lockPlan(planId) == null) throw new BizException(404, "PLAN_NOT_FOUND", "没有这个方案");
      Shape now2 = shape(topIbId);
      if (!now2.ibs().equals(s.ibs()) || !now2.chains().equals(s.chains()) || !now2.plans().equals(s.plans())) throw busy();
      Long vid = null;
      if (bundle) {
        Version fresh = repo.openVersion(planId);
        if (fresh == null || fresh.id() != src.id() || !"DRAFT".equals(fresh.status())) throw new BizException(409, PENDING_EXISTS, "方案草稿已变化，请刷新后重试");
        if (!repo.submitDraft(fresh.id(), fresh.content(), reason, RB_APPLY, no, now)) throw busy();
        vid = fresh.id();
      } else if (repo.activeVersion(planId) == null || repo.activeVersion(planId).id() != src.id()) {
        throw new BizException(409, "PLAN_CHANGED", "方案刚有新版本生效，请刷新后重填");
      }
      for (Map.Entry<Long, Quota> e : q.entrySet()) {
        repo.insertChainVersion(e.getKey(), repo.nextChainVersionNo(e.getKey()), "PENDING", "APPLY", planId, Cells.quotaJson(e.getValue()), reason, RB_APPLY,
            no, ctx.staffId(), now);
      }
      approvals.createWithNo(no, RB_APPLY, "IB-" + topIbId, summary, payload(planId, topIbId, q.keySet(), customers(s.nodes().values())), Approval.BY_STAFF,
          ctx.staffId(), ctx.name(), actor(ctx), ctx.ip());
      Map<String, Object> after = new LinkedHashMap<>();
      after.put("approvalNo", no);
      after.put("topIbId", topIbId);
      after.put("chains", q.size());
      if (vid != null) after.put("versionId", vid);
      audit.write(new Audit.Entry(actor(ctx), CATEGORY, OBJ_PLAN, String.valueOf(planId), "应用方案到 IB", null, after, null, ctx.ip(), reason, false));
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("approvalNo", no);
      if (vid != null) out.put("versionId", vid);
      return out;
    });
  }

  // ------------------------------------------------------------------ 链路额度

  /** 改一条链的额度（⑨-8、R-09-13）：按"链路额度"登记在审互斥（这条链 + 链上每个 IB） */
  public Map<String, Object> submitQuota(AdminContext ctx, long bottomIbId, String why, List<Rate> rates) {
    String reason = reason(why);
    IbTrees.Node bottom = trees.node(bottomIbId);
    if (bottom == null) throw new BizException(404, "IB_NOT_FOUND", "没有这个 IB");
    if (bottom.parentId() == null) throw new BizException(400, "TOP_NOT_CHAIN", "顶级 IB 不是链底，选它下面的 IB");
    if (bottom.planId() == null) throw new BizException(409, "NO_PLAN", "这个 IB 还没有方案，先应用方案");
    long planId = bottom.planId();
    Version active = repo.activeVersion(planId);
    if (active == null) throw new BizException(409, "NO_PLAN", "这个 IB 的方案还没有生效的版本");
    List<Long> members = trees.chainOf(bottomIbId);
    Map<Long, IbTrees.Node> names = trees.nodes(members);
    Quota q = Cells.quota(members, rates, Cells.capMap(active.caps()), chainName(members, names));
    String no = approvals.allocateNo();
    LocalDateTime now = now();
    String summary = trim("链路额度 " + chainName(members, names) + " · " + reason);
    long top = members.get(0);
    return inTx(() -> {
      // 第一句只按主键锁顶级 IB（同 submit / apply）：等锁期间方案更换"通过"改了这条链的方案，下面 node().planId 的普通读要看得到
      if (!trees.lockTop(top)) throw busy();
      scopes.register(new Order(RB_QUOTA, no), Kind.CHAIN_QUOTA, new Scope(new LinkedHashSet<>(members), Set.of(bottomIbId), Set.of()));
      // 锁顺序：在审登记 → 版本层（先方案行），和 saveDraft / submit / apply 同序；方案换了下面会报"正在被别人改"
      repo.lockPlan(planId);
      if (!trees.chainOf(bottomIbId).equals(members)) throw busy();
      IbTrees.Node fresh = trees.node(bottomIbId);
      if (fresh == null || !Long.valueOf(planId).equals(fresh.planId())) throw busy();
      if (!repo.pendingChains(List.of(bottomIbId)).isEmpty()) throw new BizException(409, PENDING_EXISTS, "这条链已有待复核的额度");
      ChainVersion draft = repo.draftChain(bottomIbId);
      long vid;
      if (draft != null) {
        if (!repo.submitChainDraft(draft.id(), planId, Cells.quotaJson(q), reason, RB_QUOTA, no, now)) throw busy();
        vid = draft.id();
      } else {
        vid = repo.insertChainVersion(bottomIbId, repo.nextChainVersionNo(bottomIbId), "PENDING", "QUOTA", planId, Cells.quotaJson(q), reason, RB_QUOTA, no,
            ctx.staffId(), now);
      }
      approvals.createWithNo(no, RB_QUOTA, String.valueOf(vid), summary, payload(planId, null, List.of(bottomIbId), customers(names.values())), Approval.BY_STAFF, ctx.staffId(),
          ctx.name(), actor(ctx), ctx.ip());
      audit.write(new Audit.Entry(actor(ctx), CATEGORY, OBJ_CHAIN, String.valueOf(bottomIbId), "提交链路额度复核", null, Map.of("approvalNo", no, "versionId", vid),
          null, ctx.ip(), reason, false));
      return Map.<String, Object>of("approvalNo", no, "versionId", vid);
    });
  }

  // ------------------------------------------------------------------ 页面读

  static final Paging.CursorCols PLAN_CURSOR = new Paging.CursorCols("rebate_plan", "p", "created_at", "id");

  private Map<String, Object> versionView(Version v) {
    if (v == null) return null;
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("id", v.id());
    m.put("no", v.no());
    m.put("status", v.status());
    m.put("approvalNo", v.approvalNo());
    m.put("effectiveFrom", v.fromServer() == null ? null : v.fromServer().toString().replace('T', ' '));
    Set<String> deleted = new TreeSet<>(repo.deletedSymbols());
    List<Map<String, Object>> cells = new ArrayList<>();
    for (Cap c : v.caps()) {
      Map<String, Object> cv = Cells.cellView(c.cell());
      cv.put("cap", Cells.plain(c.cap()));
      // 方案里配过、MT5 已删的产品：这一格标"失效"（R-08-09、AC-08-53）
      cv.put("invalid", !c.cell().symbol().isEmpty() && deleted.contains(c.cell().symbol()));
      cells.add(cv);
    }
    m.put("cells", cells);
    return m;
  }

  /** 返佣方案列表 */
  public Paging.Page<Map<String, Object>> plans(Integer size, String after) {
    Paging pg = Paging.of(size, after);
    List<Object> args = new ArrayList<>();
    String where = pg.keyset(PLAN_CURSOR, false, args);
    args.add(pg.fetch());
    List<long[]> ids = new ArrayList<>();
    List<LocalDateTime> ats = new ArrayList<>();
    repo.forPlanPage(" WHERE 1 = 1" + where + " ORDER BY p.created_at DESC, p.id DESC LIMIT ?", args, (id, at) -> {
      ids.add(new long[] {id});
      ats.add(at);
    });
    Map<Long, Long> counts = repo.chainCounts();
    List<Map<String, Object>> items = new ArrayList<>();
    String next = null;
    for (int i = 0; i < ids.size(); i++) {
      if (i == pg.size()) {
        next = new Paging.Cursor(ats.get(i - 1), ids.get(i - 1)[0]).encode();
        break;
      }
      items.add(detail(ids.get(i)[0], counts));
    }
    long total = repo.planCount();
    Map<String, Object> stats = new LinkedHashMap<>();
    stats.put("plans", total);
    return new Paging.Page<>(items, total, pg.size(), next, stats);
  }

  public Map<String, Object> detail(long planId) {
    return detail(planId, repo.chainCounts());
  }

  private Map<String, Object> detail(long planId, Map<Long, Long> counts) {
    Plan p = plan(planId);
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("id", p.id());
    m.put("name", p.name());
    m.put("status", p.status());
    m.put("active", versionView(repo.activeVersion(planId)));
    m.put("open", versionView(repo.openVersion(planId)));
    m.put("chainCount", counts.getOrDefault(planId, 0L));
    return m;
  }

  static final Paging.CursorCols CHAIN_CURSOR = new Paging.CursorCols("chain_quota_version", "v", "created_at", "id");

  /** 一条链给页面看：成员、每格每人额度、合计、上限、状态 */
  Map<String, Object> chainView(ChainVersion c, Map<Cell, BigDecimal> caps, Map<Long, IbTrees.Node> nodes, ChainVersion pending) {
    return chainView(c.bottom(), c.no(), c.fromServer(), c.quota(), caps, nodes, pending);
  }

  /** 同上；还没有生效版本的链 no、from 为空，额度为空（每格"没填"） */
  Map<String, Object> chainView(long bottom, Integer no, LocalDateTime from, Quota q, Map<Cell, BigDecimal> caps, Map<Long, IbTrees.Node> nodes,
      ChainVersion pending) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("bottomIbId", bottom);
    m.put("versionNo", no);
    m.put("effectiveFrom", from == null ? null : from.toString().replace('T', ' '));
    List<Map<String, Object>> mem = new ArrayList<>();
    for (Long id : q.members()) mem.add(Map.of("id", id, "name", nodes.containsKey(id) ? nodes.get(id).name() : String.valueOf(id)));
    m.put("members", mem);
    Map<Cell, Map<Long, BigDecimal>> rows = q.byCell();
    Map<Cell, BigDecimal> sums = q.sums();
    boolean over = false;
    List<Map<String, Object>> cells = new ArrayList<>();
    for (Map.Entry<Cell, BigDecimal> e : caps.entrySet()) {
      Map<String, Object> cv = Cells.cellView(e.getKey());
      cv.put("cap", Cells.plain(e.getValue()));
      Map<Long, BigDecimal> row = rows.get(e.getKey());
      Map<String, Object> rates = new LinkedHashMap<>();
      if (row != null) for (Map.Entry<Long, BigDecimal> r : row.entrySet()) rates.put(String.valueOf(r.getKey()), Cells.plain(r.getValue()));
      cv.put("rates", rates);
      cv.put("filled", row != null);
      BigDecimal sum = sums.get(e.getKey());
      cv.put("sum", sum == null ? null : Cells.plain(sum));
      if (sum != null && sum.compareTo(e.getValue()) > 0) over = true;
      cells.add(cv);
    }
    m.put("cells", cells);
    m.put("status", pending != null ? "PENDING" : over ? "OVER" : "ACTIVE");
    m.put("pendingNo", pending == null ? null : pending.approvalNo());
    return m;
  }

  /** 使用这个方案的 IB 链（R-09-09、⑨-6a）：分页、按 IB 搜（名字或编号） */
  public Paging.Page<Map<String, Object>> chains(long planId, Integer size, String after, String q) {
    return chains(planId, size, after, q, null, null, null);
  }

  /**
   * 同上，按额度生效时间筛（第 6 批 B6-9g LB-2 / AC-35-06 L21）。"谁在用这个方案"是目录，页面默认"全部"、不带时间参数
   * （LB-2 例外，同 L11 员工，主会话 12-22 定、报 Amos 作默认）；带了按 {@link app.crm.common.web.DayRange#ofAllowingAll}："全部"真不限时间。
   * 链本来就整批取出在内存里搜（一个方案几十到几百条链），时间段也在内存里筛：生效时刻是服务器时间，按它的服务器日落在起止里算；
   * 没有生效时刻的（还没生效过）按建立时刻（UTC）。没有 SQL、不涉及索引。
   */
  public Paging.Page<Map<String, Object>> chains(long planId, Integer size, String after, String q, String span, String from, String to) {
    boolean timed = !(span == null || span.isBlank()) || !(from == null || from.isBlank()) || !(to == null || to.isBlank());
    app.crm.common.web.DayRange range = timed ? app.crm.common.web.DayRange.ofAllowingAll(span, from, to, clock) : null;
    plan(planId);
    Paging pg = Paging.of(size, after);
    Map<Cell, BigDecimal> caps = repo.activeCaps(planId);
    List<ChainVersion> all = new ArrayList<>(chainsUsing(planId).values());
    Set<Long> ibs = new TreeSet<>();
    for (ChainVersion c : all) ibs.addAll(c.quota().members());
    Map<Long, IbTrees.Node> nodes = trees.nodes(ibs);
    Map<Long, ChainVersion> pending = repo.pendingChains(all.stream().map(ChainVersion::bottom).toList());
    String needle = q == null ? "" : q.strip().toLowerCase(java.util.Locale.ROOT);
    List<ChainVersion> hit = new ArrayList<>();
    for (ChainVersion c : all) {
      if (range != null && !inRange(c, range)) continue;
      if (needle.isEmpty() || c.quota().members().stream().anyMatch(id -> String.valueOf(id).equals(needle)
          || (nodes.containsKey(id) && nodes.get(id).name().toLowerCase(java.util.Locale.ROOT).contains(needle)))) {
        hit.add(c);
      }
    }
    hit.sort((a, b) -> a.createdAt().equals(b.createdAt()) ? Long.compare(b.id(), a.id()) : b.createdAt().compareTo(a.createdAt()));
    long active = 0;
    long pend = 0;
    long over = 0;
    List<Map<String, Object>> views = new ArrayList<>();
    for (ChainVersion c : hit) {
      Map<String, Object> v = chainView(c, caps, nodes, pending.get(c.bottom()));
      views.add(v);
      switch ((String) v.get("status")) {
        case "PENDING" -> pend++;
        case "OVER" -> over++;
        default -> active++;
      }
    }
    int start = 0;
    if (pg.after() != null) {
      for (int i = 0; i < hit.size(); i++) {
        ChainVersion c = hit.get(i);
        int cmp = c.createdAt().compareTo(pg.after().at());
        if (cmp < 0 || (cmp == 0 && c.id() < pg.after().id())) {
          start = i;
          break;
        }
        start = hit.size();
      }
    }
    int end = Math.min(hit.size(), start + pg.size());
    String next = end < hit.size() ? new Paging.Cursor(hit.get(end - 1).createdAt(), hit.get(end - 1).id()).encode() : null;
    Map<String, Object> stats = new LinkedHashMap<>();
    stats.put("chains", hit.size());
    stats.put("active", active);
    stats.put("pending", pend);
    stats.put("over", over);
    return new Paging.Page<>(views.subList(start, end), hit.size(), pg.size(), next, app.crm.common.web.DayRange.withRange(stats, range));
  }

  /** 额度生效时刻落在时间段里（生效时刻是服务器时间，按日比；没有生效时刻的按建立时刻 UTC 比） */
  private static boolean inRange(ChainVersion c, app.crm.common.web.DayRange r) {
    if (c.fromServer() != null) {
      java.time.LocalDate d = c.fromServer().toLocalDate();
      return (r.from() == null || !d.isBefore(r.from())) && !d.isAfter(r.to());
    }
    return (r.from() == null || !c.createdAt().isBefore(r.startUtc())) && c.createdAt().isBefore(r.endUtc());
  }

  /** 应用到 IB 编辑器的初始数据：子树每条链一张表，上限按新方案预填，额度预填现值（新方案没有的格子不出现，R-09-10） */
  public Map<String, Object> applyPreview(long planId, long topIbId) {
    Plan p = plan(planId);
    IbTrees.Node top = trees.node(topIbId);
    if (top == null) throw new BizException(404, "IB_NOT_FOUND", "没有这个 IB");
    if (top.parentId() != null) throw new BizException(400, "TOP_ONLY", "只能选顶级 IB");
    Version src = capsSource(planId);
    Map<Cell, BigDecimal> caps = Cells.capMap(src.caps());
    Shape s = shape(topIbId);
    Map<Long, ChainVersion> current = repo.activeChains(s.chains().keySet());
    List<Map<String, Object>> chains = new ArrayList<>();
    for (Map.Entry<Long, List<Long>> b : s.chains().entrySet()) {
      ChainVersion c = current.get(b.getKey());
      // 链上的人以现在的结构为准；额度预填现值（新方案没有的格子不出现，chainView 只按新方案的格子列）
      Quota q = c == null ? new Quota(b.getValue(), List.of()) : new Quota(b.getValue(), c.quota().rates());
      chains.add(chainView(b.getKey(), c == null ? null : c.no(), c == null ? null : c.fromServer(), q, caps, s.nodes(), null));
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("plan", Map.of("id", p.id(), "name", p.name(), "draft", !"ACTIVE".equals(src.status())));
    m.put("top", Map.of("id", top.id(), "name", top.name()));
    m.put("ibCount", s.ibs().size());
    List<Map<String, Object>> cells = new ArrayList<>();
    for (Map.Entry<Cell, BigDecimal> e : caps.entrySet()) {
      Map<String, Object> cv = Cells.cellView(e.getKey());
      cv.put("cap", Cells.plain(e.getValue()));
      cells.add(cv);
    }
    m.put("cells", cells);
    m.put("chains", chains);
    ReviewScopeOps.Conflict pending = firstPending(s.ibs());
    m.put("blocked", pending == null ? null : "有在审的单（" + pending.order().no() + "），先等它处理完");
    m.put("blockedOrderNo", pending == null ? null : pending.order().no());
    return m;
  }

  /** 页面选项：用户组、产品组、产品（没删的）、顶级 IB */
  public Map<String, Object> options() {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("groups", repo.groups());
    Map<String, String> syms = repo.liveSymbols();
    Set<String> sg = new TreeSet<>();
    for (String path : syms.values()) {
      String g = PlanRepo.symbolGroupOf(path);
      if (!g.isEmpty()) sg.add(g);
    }
    m.put("symbolGroups", sg);
    m.put("symbols", syms.keySet());
    List<Map<String, Object>> tops = new ArrayList<>();
    for (IbTrees.Node n : trees.tops()) {
      Map<String, Object> t = new LinkedHashMap<>();
      t.put("id", n.id());
      t.put("name", n.name());
      t.put("planId", n.planId());
      tops.add(t);
    }
    m.put("tops", tops);
    return m;
  }

  /** 复核页（R-09-14、AC-09-57）：这张单里每条链改前、改后、合计、上限；方案版本改前改后的上限 */
  public Map<String, Object> review(String approvalNo) {
    List<Version> pv = repo.planVersionsOf(approvalNo);
    List<ChainVersion> cv = repo.chainVersionsOf(approvalNo);
    if (pv.isEmpty() && cv.isEmpty()) throw new BizException(404, "NOT_FOUND", "没有这张单的返佣内容");
    Map<String, Object> m = new LinkedHashMap<>();
    Long planId = !pv.isEmpty() ? pv.get(0).planId() : cv.get(0).planId();
    Plan p = repo.plan(planId);
    m.put("plan", Map.of("id", planId, "name", p == null ? "" : p.name()));
    Version active = repo.activeVersion(planId);
    Map<Cell, BigDecimal> caps;
    if (!pv.isEmpty()) {
      Version v = pv.get(0);
      m.put("planBefore", versionView(active != null && active.id() != v.id() ? active : null));
      m.put("planAfter", versionView(v));
      caps = Cells.capMap(v.caps());
    } else {
      caps = active == null ? Map.of() : Cells.capMap(active.caps());
    }
    Set<Long> ibs = new TreeSet<>();
    for (ChainVersion c : cv) ibs.addAll(c.quota().members());
    Map<Long, ChainVersion> before = repo.activeChains(cv.stream().map(ChainVersion::bottom).toList());
    for (ChainVersion b : before.values()) ibs.addAll(b.quota().members());
    Map<Long, IbTrees.Node> nodes = trees.nodes(ibs);
    List<Map<String, Object>> chains = new ArrayList<>();
    for (ChainVersion c : cv) {
      Map<String, Object> one = new LinkedHashMap<>();
      ChainVersion b = before.get(c.bottom());
      one.put("before", b == null || b.id() == c.id() ? null : chainView(b, caps, nodes, null));
      one.put("after", chainView(c, caps, nodes, null));
      chains.add(one);
    }
    m.put("chains", chains);
    return m;
  }
}
