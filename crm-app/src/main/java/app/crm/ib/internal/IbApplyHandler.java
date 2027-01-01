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
import app.crm.ib.api.ReviewScopeOps.Conflict;
import app.crm.ib.api.ReviewScopeOps.Kind;
import app.crm.ib.api.ReviewScopeOps.Order;
import app.crm.ib.api.ReviewScopeOps.Scope;
import app.crm.ib.internal.IbApplyRepo.App;
import app.crm.rebate.api.NewIbQuota;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * IB 申请（审批类型 {@code IB_APPLY}）的审批处理器（第 5 批 B5-6；说明书 R-07-11、R-07-17、7.7；技术方案 6.6a、10.5）。
 *
 * <p><b>锁</b>（审批中心锁审批单之前，{@link #lockSubject}；只用加锁读，LockOrder 规则 10）：
 * 客户行（{@link Customers#lockAndRead}，客户 id 取审批单 payload）→ IB 申请单（「IB 申请单」层，先拿到最新的拟定上级 / 方案 / 额度，才知道锁哪棵树）
 * → 契约 H {@link ReviewScopeOps#probe}（所选上级的顶级 IB 行 → 往上每一级 → 在审登记；没选上级不调）→ 闸门行（{@link app.crm.ib.api.ReviewGate#enter}，
 * 不管选没选上级都拿，LockOrder 规则 19）→ 「版本」层（方案行 → 方案生效版本 → 上级的方案绑定段，{@link NewIbQuota#lock}）
 * → 「账号」层（客户的账号 → 当前归属段，{@link IbApplyRepo#lockAccounts}；读最新提交的，#99 审查 🔴）。
 * {@link #onApproved} 只用锁住时读到的这一份（{@link Subject}），不再普通读这些表（规则 8）。
 *
 * <p><b>通过</b>（同一事务、同一生效时刻 e = {@link EffectiveTime#forReview()}，R-07-11）：IB 节点（上级、层级、状态正常、推广码、当前方案冗余列）、
 * IB 上级段、方案绑定段、以新 IB 为链底的链路额度 v1（人员快照）、所选上级和客户默认上级不同时：跟着客户的账号的归属段 + 客户的默认上级（R-07-08；
 * 单独挂靠到别处的账号不动，AC-07-53）。之前任一项不过（没认证、有冲突的在审单、结构变了、上限变了、超过 5 级）→ 抛 409，审批中心整个回滚，单子留在审核中。
 * 给申请人、所选上级的客户通知（E-22）在通过事务里写（{@link IbApplyNotices#approvedInTx}，资金 1 / 通知 1 第二步）；员工站内信在提交后另发。
 */
@Component
public class IbApplyHandler implements ApprovalTypeHandler {
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final JdbcTemplate jdbc;
  private final IbApplyRepo repo;
  private final Customers customers;
  private final ReviewScopeOps scopes;
  private final app.crm.ib.api.ReviewGate gate;
  private final IbTrees trees;
  private final NewIbQuota quota;
  private final AccountAttrs attrs;
  private final EffectiveTime effective;
  private final Audit audit;
  private final ApplicationEventPublisher events;
  private final IbApplyNotices notices;

  public IbApplyHandler(JdbcTemplate jdbc, IbApplyRepo repo, Customers customers, ReviewScopeOps scopes, app.crm.ib.api.ReviewGate gate, IbTrees trees,
      NewIbQuota quota, AccountAttrs attrs, EffectiveTime effective, Audit audit, ApplicationEventPublisher events, IbApplyNotices notices) {
    this.notices = notices;
    this.jdbc = jdbc;
    this.repo = repo;
    this.customers = customers;
    this.scopes = scopes;
    this.gate = gate;
    this.trees = trees;
    this.quota = quota;
    this.attrs = attrs;
    this.effective = effective;
    this.audit = audit;
    this.events = events;
  }

  @Override
  public String type() {
    return IbApplyService.TYPE;
  }

  /** 锁住时读到的 */
  record Subject(App app, Customers.Locked customer, Optional<Conflict> conflict, Map<Long, Long> parents, NewIbQuota.Locked quota,
      List<IbApplyRepo.Owned> accounts) {}

  @Override
  public Object lockSubject(Approval a) {
    // 客户 id 从审批单 payload 拿（建单时写死、不变），先锁客户行，再锁申请单（LockOrder：客户行 → IB 申请单 → IB 节点 → 在审登记 → 版本）
    // #177 方向 B（C3）：所选上级的客户（通过时 setParentIb 的外键）和客户本人一起按升序先锁上
    customers.lockAll(java.util.Arrays.asList(customerOf(a), parentCustomerOf(a)));
    Customers.Locked c = customers.lockAndRead(customerOf(a));
    App app = repo.lockByNo(a.no());
    if (app == null) throw new BizException(404, "APPLY_NOT_FOUND", "没有这张申请");
    // #183 审查 🟡5：上面按 payload 锁的上级客户，要和锁住的申请单上的所选上级对得上（审核人改上级时同一事务改 payload；
    // 审批中心事务外看的那一眼早于改动时这里对不上）→ 409，什么都没做，刷新后重试
    var payloadParent = JSON.readTree(a.payloadJson()).path("parentIb");
    if (!payloadParent.isMissingNode() && !java.util.Objects.equals(payloadParent.isNull() ? null : payloadParent.asLong(), app.parentIbId())) {
      throw new BizException(409, "STATE_CHANGED", "申请单的上级刚被改过，请刷新后重试");
    }
    Optional<Conflict> conflict = Optional.empty();
    if (app.parentIbId() != null) {
      // 冲突表"IB 申请'通过'"一行只看链（所选上级那条链 = 链底是上级的链）和子树（所选上级在别人的子树里），所以 ibIds 给上级一个就够判；
      // probe 先锁上级所在的顶级 IB 行、再往上每一级（lockedParents 拿到整条链）
      conflict = scopes.probe(Kind.IB_APPLY_APPROVE, new Scope(Set.of(app.parentIbId()), Set.of(app.parentIbId()), Set.of()));
    }
    // crm-gap-insert-legacy#3（LockOrder 规则 19）：下面锁方案绑定段、账号归属段都会锁间隙，通过时还要往这几张表插行、释放在审登记，
    // 先拿闸门行排队。选了上级时 probe 里已经拿了（同一行再锁无副作用）；没选上级时以前不排队：两张顶级 IB 申请的客户账号登录号交错，
    // 同时通过 20/20 死锁（纯 SQL 实测；GateFirstDbTest ①）。驳回 / 撤回也走这里，释放在审登记同样排在闸门后面（GateFirstDbTest ②）。
    // 闸门是全局一行，IB 申请的通过 / 驳回 / 撤回和别的碰这几张表的审批全串行——频率低，可以接受
    gate.enter();
    Map<Long, Long> parents = trees.lockedParents();
    NewIbQuota.Locked q = quota.lock(app.planId(), app.parentIbId());
    // 「账号」层：客户的账号和当前归属段，加锁读最新的（#99 审查 🔴：普通读会用审批中心定下的旧快照选"跟着客户的账号"）
    List<IbApplyRepo.Owned> accounts = repo.lockAccounts(app.customerId());
    return new Subject(app, c, conflict, parents, q, accounts);
  }

  /** 旧申请单（payload 没有上级的客户号）要先在第 1 步保存一次 */
  static final String OLD_APPLY_RESAVE = "OLD_APPLY_RESAVE";

  static long customerOf(Approval a) {
    return JSON.readTree(a.payloadJson()).path("customerId").asLong();
  }

  /** 所选上级 IB 的客户号（建单时写进 payload；没选上级、或旧单没有这一项为 null） */
  static Long parentCustomerOf(Approval a) {
    var n = JSON.readTree(a.payloadJson()).path("parentCustomer");
    return n.isMissingNode() || n.isNull() ? null : n.asLong();
  }

  @Override
  public List<Long> involvedCustomers(Approval a) {
    return List.of(customerOf(a));
  }

  @Override
  public boolean notifiesOwnResult() {
    return true;
  }

  @Override
  public boolean producesEffectiveTime() {
    return true;
  }

  @Override
  public void onApproved(Approval a, Reviewer by, Object subject) {
    Subject s = (Subject) subject;
    App app = s.app();
    // #347 审查 crm-review#78 🟡1 / crm-review#79 🔴1（主会话 01-01 选 B'）：payload 里的 parentCustomer 是 #177（2026-12-23）才加的。更早建的单选了上级却没有这一项，
    // lockSubject 锁不到上级客户行，往下给上级写"新下级"会抛错。lockSubject 里不能先普通读去补（规则 15），也不能在申请单之后再锁客户行（锁顺序）；
    // 也不能在 lockSubject 里拦（领取、释放、驳回、撤回、挂起都先走它，会一起挡住）。只在"通过"这里拦：第一句、什么都还没写，
    // 审批中心包成 409 HANDLER_REJECTED（why = OLD_APPLY_RESAVE）、整个回滚。审核人在第 1 步点一次"保存"（IbApplyService#saveDraft 会补 payload）再通过。
    // a 是审批中心锁住的审批单、app 是 lockSubject 锁住的申请单，都不是普通读
    if (app.parentIbId() != null && parentCustomerOf(a) == null) {
      throw new BizException(409, OLD_APPLY_RESAVE, "这是 2026-12-23 之前提交的旧申请，缺上级信息：请在 IB 申请页审核第 1 步点“保存”补上，再点通过");
    }
    if (!IbApplyRepo.PENDING.equals(app.status())) throw new BizException(409, "NOT_PENDING", "这张申请已经不在审核中");
    if (!s.customer().kycVerified()) throw new BizException(409, "NOT_VERIFIED", "客户还没认证");
    if (s.conflict().isPresent()) {
      Order o = s.conflict().get().order();
      throw new BizException(409, ReviewScopeOps.CONFLICT, "有在审的单（" + o.no() + "），先等它处理完", Map.of("orderType", o.type(), "orderNo", o.no()));
    }
    Long parent = app.parentIbId();
    List<Long> chain = parent == null ? List.of() : IbTrees.chainIn(s.parents(), parent);
    if (parent != null && chain.isEmpty()) throw new BizException(409, ReviewScopeOps.STRUCTURE_CHANGED, "结构已变化，请重填");
    if (!chain.equals(app.draft().members())) throw new BizException(409, ReviewScopeOps.STRUCTURE_CHANGED, "结构已变化，请重填");
    if (chain.size() + 1 > IbApplyService.MAX_LEVEL) throw new BizException(409, "TOO_DEEP", "超过 5 级");
    if (parent != null && !Objects.equals(s.quota().parentPlanId(), app.planId())) throw new BizException(409, "CAP_CHANGED", "方案已变，请重填");
    Stamp e = effective.forReview();
    long ibId;
    String code;
    try {
      // B5-9：对接销售 = 成为 IB 那一刻客户档案上的销售（R-12-06；客户行在事务开头加锁读过，这里是最新的）
      code = insertNode(app.customerId(), parent, chain.size() + 1, app.planId(), s.customer().customer().salesId(), e);
      ibId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    } catch (DuplicateKeyException ex) {
      throw new BizException(409, "ALREADY_IB", "这位客户已经是 IB");
    }
    jdbc.update("INSERT INTO ib_parent_log (ib_id, parent_ib_id, effective_from_mt5_utc, effective_from_server, effective_from_offset, effective_to_mt5_utc,"
        + " source, created_at) VALUES (?, ?, ?, ?, ?, NULL, ?, ?)", ibId, parent, e.mt5Utc(), e.server(), e.offset(), a.no(), e.crmAtUtc());
    List<Long> members = new ArrayList<>(chain);
    members.add(ibId);
    quota.activate(s.quota(), ibId, members, app.draft().rows(), a.no(), by.staffId(), e);
    // R-07-08：所选上级和客户现在的默认上级不同 → 客户默认上级、跟着客户的账号都改；单独挂靠到别处的不动
    Long parentCustomer = parent == null ? null : repo.customerOfNode(parent);
    Long oldDefault = repo.nodeOfCustomer(s.customer().customer().parentIbId());
    List<Long> moved = new ArrayList<>();
    if (!Objects.equals(parent, oldDefault)) {
      for (IbApplyRepo.Owned acc : s.accounts()) {
        if (!Objects.equals(acc.ibId(), oldDefault)) continue;
        attrs.reassignAt(acc.login(), parent, a.no(), e);
        moved.add(acc.login());
      }
      customers.setParentIb(app.customerId(), parentCustomer, e.crmAtUtc());
    }
    repo.approve(a.no(), ibId, e.mt5Utc(), e.server(), e.offset(), e.crmAtUtc());
    scopes.release(new Order(a.type(), a.no()));
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("ib", ibId);
    after.put("parent", parent == null ? "无" : String.valueOf(parent));
    after.put("level", chain.size() + 1);
    after.put("plan", app.planId());
    after.put("promoCode", code);
    after.put("effectiveServer", e.server().toString().replace('T', ' '));
    if (!moved.isEmpty()) after.put("accountsMoved", moved);
    audit.write(new Audit.Entry(Actor.staff(by.staffId(), by.name()), IbApplyService.CATEGORY, "ib_node", String.valueOf(ibId), "IB 申请通过", Map.of(), after,
        Map.of("no", a.no()), by.ip(), null, true));
    // 资金 1 / 通知 1 第二步：客户 E-22 和审批同提交（申请人、所选上级的客户行 lockSubject 开头已锁）；写失败整个回滚
    IbApplyNotices.Approved done = new IbApplyNotices.Approved(a.no(), app.customerId(), ibId, parent, app.initiatorStaffId(), s.customer().customer().salesId(),
        app.inviterIbId(), code);
    notices.approvedInTx(s.customer().customer(), parentCustomer, done);
    events.publishEvent(done);
  }

  /** 插 IB 节点（带推广码；撞了别人的码换一个重插，InnoDB 撞唯一键只回滚这一句）；撞了客户唯一键（已经是 IB）照抛 */
  private String insertNode(long customerId, Long parent, int level, long planId, Long liaison, Stamp e) {
    for (int attempt = 0; attempt < 20; attempt++) {
      // 和 PromoCodes 同一种格式：IB + 8 位十六进制（PromoRepo.codeFor 普通读 ib_node，审批事务里锁过 ib_node 之后不能用，LockOrder 规则 8）
      String code = "IB" + String.format("%08X", RANDOM.nextInt());
      try {
        jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at, plan_id, liaison_sales_id)"
            + " VALUES (?, ?, ?, ?, 'ACTIVE', ?, ?, ?, ?)", customerId, parent, level, code, e.mt5Utc(), e.crmAtUtc(), planId, liaison);
        return code;
      } catch (DuplicateKeyException ex) {
        // 撞的是推广码唯一键 → 换一个码；撞客户唯一键（已经是 IB）照抛。按键名判，不再普通读 ib_node（审批事务里锁过 ib_node，规则 8）
        if (String.valueOf(ex.getMessage()).contains("uk_ib_node_promo")) continue;
        throw ex;
      }
    }
    throw new IllegalStateException("生成推广码失败（连续撞码）");
  }

  @Override
  public void onRejected(Approval a, Reviewer by, String reason, Object subject) {
    App app = ((Subject) subject).app();
    repo.finishNow(a.no(), IbApplyRepo.REJECTED, reason);
    scopes.release(new Order(a.type(), a.no()));
    events.publishEvent(new IbApplyNotices.Rejected(a.no(), app.customerId(), app.initiatorStaffId(), ((Subject) subject).customer().customer().salesId(),
        app.inviterIbId(), reason));
  }

  @Override
  public void onWithdrawn(Approval a, Object subject) {
    repo.finishNow(a.no(), IbApplyRepo.WITHDRAWN, null);
    scopes.release(new Order(a.type(), a.no()));
  }
}
