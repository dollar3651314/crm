package app.crm.rebate.internal;

import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalTypeHandler;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.common.time.EffectiveTime;
import app.crm.common.time.EffectiveTime.Stamp;
import app.crm.ib.api.IbTrees;
import app.crm.ib.api.ReviewScopeOps;
import app.crm.ib.api.ReviewScopeOps.Held;
import app.crm.ib.api.ReviewScopeOps.Order;
import app.crm.ib.api.ReviewScopeOps.Scope;
import app.crm.rebate.internal.Cells.Cell;
import app.crm.rebate.internal.PlanRepo.ChainVersion;
import app.crm.rebate.internal.PlanRepo.Version;
import app.crm.rebate.internal.ReviewRepo.Binding;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * 三种复核（RB_PLAN 方案版本、RB_QUOTA 链路额度、RB_APPLY 应用到 IB / 更换方案）的审批处理器共用的逻辑。
 *
 * <p><b>审批事务</b>：审批中心锁审批单之前调 {@link #lock}（lockSubject）。这里只做加锁读（LockOrder 规则 10）：
 * 在审登记 {@link ReviewScopeOps#lock}（顶级 → 其余 IB 节点 → 在审登记）→ 版本层（rebate_plan → plan_version → ib_plan_binding → chain_quota_version）。
 * 审批中心在锁之前已普通读过审批单（快照早定了），所以 {@link #approve} 只用锁住时读到的这一份（{@link Subject}），不再普通读树和版本表（规则 8）；
 * 审批单的 payload（方案编号、顶级 IB、链底）发起后不变，直接用。
 * 生效时刻只经 {@link EffectiveTime#forReview()}（本类不取时钟，EffectiveTimeOnlyTest）。通知在提交后另发（{@link RebateNotices}）。
 */
@Component
public class RebateReview {
  private final ReviewRepo repo;
  private final ReviewScopeOps scopes;
  private final IbTrees trees;
  private final EffectiveTime effective;
  private final ApplicationEventPublisher events;

  public RebateReview(ReviewRepo repo, ReviewScopeOps scopes, IbTrees trees, EffectiveTime effective, ApplicationEventPublisher events) {
    this.repo = repo;
    this.scopes = scopes;
    this.trees = trees;
    this.effective = effective;
    this.events = events;
  }

  /** 审批单 payload：方案、顶级 IB（应用到 IB 才有）、链底（这张单里要改的链）、涉及的客户 */
  record Payload(long planId, Long topIbId, List<Long> bottoms, List<Long> customers) {
    static Payload of(Approval a) {
      JsonNode n = Cells.JSON.readTree(a.payloadJson());
      List<Long> b = new ArrayList<>();
      for (JsonNode x : n.path("bottoms")) b.add(x.asLong());
      List<Long> c = new ArrayList<>();
      for (JsonNode x : n.path("customers")) c.add(x.asLong());
      return new Payload(n.path("planId").asLong(), n.hasNonNull("topIbId") ? n.path("topIbId").asLong() : null, b, c);
    }
  }

  /** 锁住时读到的 */
  record Subject(Payload p, Held held, Map<Long, Long> parents, List<Version> plans, List<Binding> bindings, List<ChainVersion> chains) {
    Version pendingPlan(String no) {
      return plans.stream().filter(v -> "PENDING".equals(v.status()) && no.equals(v.approvalNo())).findFirst().orElse(null);
    }

    Version activePlan(long planId) {
      return plans.stream().filter(v -> "ACTIVE".equals(v.status()) && v.planId() == planId).findFirst().orElse(null);
    }

    Map<Long, ChainVersion> pendingChains(String no) {
      Map<Long, ChainVersion> out = new LinkedHashMap<>();
      for (ChainVersion c : chains) if ("PENDING".equals(c.status()) && no.equals(c.approvalNo())) out.put(c.bottom(), c);
      return out;
    }

    Map<Long, ChainVersion> activeChains() {
      return ReviewRepo.byBottom(chains, "ACTIVE");
    }
  }

  Subject lock(Approval a) {
    Payload p = Payload.of(a);
    Held held = scopes.lock(new Order(a.type(), a.no()));
    Map<Long, Long> parents = trees.lockedParents();
    // 版本层先锁方案行（和发起路径"方案行 → 版本表"同序；复核通过要改方案行、插绑定段 / 改链版本的外键会对它加共享锁）
    repo.lockPlans(Set.of(p.planId()));
    List<Version> plans = repo.lockPlanVersions(a.no(), Set.of(p.planId()));
    List<Binding> bindings;
    Collection<Long> bottoms;
    switch (a.type()) {
      case RebateService.RB_PLAN -> {
        // 用这个方案的 IB（生效中的绑定段）：它们的链要按新上限重算超额
        bindings = repo.lockBindingsOfPlan(p.planId());
        Set<Long> b = new TreeSet<>(p.bottoms());
        for (Binding x : bindings) b.add(x.ib());
        bottoms = b;
      }
      case RebateService.RB_APPLY -> {
        List<Long> sub = IbTrees.subtreeIn(parents, p.topIbId());
        bindings = repo.lockOpenBindings(sub);
        bottoms = sub;
      }
      default -> {
        bindings = repo.lockOpenBindings(p.bottoms());
        bottoms = p.bottoms();
      }
    }
    List<ChainVersion> chains = repo.lockChainVersions(a.no(), bottoms);
    return new Subject(p, held, parents, plans, bindings, chains);
  }

  private static BizException capsChanged() {
    return new BizException(409, "CAP_CHANGED", "上限已变，请退回重填");
  }

  private static BizException structureChanged() {
    return new BizException(409, ReviewScopeOps.STRUCTURE_CHANGED, "结构已变化，请驳回后重新发起");
  }

  /** 每条链按这份上限再校验一次（不信发起时的校验，任务书 -3 B5-1"复核通过都再校验"） */
  private static void checkWithin(Collection<ChainVersion> chains, Map<Cell, BigDecimal> caps) {
    for (ChainVersion c : chains) {
      for (Cell cell : c.quota().sums().keySet()) if (!caps.containsKey(cell)) throw capsChanged();
      if (!Cells.over(c.quota(), caps).isEmpty()) throw capsChanged();
    }
  }

  /** 链的成员按最新结构（锁住时读到的上级）算，和版本里的一样才行 */
  private static List<Long> members(Subject s, ChainVersion c) {
    List<Long> now = IbTrees.chainIn(s.parents(), c.bottom());
    if (!now.equals(c.quota().members())) throw structureChanged();
    return now;
  }

  void approve(Approval a, Subject s) {
    Payload p = s.p();
    String no = a.no();
    Map<Long, ChainVersion> pending = s.pendingChains(no);
    Map<Long, ChainVersion> active = s.activeChains();
    Version newPlan = s.pendingPlan(no);
    Version oldPlan = s.activePlan(p.planId());
    if (!pending.keySet().equals(new TreeSet<>(p.bottoms())) || (RebateService.RB_PLAN.equals(a.type()) && newPlan == null)) {
      throw new BizException(409, "NOT_PENDING", "这张单的版本已不在待复核");
    }
    Map<Cell, BigDecimal> caps;
    if (newPlan != null) caps = Cells.capMap(newPlan.caps());
    else if (oldPlan != null) caps = Cells.capMap(oldPlan.caps());
    else throw capsChanged();
    checkWithin(pending.values(), caps);
    Set<Long> touched = new TreeSet<>();
    Map<Long, List<Long>> members = new LinkedHashMap<>();
    switch (a.type()) {
      case RebateService.RB_PLAN -> {
        // 用这个方案、不在这张单里的链：按新上限不能超（R-09-08；锁住后再算一遍）
        Set<Long> bound = new TreeSet<>();
        for (Binding b : s.bindings()) bound.add(b.ib());
        List<ChainVersion> others = new ArrayList<>();
        for (ChainVersion c : active.values()) if (bound.contains(c.bottom()) && !pending.containsKey(c.bottom())) others.add(c);
        for (ChainVersion c : others) {
          if (!Cells.over(c.quota(), caps).isEmpty()) throw new BizException(409, "OVER_CHAINS", "超额的链有变化，请退回重填");
        }
        for (ChainVersion c : pending.values()) members.put(c.bottom(), members(s, c));
        if (s.held().kind() != null) {
          Set<Long> ibs = new TreeSet<>();
          members.values().forEach(ibs::addAll);
          scopes.recheck(s.held(), new Scope(ibs, pending.keySet(), Set.of(p.planId())));
        }
        touched.addAll(bound);
      }
      case RebateService.RB_QUOTA -> {
        ChainVersion c = pending.values().iterator().next();
        Long plan = s.bindings().stream().filter(b -> b.ib() == c.bottom()).map(Binding::planId).findFirst().orElse(null);
        if (plan == null || plan != c.planId()) throw capsChanged();
        List<Long> m = members(s, c);
        members.put(c.bottom(), m);
        scopes.recheck(s.held(), new Scope(new LinkedHashSet<>(m), Set.of(c.bottom()), Set.of()));
        touched.addAll(m);
      }
      default -> {
        List<Long> sub = IbTrees.subtreeIn(s.parents(), p.topIbId());
        if (sub.isEmpty() || s.parents().get(p.topIbId()) != null) throw structureChanged();
        Set<Long> expected = new TreeSet<>(sub);
        expected.remove(p.topIbId());
        if (!expected.equals(pending.keySet())) throw structureChanged();
        for (ChainVersion c : pending.values()) members.put(c.bottom(), members(s, c));
        Set<Long> plans = new TreeSet<>();
        for (Binding b : s.bindings()) plans.add(b.planId());
        plans.add(p.planId());
        scopes.recheck(s.held(), new Scope(new LinkedHashSet<>(sub), Set.of(), plans));
        touched.addAll(sub);
      }
    }
    // 同一个生效时刻：方案版本、每条链的新版本、整棵子树的方案绑定段（R-09-06、R-09-11、R-09-12）
    Stamp e = effective.forReview();
    if (newPlan != null) repo.activatePlanVersion(newPlan, oldPlan != null && oldPlan.id() != newPlan.id() ? oldPlan : null, no, e);
    for (ChainVersion c : pending.values()) repo.activateChainVersion(c, active.get(c.bottom()), members.get(c.bottom()), p.planId(), e);
    if (RebateService.RB_APPLY.equals(a.type())) {
      repo.switchBindings(s.bindings(), touched, p.planId(), no, e);
      trees.setPlan(touched, p.planId());
    }
    scopes.release(new Order(a.type(), no));
    // 方案新加的格子（AC-09-63）：用这个方案、这一格没填的链数
    List<String> added = new ArrayList<>();
    int unfilled = 0;
    if (newPlan != null && oldPlan != null && oldPlan.id() != newPlan.id()) {
      Map<Cell, BigDecimal> before = Cells.capMap(oldPlan.caps());
      Set<Cell> fresh = new LinkedHashSet<>();
      for (Cell c : caps.keySet()) if (!before.containsKey(c)) {
        fresh.add(c);
        added.add(c.label());
      }
      if (!fresh.isEmpty()) {
        Set<Long> bound = new TreeSet<>();
        for (Binding b : s.bindings()) bound.add(b.ib());
        for (ChainVersion c : active.values()) {
          if (!bound.contains(c.bottom())) continue;
          Map<Cell, Map<Long, BigDecimal>> rows = pending.containsKey(c.bottom()) ? pending.get(c.bottom()).quota().byCell() : c.quota().byCell();
          if (fresh.stream().anyMatch(f -> !rows.containsKey(f))) unfilled++;
        }
      }
    }
    events.publishEvent(new RebateNotices.Effective(no, a.type(), p.planId(), touched, e.server(), a.initiatorType(), a.initiatorId(), added, unfilled));
  }

  void reject(Approval a) {
    scopes.release(new Order(a.type(), a.no()));
    repo.backToDraft(a.no());
  }

  /** 三个处理器：只差类型码 */
  abstract static class Base implements ApprovalTypeHandler {
    final RebateReview review;

    Base(RebateReview review) {
      this.review = review;
    }

    @Override
    public Object lockSubject(Approval a) {
      return review.lock(a);
    }

    @Override
    public List<Long> involvedCustomers(Approval a) {
      return Payload.of(a).customers();
    }

    @Override
    public void onApproved(Approval a, Reviewer by, Object subject) {
      review.approve(a, (Subject) subject);
    }

    /** 通过、退回的结果由通知中心给发起人发 E-39（退回带原因，AC-09-55）；"额度已更新"另由 {@link RebateNotices} 发给 IB */
    @Override
    public boolean notifiesOwnResult() {
      return false;
    }

    @Override
    public void onRejected(Approval a, Reviewer by, String reason, Object subject) {
      review.reject(a);
    }

    @Override
    public void onWithdrawn(Approval a, Object subject) {
      review.reject(a);
    }

    @Override
    public boolean producesEffectiveTime() {
      return true;
    }
  }

  @Component
  static class PlanHandler extends Base {
    PlanHandler(RebateReview review) {
      super(review);
    }

    @Override
    public String type() {
      return RebateService.RB_PLAN;
    }
  }

  @Component
  static class QuotaHandler extends Base {
    QuotaHandler(RebateReview review) {
      super(review);
    }

    @Override
    public String type() {
      return RebateService.RB_QUOTA;
    }
  }

  @Component
  static class ApplyHandler extends Base {
    ApplyHandler(RebateReview review) {
      super(review);
    }

    @Override
    public String type() {
      return RebateService.RB_APPLY;
    }
  }
}
