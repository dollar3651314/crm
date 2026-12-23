package app.crm.ib.internal;

import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalTypeHandler;
import app.crm.approval.api.Reviewer;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.error.BizException;
import app.crm.common.time.EffectiveTime;
import app.crm.common.time.EffectiveTime.Stamp;
import app.crm.customer.api.Customers;
import app.crm.ib.api.AccountAttrs;
import app.crm.ib.api.IbTrees;
import app.crm.ib.api.ReviewScopeOps;
import app.crm.ib.api.ReviewScopeOps.Held;
import app.crm.ib.api.ReviewScopeOps.Order;
import app.crm.ib.api.ReviewScopeOps.Scope;
import app.crm.ib.internal.IbMoveRepo.Moving;
import app.crm.rebate.api.MoveQuota;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * IB 换上级（审批类型 {@code IB_MOVE}）的审批处理器（第 5 批 B5-7；说明书 R-10-10、R-10-10a、R-10-14；技术方案 6.6、6.6a）。
 *
 * <p><b>锁</b>（审批中心锁审批单之前，{@link #lockSubject}；只用加锁读，LockOrder 规则 10）：客户行（被搬 IB 本人、不连同下线时直属下级本人，按 id，
 * 客户 id 取审批单 payload）→ 契约 H {@link ReviewScopeOps#lock}（顶级 IB 行 → 其余 IB 节点 → 在审登记）→ 「版本」层（{@link MoveQuota#lock}）
 * → 「账号」层（这些客户的账号 → 当前归属段，{@link IbApplyRepo#lockAccounts}）。{@link #onApproved} 只用锁住时读到的这一份，
 * 换上级单本身（草稿发起后不改）普通读、状态写成带条件的 UPDATE（规则 14）。
 *
 * <p><b>通过</b>（同一事务、同一生效时刻 e = {@link EffectiveTime#forReview()}，R-10-10）：按锁住时的结构重算、和单上的逐项比（6.6a 兜底），
 * IB 节点（上级、层级）、IB 上级段、各链新版本（人员快照 + 重填的额度）、跨树时方案绑定段（R-10-10a）、跟着被搬 IB 本人的账号的归属段和客户默认上级。
 */
@Component
public class IbMoveHandler implements ApprovalTypeHandler {
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final JdbcTemplate jdbc;
  private final IbMoveRepo repo;
  private final IbApplyRepo accounts;
  private final Customers customers;
  private final ReviewScopeOps scopes;
  private final IbTrees trees;
  private final MoveQuota quota;
  private final AccountAttrs attrs;
  private final EffectiveTime effective;
  private final Audit audit;
  private final ApplicationEventPublisher events;

  public IbMoveHandler(JdbcTemplate jdbc, IbMoveRepo repo, IbApplyRepo accounts, Customers customers, ReviewScopeOps scopes, IbTrees trees, MoveQuota quota,
      AccountAttrs attrs, EffectiveTime effective, Audit audit, ApplicationEventPublisher events) {
    this.jdbc = jdbc;
    this.repo = repo;
    this.accounts = accounts;
    this.customers = customers;
    this.scopes = scopes;
    this.trees = trees;
    this.quota = quota;
    this.attrs = attrs;
    this.effective = effective;
    this.audit = audit;
    this.events = events;
  }

  @Override
  public String type() {
    return IbMoveService.TYPE;
  }

  /** 锁住时读到的 */
  record Subject(Map<Long, Customers.Locked> customers, Held held, Map<Long, Long> parents, MoveQuota.Locked quota, Map<Long, List<IbApplyRepo.Owned>> owned) {}

  static List<Long> customersOf(Approval a) {
    List<Long> out = new ArrayList<>();
    for (JsonNode c : JSON.readTree(a.payloadJson()).path("customers")) out.add(c.asLong());
    return out;
  }

  static long ibOf(Approval a) {
    return JSON.readTree(a.payloadJson()).path("ib").asLong();
  }

  @Override
  public Object lockSubject(Approval a) {
    Map<Long, Customers.Locked> locked = new LinkedHashMap<>();
    // #177 方向 B（C3）：新上级的客户（setParentIb 的外键）和跟着走的客户一起按升序先锁上
    List<Long> all = new ArrayList<>(customersOf(a));
    for (JsonNode to : JSON.readTree(a.payloadJson()).path("toCustomers")) all.add(to.asLong());
    customers.lockAll(all);
    for (Long c : new TreeSet<>(customersOf(a))) locked.put(c, customers.lockAndRead(c));
    Held held = scopes.lock(new Order(a.type(), a.no()));
    Map<Long, Long> parents = trees.lockedParents();
    MoveQuota.Locked q = null;
    if (held.scope() != null) {
      // 方案：新上级生效中的方案（锁住后读的）；版本层锁方案行 → 版本 → 这些 IB 的绑定段 → 受影响各链的全部版本
      q = quota.lock(planOfOrder(a), held.scope().ibIds(), held.scope().chainIds());
    }
    Map<Long, List<IbApplyRepo.Owned>> owned = new LinkedHashMap<>();
    for (Long c : locked.keySet()) owned.put(c, accounts.lockAccounts(c));
    return new Subject(locked, held, parents, q, owned);
  }

  /** 单上的方案（新上级的方案，发起时写进审批单 payload，发起后不变） */
  static long planOfOrder(Approval a) {
    return JSON.readTree(a.payloadJson()).path("plan").asLong();
  }

  @Override
  public List<Long> involvedCustomers(Approval a) {
    return customersOf(a);
  }

  @Override
  public boolean notifiesOwnResult() {
    return true;
  }

  @Override
  public boolean producesEffectiveTime() {
    return true;
  }

  private static BizException changed() {
    return new BizException(409, ReviewScopeOps.STRUCTURE_CHANGED, "结构已变化，请驳回后重新发起");
  }

  @Override
  public void onApproved(Approval a, Reviewer by, Object subject) {
    Subject s = (Subject) subject;
    IbMoveRepo.Order o = repo.byNo(a.no());
    if (o == null || !IbMoveRepo.PENDING.equals(o.status())) throw new BizException(409, "NOT_PENDING", "这张单已经不在审批中");
    if (s.held().scope() == null || s.quota() == null) throw changed();
    // 6.6a 兜底：按锁住时的结构重算，和单上的逐项比
    IbMoves.Result r;
    try {
      r = IbMoves.compute(s.parents(), o.ibId(), o.newParentIbId(), o.withSubtree());
    } catch (BizException e) {
      throw changed();
    }
    if (!Objects.equals(r.oldParent(), o.oldParentIbId())) throw changed();
    Map<Long, List<Long>> want = new LinkedHashMap<>();
    for (MoveQuota.Chain c : o.draft().chains()) want.put(c.bottom(), c.members());
    if (!want.equals(r.chains())) throw changed();
    scopes.recheck(s.held(), new Scope(r.scopeIbs(), r.scopeChains(), Set.of()));
    Long newPlan = s.quota().planOf().get(o.newParentIbId());
    if (newPlan == null || newPlan != o.planId()) throw new BizException(409, "CAP_CHANGED", "新上级的方案已变，请驳回后重新发起");
    Set<Long> rebind = Objects.equals(s.quota().planOf().get(o.ibId()), o.planId()) ? Set.of() : new TreeSet<>(r.moved());
    Stamp e = effective.forReview();
    // IB 节点：上级、层级；上级段：上级变了的关旧开新
    for (Map.Entry<Long, Long> p : r.parents().entrySet()) {
      jdbc.update("UPDATE ib_node SET parent_ib_id = ? WHERE id = ?", p.getValue(), p.getKey());
      jdbc.update("UPDATE ib_parent_log SET effective_to_mt5_utc = ? WHERE ib_id = ? AND effective_to_mt5_utc IS NULL", e.mt5Utc(), p.getKey());
      jdbc.update("INSERT INTO ib_parent_log (ib_id, parent_ib_id, effective_from_mt5_utc, effective_from_server, effective_from_offset, effective_to_mt5_utc,"
          + " source, created_at) VALUES (?, ?, ?, ?, ?, NULL, ?, ?)", p.getKey(), p.getValue(), e.mt5Utc(), e.server(), e.offset(), a.no(), e.crmAtUtc());
    }
    for (Map.Entry<Long, int[]> lv : r.levels().entrySet()) {
      if (lv.getValue()[0] != lv.getValue()[1]) jdbc.update("UPDATE ib_node SET level = ? WHERE id = ?", lv.getValue()[1], lv.getKey());
    }
    quota.activate(s.quota(), o.draft().chains(), rebind, a.no(), by.staffId(), e);
    if (!rebind.isEmpty()) trees.setPlan(rebind, o.planId());
    // 跟着客户的账号（当前挂在原默认上级下的）改到新上级；单独挂靠到别处的不动（S-Q14、R-10-11）；客户默认上级跟着改
    List<Long> moved = new ArrayList<>();
    for (Moving m : o.draft().customers()) {
      for (IbApplyRepo.Owned acc : s.owned().getOrDefault(m.customer(), List.of())) {
        if (!Objects.equals(acc.ibId(), m.fromIb())) continue;
        attrs.reassignAt(acc.login(), m.toIb(), a.no(), e);
        moved.add(acc.login());
      }
      customers.setParentIb(m.customer(), m.toCustomer(), e.crmAtUtc());
    }
    repo.approve(a.no(), e.mt5Utc(), e.server(), e.offset(), e.crmAtUtc());
    scopes.release(new Order(a.type(), a.no()));
    Map<String, Object> before = new LinkedHashMap<>();
    before.put("parent", o.oldParentIbId() == null ? "无" : String.valueOf(o.oldParentIbId()));
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("parent", o.newParentIbId());
    after.put("withSubtree", o.withSubtree());
    after.put("ibs", r.levels().keySet());
    after.put("chains", r.chains().size());
    if (!rebind.isEmpty()) after.put("plan", o.planId());
    if (!moved.isEmpty()) after.put("accountsMoved", moved);
    after.put("effectiveServer", e.server().toString().replace('T', ' '));
    audit.write(new Audit.Entry(Actor.staff(by.staffId(), by.name()), IbMoveService.CATEGORY, "ib_node", String.valueOf(o.ibId()), "IB 换上级生效", before, after,
        Map.of("no", a.no()), by.ip(), null, true));
    List<Long> notify = new ArrayList<>();
    notify.add(o.ibId());
    notify.add(o.newParentIbId());
    if (o.oldParentIbId() != null) notify.add(o.oldParentIbId());
    events.publishEvent(new IbMoveNotices.Effective(a.no(), o.initiatorStaffId(), notify, e.server()));
  }

  @Override
  public void onRejected(Approval a, Reviewer by, String reason, Object subject) {
    repo.finishNow(a.no(), IbMoveRepo.REJECTED, reason);
    scopes.release(new Order(a.type(), a.no()));
  }

  @Override
  public void onWithdrawn(Approval a, Object subject) {
    repo.finishNow(a.no(), IbMoveRepo.WITHDRAWN, null);
    scopes.release(new Order(a.type(), a.no()));
  }
}
