package app.crm.approval.api;

import app.crm.approval.internal.ApprovalRepo;
import app.crm.approval.internal.ApprovalRepo.Suspend;
import app.crm.approval.internal.ApprovalRepo.TypeRow;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.docno.DocNo;
import app.crm.common.docno.DocNoAllocator;
import app.crm.common.error.BizException;
import app.crm.common.guard.ProductionGuard;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.EffectiveTime;
import app.crm.common.time.ServerTime;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 审批中心（说明书 16；流程 ⑯；技术方案 8.4、8.5；第 1 批 D2）。别的模块（后台接口、以后各批的业务）只通过这个类建单、领取、审批。
 *
 * <p><b>事务和锁</b>：写操作的方法都要在调用方的事务里调（没有事务直接抛异常），调用方先按全局锁顺序锁好操作人
 * （在职超管集合 → 角色行 → 角色权限点 → 员工行，后台的 {@code ApprovalAdminService}），这里接着锁：
 * <b>业务单</b>（类型处理器的 {@link ApprovalTypeHandler#lockSubject}）→ <b>审批单</b>（{@code FOR UPDATE OF a}）→ 审批步骤 / 挂起原因。
 * 技术方案 8.4 正文写的是"条件更新审批单 → 写步骤 → 调原流程"，和 05-5、8.4 挂起一段的"先锁出金单再锁审批单"不一致：按后者统一（Amos 12-10 定，
 * 合并后产品改技术方案正文）。释放（禁用员工、改角色、改角色权限点）是"员工行 → 审批单"，不碰业务单；定时释放只碰审批单。都和上面同向。
 *
 * <p><b>30 分钟</b>：领取时刻 + 30 分钟之前（不含）有效，正好到 30:00.000 就算释放（C106）；提交时和定时任务用同一个判断 {@link #expired}。
 * 提交时发现已过期：在同一个事务里放回待领取、记"释放"审计，再抛 {@link ClaimExpiredException}（调用方 noRollbackFor），不依赖定时任务有没有跑过。
 *
 * <p><b>截止时间</b>：生成时刻 + 类型时限；过了截止（现在 &gt; 截止）标红、算"已超时"；没过、剩下不到 4 小时（含正好到截止那一刻）标橙；
 * 正好剩 4 小时不标（Amos 12-10 按边界提议定）。查询时按服务器时钟算。
 */
@Service
public class ApprovalCenter {
  private static final Logger log = LoggerFactory.getLogger(ApprovalCenter.class);
  /** 审计类别（说明书 33 的 SJ-2"审批"：领取、释放、通过、驳回、撤回） */
  public static final String CATEGORY = "审批";
  public static final String OBJECT = "approval";
  /** 离截止不到这么久标橙（R-16-04） */
  public static final Duration ORANGE_WITHIN = Duration.ofHours(4);
  /** 驳回原因、挂起原因最多几个字（approval.result_reason、audit_log.reason 是 VARCHAR(500)） */
  public static final int REASON_MAX = 500;
  public static final int SUMMARY_MAX = 200;

  /**
   * 测试单能选的截止（产品审查 PR #17 🟡3）：24 小时后（默认）/ 3 小时后（看橙色）/ 1 小时前已超时（看红色），单位分钟。
   * 只有测试类型能指定截止，别的类型一律按类型配置；不在这三个里 → 400 BAD_DEADLINE。
   */
  public static final Set<Integer> TEST_DEADLINE_MINUTES = Set.of(1440, 180, -60);
  public static final int SUSPEND_REASON_MAX = 200;
  /** 批量领取一次最多几张 */
  public static final int BATCH_MAX = 100;
  /** 列表一次最多返回几张（分页随列表通用规范 L4 在后面的批次做） */
  public static final int LIST_MAX = 500;
  private static final DateTimeFormatter SECOND = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  /** 释放的原因（审计 after.why） */
  public static final String WHY_TIMEOUT = "TIMEOUT";
  public static final String WHY_MANUAL = "MANUAL";
  public static final String WHY_STAFF_DISABLED = "STAFF_DISABLED";
  public static final String WHY_PERM_CHANGED = "PERM_CHANGED";
  public static final String WHY_SUSPENDED = "SUSPENDED";

  private final ApprovalRepo repo;
  private final Audit audit;
  private final Clock clock;
  private final DocNoAllocator docNo;
  private final ApplicationEventPublisher events;
  private final Map<String, ApprovalTypeHandler> handlers = new HashMap<>();
  private final boolean production;
  /** 领取多少分钟自动放回：crm-proto-gap#1 第 4 项起后台"系统参数"为准（{@link app.crm.common.param.SystemParams#claimMinutes()}），没有退回 CRM_APPROVAL_CLAIM_MINUTES */
  private final java.util.function.IntSupplier claimMinutesSource;
  private final TransactionTemplate tx;
  private final EffectiveTime effectiveTime;

  @org.springframework.beans.factory.annotation.Autowired
  public ApprovalCenter(ApprovalRepo repo, Audit audit, Clock clock, DocNoAllocator docNo, ApplicationEventPublisher events, List<ApprovalTypeHandler> handlers,
      Environment env, PlatformTransactionManager txm, app.crm.common.param.SystemParams params, EffectiveTime effectiveTime) {
    this(repo, audit, clock, docNo, events, handlers, env, txm, params::claimMinutes, effectiveTime);
  }

  /** 单元测试用：固定分钟数 */
  ApprovalCenter(ApprovalRepo repo, Audit audit, Clock clock, DocNoAllocator docNo, ApplicationEventPublisher events, List<ApprovalTypeHandler> handlers,
      Environment env, PlatformTransactionManager txm, int claimMinutes, EffectiveTime effectiveTime) {
    this(repo, audit, clock, docNo, events, handlers, env, txm, checked(claimMinutes), effectiveTime);
  }

  private static java.util.function.IntSupplier checked(int claimMinutes) {
    if (claimMinutes < 1) throw new IllegalStateException("crm.approval.claim-minutes 至少 1 分钟");
    return () -> claimMinutes;
  }

  private ApprovalCenter(ApprovalRepo repo, Audit audit, Clock clock, DocNoAllocator docNo, ApplicationEventPublisher events, List<ApprovalTypeHandler> handlers,
      Environment env, PlatformTransactionManager txm, java.util.function.IntSupplier claimMinutes, EffectiveTime effectiveTime) {
    this.repo = repo;
    this.effectiveTime = effectiveTime;
    this.audit = audit;
    this.clock = clock;
    this.docNo = docNo;
    this.events = events;
    this.production = ProductionGuard.isProduction(env);
    this.claimMinutesSource = claimMinutes;
    this.tx = new TransactionTemplate(txm);
    for (ApprovalTypeHandler h : handlers) {
      if (this.handlers.put(h.type(), h) != null) throw new IllegalStateException("审批类型处理器重复：" + h.type());
    }
  }

  public int claimMinutes() {
    return claimMinutesSource.getAsInt();
  }

  LocalDateTime now() {
    return ClockConfig.utc(clock).truncatedTo(ChronoUnit.MILLIS);
  }

  /**
   * 事务外定位一张单（规则 15，"RR 快照早于加锁"第 7 次）：普通读审批单，只用它不会变的字段（单号、类型、关联对象、发起人）找到要先锁的业务单；
   * 没有这张单、类型认不出 → 404。之后在调用方新开的事务里按 角色 → 权限点 → 员工 → 业务单 → 审批单 加锁，状态等会变的字段一律从加锁读拿。
   * 在事务里调（测试把整段并进外层事务）照样能用，只是快照会定在加锁之前——生产代码由 LockOrder 规则 15（PlainReadFirstTest）拦。
   */
  public Located locate(long id) {
    Approval p = repo.peek(id);
    Kind k = p == null ? null : kind(p.type());
    if (k == null) throw notFound();
    return located(p, k);
  }

  /**
   * 夏令时结束那一小时（R-16-10）在定位时就判好（规则 15，crm-rule15-legacy#1 PR②：以前在审批事务里锁完单子后才读 clock_sample 取偏差，
   * 这次普通读定了快照、之后处理器还要锁钱包）。只给会产生生效时刻的类型读；处理器里 {@link EffectiveTime#forReview()} 取生效时刻时再判一次、以那次为准（10.5 第 3 条）
   */
  private Located located(Approval p, Kind k) {
    return new Located(p, k, k.handler().producesEffectiveTime() && effectiveTime.inDstEndHourNow());
  }

  /**
   * 事务外定位好的一张单（{@link #locate}、{@link #locateByCustomer}）：普通读到的审批单（只用不会变的字段）和类型配置（审核权限点、是否启用）。
   * 带进事务里的 claim / approve / reject / withdraw / release / suspend / unsuspend，事务里不再普通读审批单和类型表（规则 15）。
   */
  public static final class Located {
    private final Approval approval;
    private final Kind kind;
    /** 定位时判的"通过要灰"：会产生生效时刻、而且按 MT5 时钟在夏令时结束那一小时里（{@link #located}） */
    private final boolean dstEndHour;

    private Located(Approval approval, Kind kind, boolean dstEndHour) {
      this.approval = approval;
      this.kind = kind;
      this.dstEndHour = dstEndHour;
    }

    public Approval approval() {
      return approval;
    }
  }

  /** 事务外按类型 + 关联对象定位客户自己发起的单（门户撤回；规则 15）：没有、不是这位客户发起的一律 404 */
  public Located locateByCustomer(String type, String refId, long customerId) {
    return byCustomer(type, refId, customerId);
  }

  private Located byCustomer(String type, String refId, long customerId) {
    Long id = repo.idByRef(type, refId);
    Approval peek = id == null ? null : repo.peek(id);
    Kind k = peek == null ? null : kind(peek.type());
    if (k == null) throw notFound();
    if (!Approval.BY_CUSTOMER.equals(peek.initiatorType()) || peek.initiatorId() == null || peek.initiatorId() != customerId) throw notFound();
    return located(peek, k);
  }

  /**
   * 事务外按类型 + 关联对象定位这件事最新的一张单，给系统撤回用（{@link #withdrawBySystem}；规则 15）：没有、类型停用、已结束都回 null。
   * crm-sync-baseline#3（#234 复审 🟡1）：业务对象已经由系统作废（例如 MT5 新基线作废），审批单不该留成待办
   */
  public Located locateOpenByRef(String type, String refId) {
    Long id = repo.idByRef(type, refId);
    Approval peek = id == null ? null : repo.peek(id);
    Kind k = peek == null ? null : kind(peek.type());
    if (k == null || peek.finished()) return null;
    return located(peek, k);
  }

  /** 事务里按单号找（旧写法，测试和挂起类接口用）：普通读审批单 + 类型表，快照定在这里 */
  private Located inTx(long id) {
    Approval p = repo.peek(id);
    Kind k = p == null ? null : kind(p.type());
    return k == null ? null : located(p, k);
  }

  private static void requireTx() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("审批中心的写操作要在调用方的事务里调");
  }

  /** 领取是否已过期：领取时刻 + 30 分钟 ≤ 现在（正好到点算过期） */
  boolean expired(Approval a, LocalDateTime now) {
    return Approval.CLAIMED.equals(a.status()) && a.claimedAt() != null && !now.isBefore(a.claimedAt().plusMinutes(claimMinutes()));
  }

  /** 一种类型：配置 + 处理器；没有处理器（例如生产里的测试类型）、停用了的都当不存在 */
  private record Kind(TypeRow row, ApprovalTypeHandler handler) {}

  private static ApprovalFinished finished(Kind k, Approval a, String result, Long reviewerId, String reason) {
    return new ApprovalFinished(a.id(), a.no(), a.type(), k.row().nameZh(), k.row().nameEn(), k.handler().notifiesOwnResult(), result, a.initiatorType(),
        a.initiatorId(), reviewerId, reason);
  }

  private Kind kind(String type) {
    TypeRow t = repo.type(type);
    ApprovalTypeHandler h = handlers.get(type);
    if (t == null || h == null || !t.enabled() || (t.testOnly() && production)) return null;
    return new Kind(t, h);
  }

  /** 看的人能审的类型（列表、角标只列这些，R-16-01） */
  private Map<String, TypeRow> reviewable(Reviewer r) {
    Map<String, TypeRow> out = new LinkedHashMap<>();
    for (TypeRow t : repo.types()) if (kind(t.type()) != null && r.canReview(t.reviewPerm())) out.put(t.type(), t);
    return out;
  }

  // ------------------------------------------------------------------ 建单

  /**
   * 建一张审批单（各流程调；第 1 批只有测试类型）。refId 为空时关联对象记单号本身。summary 已由调用方校验字符；这里再判必填和长度。
   * 测试类型在生产一律拒绝（第一道；第二道是 ProductionGuard 启动检查，第三道是生产不注册测试类型的处理器）。
   */
  public long create(String type, String refId, String summary, String payloadJson, String initiatorType, Long initiatorId, String initiatorName, Actor actor,
      String ip) {
    return create(type, refId, summary, payloadJson, initiatorType, initiatorId, initiatorName, actor, ip, null);
  }

  /** 同上；deadlineMinutes 不为空时截止 = 现在 + 这么多分钟（可以是负数 = 已超时），只有测试类型能用、只能是 {@link #TEST_DEADLINE_MINUTES} 里的 */
  public long create(String type, String refId, String summary, String payloadJson, String initiatorType, Long initiatorId, String initiatorName, Actor actor,
      String ip, Integer deadlineMinutes) {
    return doCreate(null, type, refId, summary, payloadJson, initiatorType, initiatorId, initiatorName, actor, ip, deadlineMinutes);
  }

  /**
   * 事务外先取一个审批单号（项目地图第 4 节第 33 条：取号是 {@code REQUIRES_NEW}，在业务事务里取会一个请求占两个连接）。
   * 取了没用上（业务判重失败）只是空一个号。在事务里调直接抛。
   */
  public String allocateNo() {
    if (TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("审批单号要在事务外取（第 33 条）");
    return docNo.next(DocNo.Type.APR, ServerTime.serverDay(now().toInstant(ZoneOffset.UTC)));
  }

  /**
   * 业务单在审时改了建单时写进 payload 的东西（IB 申请审核人改所选上级，#183 审查 🟡5）：在调用方事务里把还没结束的审批单 payload 换成新的；
   * 审批单已结束（通过 / 驳回 / 撤回）改不到抛 409 STATE_CHANGED
   */
  public void updatePayload(String type, String no, String payloadJson) {
    if (!repo.setPayload(no, type, payloadJson)) throw new BizException(409, "STATE_CHANGED", "审批单状态已变化，请刷新");
  }

  /** 用事务外取好的单号（{@link #allocateNo}）建单；别的和 {@link #create(String, String, String, String, String, Long, String, Actor, String)} 一样 */
  public long createWithNo(String no, String type, String refId, String summary, String payloadJson, String initiatorType, Long initiatorId, String initiatorName,
      Actor actor, String ip) {
    if (no == null || no.isBlank()) throw new IllegalArgumentException("审批单号为空");
    return doCreate(no, type, refId, summary, payloadJson, initiatorType, initiatorId, initiatorName, actor, ip, null);
  }

  private long doCreate(String preNo, String type, String refId, String summary, String payloadJson, String initiatorType, Long initiatorId, String initiatorName,
      Actor actor, String ip, Integer deadlineMinutes) {
    requireTx();
    TypeRow t = repo.type(type);
    if (t != null && t.testOnly() && production) throw new BizException(403, "TEST_TYPE_IN_PRODUCTION", "测试审批类型只在测试环境能用");
    Kind k = kind(type);
    if (k == null) throw new BizException(400, "TYPE_UNAVAILABLE", "没有这种审批类型，或已停用");
    String s = summary == null ? "" : summary.strip();
    if (s.isEmpty() || s.codePointCount(0, s.length()) > SUMMARY_MAX) throw new BizException(400, "SUMMARY_INVALID", "审什么必填（最多 " + SUMMARY_MAX + " 个字）");
    if (deadlineMinutes != null) {
      if (!k.row().testOnly()) throw new BizException(400, "DEADLINE_NOT_ALLOWED", "只有测试审批单能指定截止时间");
      if (!TEST_DEADLINE_MINUTES.contains(deadlineMinutes)) throw new BizException(400, "BAD_DEADLINE", "截止时间只能选 24 小时后、3 小时后、1 小时前已超时");
    }
    LocalDateTime now = now();
    String no = preNo != null ? preNo : docNo.next(DocNo.Type.APR, ServerTime.serverDay(now.toInstant(ZoneOffset.UTC)));
    LocalDateTime deadline = now.plusMinutes(deadlineMinutes != null ? deadlineMinutes : k.row().deadlineMinutes());
    long id = repo.insert(no, type, refId == null ? no : refId, s, payloadJson, initiatorType, initiatorId, initiatorName, deadline, now);
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("no", no);
    after.put("type", type);
    after.put("summary", s);
    after.put("deadline", wall(deadline));
    audit.write(new Entry(actor, CATEGORY, OBJECT, String.valueOf(id), "新建", null, after, null, ip, null, false));
    return id;
  }

  // ------------------------------------------------------------------ 领取、释放

  /** 先不加锁看一眼（找类型好先锁业务单），再锁业务单、锁审批单；subject 是类型处理器锁业务单时返回的（交回 onApproved / onRejected） */
  private record Locked(Approval a, Kind k, Object subject) {}

  /**
   * 这个人看不看得到这张单：能审这种类型，或者是发起人。看不到的单，详情、领取、批量领取、通过、驳回、放弃、撤回一律 404，和"没有这张单"一样
   * （不让人分出"单号存在、只是我看不到"；PR #17 运维安全审查 🟡1）
   */
  private static boolean visible(Reviewer r, Approval a, Kind k) {
    return r.canReview(k.row().reviewPerm()) || a.initiatedByStaff(r.staffId());
  }

  /**
   * 客户数据范围（R-31-02、TZ-9；crm-scope-fix#1）：这张单涉及的客户（处理器的 {@link ApprovalTypeHandler#involvedCustomers}）都在 scope 里才算看得到；
   * 不涉及客户的单（系统类、配置类）只按权限点；发起人自己总看得到自己发起的单（撤回要用）。普通读客户表，<b>只在事务外调</b>（规则 15）。
   */
  private static boolean inScope(CustomerScope scope, long staffId, Approval a, Kind k) {
    if (scope.seesAll() || a.initiatedByStaff(staffId)) return true;
    List<Long> ids = k.handler().involvedCustomers(a);
    return ids.isEmpty() || scope.visible(ids).containsAll(ids);
  }

  /** 一批单按数据范围过滤（一条查询查完所有涉及的客户）；全部范围原样返回 */
  private List<Approval> scoped(Reviewer r, List<Approval> rows) {
    if (r.scope().seesAll() || rows.isEmpty()) return rows;
    Map<Long, List<Long>> involved = new HashMap<>();
    java.util.Set<Long> all = new java.util.HashSet<>();
    for (Approval a : rows) {
      Kind k = kind(a.type());
      List<Long> ids = k == null || a.initiatedByStaff(r.staffId()) ? List.of() : k.handler().involvedCustomers(a);
      involved.put(a.id(), ids);
      all.addAll(ids);
    }
    java.util.Set<Long> ok = all.isEmpty() ? java.util.Set.of() : r.scope().visible(all);
    List<Approval> out = new ArrayList<>();
    for (Approval a : rows) if (ok.containsAll(involved.get(a.id()))) out.add(a);
    return out;
  }

  /**
   * 后台在事务外定位好单子之后、进事务之前核对数据范围（crm-scope-fix#1）：范围外的单和"没有这张单"一样 404（不让人分出"单号存在、只是不在我的范围"），
   * 被拦下时还没锁任何东西、没写任何东西。领取、批量领取、放弃、通过、驳回、撤回都走这里。
   */
  public void requireInScope(CustomerScope scope, long staffId, Located located) {
    if (located == null || !inScope(scope, staffId, located.approval, located.kind)) throw notFound();
  }

  /**
   * r 不为空时（员工操作），先用普通读判断他看不看得到，看不到 → 404，<b>不去锁业务单</b>（无权的人不能借这个接口反复锁业务单、和正常流程抢锁，🟡1）。
   * r 为空是系统 / 测试接口（挂起、解除挂起），不判。普通读之后权限点不会再变：调用方已经按全局顺序给操作人的角色、权限点加了共享锁
   */
  private Locked lock(long id, Reviewer r) {
    return lock(inTx(id), r);
  }

  /** 同上，单子已在事务外定位好（{@link #locate}）：这里不再普通读，第一句就是处理器锁业务单 */
  private Locked lock(Located located, Reviewer r) {
    if (located == null) throw notFound();
    Approval peek = located.approval;
    long id = peek.id();
    Kind k = located.kind;
    if (r != null && !visible(r, peek, k)) throw notFound();
    Object subject = k.handler().lockSubject(peek);
    Approval a = repo.lockForUpdate(id);
    return new Locked(a, k, subject);
  }

  private static BizException notFound() {
    return new BizException(404, "NOT_FOUND", "没有这张审批单");
  }

  /**
   * 管理员一个人就可以做所有事情（已定：Amos 12-23）：管理员（预置角色 sa 超管，{@link Reviewer#superAdmin}；测试管理员不能审批、不算）
   * 自己发起的单可以自己领取、通过、驳回。非管理员照旧拦"不能审自己发起的单"。各类型自己的分人规则（{@link ApprovalTypeHandler#reviewerBlocked}）由处理器自己对管理员放行。
   */
  static boolean adminAlone(Reviewer r) {
    return r.superAdmin();
  }

  /** 审计 after 里的"管理员单人完成"标记（{@link #ADMIN_ALONE_KEY}）：管理员审自己发起的单时加上 */
  public static final String ADMIN_ALONE_KEY = "adminAlone";
  public static final String ADMIN_ALONE_TEXT = "管理员单人完成（自己发起、自己审）";

  /** 同下，再加上类型自己的"管理员单人完成"说明（{@link ApprovalTypeHandler#adminAloneText}，crm-batch-b#7）；两种都有时合起来写 */
  private static Map<String, Object> after(Reviewer r, Locked l, String status) {
    Map<String, Object> base = after(r, l.a(), status);
    String typeText = l.k().handler().adminAloneText(r, l.a(), l.subject());
    if (typeText == null) return base;
    Object own = base.get(ADMIN_ALONE_KEY);
    return Map.of("status", status, ADMIN_ALONE_KEY, own == null ? typeText : own + "；" + typeText);
  }

  private static Map<String, Object> after(Reviewer r, Approval a, String status) {
    if (!(adminAlone(r) && a.initiatedByStaff(r.staffId()))) return Map.of("status", status);
    return Map.of("status", status, ADMIN_ALONE_KEY, ADMIN_ALONE_TEXT);
  }

  /** 这个人现在能不能动这张单：能 → null，不能 → 原因码（列表的"去审"、详情的提示、执行时都用这一个判断） */
  String blocker(Reviewer r, Approval a, Kind k, LocalDateTime now) {
    String why = commonBlocker(r, a, k);
    if (why != null) return why;
    String typeRule = k.handler().reviewerBlocked(r, a);
    if (typeRule != null) return typeRule;
    return claimedByOther(r, a, now);
  }

  /**
   * 同 {@link #blocker}，审批事务里（领取、通过、驳回，单子已锁）用：类型规则走 {@link ApprovalTypeHandler#reviewerBlockedLocked}，
   * 拿 lockSubject 锁住时读的数据，不普通读（规则 15，crm-rule15-legacy#1）。两条路分开写，不用一个方法里分支（静态检查按调用链走）
   */
  private String lockedBlocker(Reviewer r, Locked l, LocalDateTime now) {
    String why = commonBlocker(r, l.a(), l.k());
    if (why != null) return why;
    String typeRule = l.k().handler().reviewerBlockedLocked(r, l.a(), l.subject());
    if (typeRule != null) return typeRule;
    return claimedByOther(r, l.a(), now);
  }

  private String commonBlocker(Reviewer r, Approval a, Kind k) {
    if (Approval.WITHDRAWN.equals(a.status())) return "WITHDRAWN";
    if (a.finished()) return "FINISHED";
    if (Approval.SUSPENDED.equals(a.status())) return "SUSPENDED";
    if (!r.canReview(k.row().reviewPerm())) return "NO_PERMISSION";
    if (a.initiatedByStaff(r.staffId()) && !adminAlone(r)) return "SELF_INITIATED";
    if (selfCustomer(r, a, k)) return "SELF_CUSTOMER";
    return null;
  }

  private String claimedByOther(Reviewer r, Approval a, LocalDateTime now) {
    if (Approval.CLAIMED.equals(a.status()) && a.claimedBy() != null && a.claimedBy() != r.staffId() && !expired(a, now)) return "CLAIMED_BY_OTHER";
    return null;
  }

  /**
   * 审批人是不是这张单的客户本人（R-16-06）。通用判断在前、默认就拦：发起人是客户、客户号等于审批人档案关联的客户号；
   * 再加类型处理器报的涉及客户（必须实现，没有默认值：新类型忘了想就编译不过，PR #17 运维安全审查 🟡2）
   */
  private static boolean selfCustomer(Reviewer r, Approval a, Kind k) {
    Long me = r.linkedCustomerId();
    if (me == null) return false;
    if (Approval.BY_CUSTOMER.equals(a.initiatorType()) && me.equals(a.initiatorId())) return true;
    List<Long> involved = k.handler().involvedCustomers(a);
    return involved != null && involved.contains(me);
  }

  private static final java.util.Set<String> CENTER_CODES =
      java.util.Set.of("WITHDRAWN", "FINISHED", "SUSPENDED", "NO_PERMISSION", "SELF_INITIATED", "SELF_CUSTOMER", "CLAIMED_BY_OTHER");

  /** 同下，类型处理器自己的原因码（{@link ApprovalTypeHandler#reviewerBlocked}）回 409 + 处理器给的提示 */
  private static BizException refuse(String code, Approval a, Kind k) {
    if (CENTER_CODES.contains(code)) return refuse(code, a);
    return new BizException(409, code, k.handler().reviewerBlockedText(code));
  }

  private static BizException refuse(String code, Approval a) {
    return switch (code) {
      case "WITHDRAWN" -> new BizException(409, "WITHDRAWN", "单子已撤回");
      case "FINISHED" -> new BizException(409, "FINISHED", "这张单已经结束");
      case "SUSPENDED" -> new BizException(409, "SUSPENDED", "这张单已挂起：不能领取、不能通过，挂起原因全部解除后再审");
      case "NO_PERMISSION" -> new BizException(403, "NO_PERMISSION", "你现在不能审这种单（权限已变更）");
      case "SELF_INITIATED" -> new BizException(403, "SELF_INITIATED", "不能审自己发起的单");
      case "SELF_CUSTOMER" -> new BizException(403, "SELF_CUSTOMER", "不能审自己作为客户的单");
      case "CLAIMED_BY_OTHER" -> new BizException(409, "ALREADY_CLAIMED", a.claimedByName() + " 审核中", Map.<String, Object>of("by", a.claimedByName()));
      default -> new BizException(409, code, code);
    };
  }

  /**
   * 领取（R-16-02）：同一张单同时只有一个领取人。别人领了还没过期 → 409 ALREADY_CLAIMED"某某审核中"；别人领了已过期 → 先放回（系统、TIMEOUT）再领。
   * 已经是自己领着的：原样返回 false（不刷新领取时刻）；领到返回 true。
   */
  public boolean claim(Reviewer r, long id) {
    requireTx();
    return claim(r, inTx(id));
  }

  /** 领取，单子已在事务外定位（{@link #locate}，规则 15） */
  public boolean claim(Reviewer r, Located located) {
    requireTx();
    Locked l = lock(located, r);
    long id = l.a().id();
    Approval a = l.a();
    LocalDateTime now = now();
    String why = lockedBlocker(r, l, now);
    if (why != null) throw refuse(why, a, l.k());
    if (Approval.CLAIMED.equals(a.status()) && a.claimedBy() != null && a.claimedBy() == r.staffId() && !expired(a, now)) return false;
    if (Approval.CLAIMED.equals(a.status())) releaseOne(a, Actor.system(), null, WHY_TIMEOUT);
    if (!repo.claim(id, r.staffId(), r.name(), now)) throw stateChanged();
    audit.write(new Entry(Actor.staff(r.staffId(), r.name()), CATEGORY, OBJECT, String.valueOf(id), "领取", Map.of("status", a.status()),
        after(r, l, Approval.CLAIMED), null, r.ip(), null, false));
    return true;
  }

  /**
   * 批量领取（R-16-03、AC-16-52）的单号：去重、从小到大排；空的、带空单号的、超过 {@link #BATCH_MAX} 张的 400。不碰库。
   * <p><b>每张单单独一个事务</b>（PR #24 联合审查 🟡1）：调用方（后台的 {@code ApprovalAdminService.claimBatch}）按这里排好的顺序，
   * 每张单开一个事务、在里面锁操作人再调 {@link #claimOne}。以前整批在一个事务里逐张"锁业务单 → 锁审批单"，第二张单的业务单（客户行）
   * 排在第一张单的审批单之后，两个单号交错的批量领取会互相等客户行死锁（真并发用例 5 轮 5 次，AdminKycTest）。领不到的跳过，和以前一样。
   */
  public static List<Long> batchIds(List<Long> ids) {
    if (ids == null || ids.isEmpty()) throw new BizException(400, "IDS_REQUIRED", "请先勾选单子");
    // {"ids":[null]} 排序会抛空指针回 500（PR #17 运维安全审查 🟢6）
    if (ids.stream().anyMatch(java.util.Objects::isNull)) throw new BizException(400, "IDS_INVALID", "单号不能为空");
    List<Long> sorted = ids.stream().distinct().sorted().toList();
    if (sorted.size() > BATCH_MAX) throw new BizException(400, "TOO_MANY", "一次最多领取 " + BATCH_MAX + " 张", Map.<String, Object>of("max", BATCH_MAX));
    return sorted;
  }

  /** 批量领取里的一张（在调用方为这一张开的事务里调）：领到返回 OK，领不到返回原因码（跳过，不抛） */
  public String claimOne(Reviewer r, long id) {
    requireTx();
    try {
      claim(r, id);
      return "OK";
    } catch (BizException e) {
      return e.code();
    }
  }

  /** 批量领取里的一张，单子已在事务外定位（{@link #locate}，规则 15） */
  public String claimOne(Reviewer r, Located located) {
    requireTx();
    try {
      claim(r, located);
      return "OK";
    } catch (BizException e) {
      return e.code();
    }
  }

  /** 批量领取的结果：领到几张、跳过几张、每张的原因码（codes 和 sorted 一一对应） */
  public static Map<String, Object> batchResult(List<Long> sorted, List<String> codes) {
    int ok = 0;
    List<Map<String, Object>> items = new ArrayList<>();
    for (int i = 0; i < sorted.size(); i++) {
      if ("OK".equals(codes.get(i))) ok++;
      items.add(Map.<String, Object>of("id", sorted.get(i), "code", codes.get(i)));
    }
    return Map.<String, Object>of("claimed", ok, "skipped", sorted.size() - ok, "items", items);
  }

  /** 放弃领取（原型"放弃领取"）：只有自己领着的能放 */
  public void release(Reviewer r, long id) {
    requireTx();
    release(r, inTx(id));
  }

  /** 放弃领取，单子已在事务外定位（{@link #locate}，规则 15） */
  public void release(Reviewer r, Located located) {
    requireTx();
    Approval a = lock(located, r).a();
    if (!Approval.CLAIMED.equals(a.status()) || a.claimedBy() == null || a.claimedBy() != r.staffId()) {
      throw new BizException(409, "NOT_CLAIMED", "这张单不在你手上（可能已被释放）");
    }
    releaseOne(a, Actor.staff(r.staffId(), r.name()), r.ip(), expired(a, now()) ? WHY_TIMEOUT : WHY_MANUAL);
  }

  /** 把一张审核中的单放回待领取，记"释放"审计（调用方已锁住审批单） */
  private void releaseOne(Approval a, Actor actor, String ip, String why) {
    if (!repo.release(a.id(), a.claimedBy())) throw stateChanged();
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("status", Approval.PENDING);
    after.put("why", why);
    after.put("from", a.claimedByName());
    audit.write(new Entry(actor, CATEGORY, OBJECT, String.valueOf(a.id()), "释放", Map.of("status", Approval.CLAIMED), after, null, ip, null, false));
  }

  /**
   * 释放某位员工手上的单（R-14-08、R-14-09、说明书 16.7）：禁用员工时全部释放；改角色、改角色的权限点时，释放 stillCanReview（按类型的审核权限点）
   * 为 false 的。调用方已在同一个事务里锁住这位员工的员工行（员工行 → 审批单）。返回释放了几张
   */
  public int releaseClaimsOf(long staffId, Predicate<String> stillCanReview, Actor actor, String ip, String why) {
    return releaseClaimsOf(List.of(staffId), stillCanReview, actor, ip, why);
  }

  /**
   * 同上，一批员工（编辑角色时这个角色下的所有人）：一条加锁读按单号从小到大锁住他们手上所有的单，再逐张判断要不要释放。
   * 不要按员工逐个调上面那个：员工号顺序和单号顺序不一致，会和批量领取（按单号）死锁（PR #17 测试审查 🟡1）
   */
  public int releaseClaimsOf(java.util.Collection<Long> staffIds, Predicate<String> stillCanReview, Actor actor, String ip, String why) {
    requireTx();
    int n = 0;
    for (Approval a : repo.claimedByForUpdate(staffIds)) {
      TypeRow t = repo.type(a.type());
      if (t != null && stillCanReview.test(t.reviewPerm())) continue;
      releaseOne(a, actor, ip, why);
      n++;
    }
    return n;
  }

  /**
   * 定时释放（每分钟，R-16-02）：领取满 30 分钟的放回待领取，经办人"系统"（SJ-4）。每张单单独一个事务，条件更新（领取时刻 ≤ 现在 − 30 分钟），
   * 和"通过"同时发生时只有一边做成。只碰审批单（全局顺序里最靠后的一层之一，不会和别的路径等成一个圈）。返回放了几张
   */
  public int releaseExpired() {
    LocalDateTime now = now();
    int minutes = claimMinutes();
    LocalDateTime cutoff = now.minusMinutes(minutes);
    int n = 0;
    int failed = 0;
    for (long id : repo.expiredClaims(cutoff, 200)) {
      // 每张单单独 try：一张出错（死锁、库断了一下）不拖住这一轮别的单，下一轮再试（PR #17 运维安全审查 🟢2）
      Boolean done;
      try {
        done = tx.execute(st -> {
          Approval a = repo.peek(id);
          if (a == null || !repo.releaseIfExpired(id, cutoff)) return false;
          Map<String, Object> after = new LinkedHashMap<>();
          after.put("status", Approval.PENDING);
          after.put("why", WHY_TIMEOUT);
          after.put("from", a.claimedByName());
          audit.write(new Entry(Actor.system(), CATEGORY, OBJECT, String.valueOf(id), "释放", Map.of("status", Approval.CLAIMED), after, null, null, null, false));
          return true;
        });
      } catch (RuntimeException e) {
        log.warn("定时释放审批单 {} 出错，下一轮再试：{}", id, errorText(e));
        failed++;
        continue;
      }
      if (Boolean.TRUE.equals(done)) n++;
    }
    if (failed > 0) log.warn("这一轮定时释放有 {} 张出错", failed);
    if (n > 0) log.info("定时释放了 {} 张领取满 {} 分钟的审批单", n, minutes);
    return n;
  }

  /**
   * 日志里写的出错信息：异常类名 + 消息（截到 300 个字、去掉换行）。这里的异常来自数据库和事务（SQL 只带 ? 占位，不带参数值），
   * 定时释放不经手任何用户输入，所以消息里没有用户填的东西（PR #17 运维安全审查 🟢2）
   */
  public static String errorText(Throwable e) {
    String m = String.valueOf(e.getMessage()).replaceAll("[\\r\\n\\t]+", " ");
    if (m.length() > 300) m = m.substring(0, 300) + "…";
    return e.getClass().getName() + ": " + m;
  }

  // ------------------------------------------------------------------ 通过、驳回、撤回

  /** 通过 / 驳回前的共同检查：锁好、状态对、是自己领着的、没过期（过期 → 放回并抛 ClaimExpiredException） */
  private Locked forDecision(Reviewer r, Located located) {
    Locked l = lock(located, r);
    Approval a = l.a();
    LocalDateTime now = now();
    String why = lockedBlocker(r, l, now);
    if (why != null) throw refuse(why, a, l.k());
    // 待领取：已被释放（定时任务、领取人被禁用 / 改权限、自己放弃），或者根本没领过——都要重新领取（AC-16-54）
    if (Approval.PENDING.equals(a.status())) throw new ClaimExpiredException();
    if (a.claimedBy() == null || a.claimedBy() != r.staffId()) {
      // 别人领着、但已过期（blocker 放过了）：不是自己的单，照样不能审
      throw new BizException(409, "ALREADY_CLAIMED", a.claimedByName() + " 审核中", Map.<String, Object>of("by", String.valueOf(a.claimedByName())));
    }
    if (expired(a, now)) {
      releaseOne(a, Actor.system(), null, WHY_TIMEOUT);
      throw new ClaimExpiredException();
    }
    return l;
  }

  /**
   * 通过（R-16-05、R-16-08）：改状态 → 写审批步骤 → 交回原流程（类型处理器）。原流程这一刻的校验不过 → 整个事务回滚，单子留在审核中，
   * 409 HANDLER_REJECTED 带原因。
   * <p>夏令时结束那一小时（R-16-10、34 的 T-11）：处理器 {@link ApprovalTypeHandler#producesEffectiveTime()} 为 true 的类型，按 MT5 时钟
   * （{@link EffectiveTime#inDstEndHourNow()}）在这一小时里 → 409 {@link EffectiveTime#DST_END_HOUR}"夏令时切换中，请 09:00 后再批"，
   * 单子留在审核中、什么都不写（第 5 批派工前接上，Amos 2026-12-20 定 Q2 A）。处理器取生效时刻时 {@link EffectiveTime#forReview()} 再判一次，以那一次为准。
   * 驳回、撤回、领取照常。
   */
  public void approve(Reviewer r, long id) {
    approve(r, id, null);
  }

  /**
   * 通过，带审批人写的说明（第 5 批 B5-4，R-11-12）：处理器 {@link ApprovalTypeHandler#approveNoteRequired} 说要写而没写 → 409 {@code APPROVE_NOTE_REQUIRED}，
   * 什么都不改；写了的记进审批步骤和审计的原因。别的类型照旧（说明可空、写了也记）。
   */
  public void approve(Reviewer r, long id, String note) {
    requireTx();
    approve(r, inTx(id), note);
  }

  /** 通过，单子已在事务外定位（{@link #locate}，规则 15） */
  public void approve(Reviewer r, Located located, String note) {
    requireTx();
    Locked l = forDecision(r, located);
    Approval a = l.a();
    long id = a.id();
    if (located.dstEndHour) throw new BizException(409, EffectiveTime.DST_END_HOUR, EffectiveTime.DST_END_HOUR_TEXT);
    String why = note == null || note.isBlank() ? null : checkReason(note, REASON_MAX);
    String need = l.k().handler().approveNoteRequired(a, l.subject());
    if (need != null && why == null) {
      throw new BizException(409, "APPROVE_NOTE_REQUIRED", "有红色异常：" + need + "，请确认后写明说明再通过", Map.<String, Object>of("why", need));
    }
    LocalDateTime now = now();
    if (!repo.finish(id, Approval.APPROVED, r.staffId(), why, now)) throw stateChanged();
    repo.insertStep(id, r.staffId(), r.name(), Approval.APPROVED, why, now);
    try {
      l.k().handler().onApproved(a, r, l.subject());
    } catch (BizException e) {
      throw new BizException(409, "HANDLER_REJECTED", "不能通过：" + e.getMessage(), Map.<String, Object>of("why", e.code()));
    }
    audit.write(new Entry(Actor.staff(r.staffId(), r.name()), CATEGORY, OBJECT, String.valueOf(id), "通过", Map.of("status", Approval.CLAIMED),
        after(r, l, Approval.APPROVED), null, r.ip(), why, false));
    java.math.BigDecimal amount = l.k().handler().approvedAmount(a, l.subject());
    ApprovalFinished f = finished(l.k(), a, Approval.APPROVED, r.staffId(), null);
    events.publishEvent(amount == null ? f : new ApprovalFinished(f.approvalId(), f.no(), f.type(), f.typeNameZh(), f.typeNameEn(), f.typeNotifies(), f.result(),
        f.initiatorType(), f.initiatorId(), f.reviewerId(), f.reason(), amount.abs(), r.name()));
  }

  /** 这种类型现在"通过"是不是灰（R-16-10）：会产生生效时刻、而且按 MT5 时钟正在夏令时结束那一小时里 */
  private boolean dstLocked(Kind k) {
    return k.handler().producesEffectiveTime() && effectiveTime.inDstEndHourNow();
  }

  /** 驳回（R-16-05）：原因必填（调用方已校验字符；这里再判空和长度） */
  public void reject(Reviewer r, long id, String reason) {
    reject(r, id, reason, a -> {});
  }

  /**
   * 驳回，带一步"锁好之后、交回原流程之前"的调用方动作（KYC 驳回写逐项原因 kyc_reject_item，处理器 onRejected 再读它）。
   * 业务单、审批单由这里按 业务单 → 审批单 锁一次、核对完状态才调 afterLocked；调用方自己不要先去锁业务单或审批单
   * （以前 KYC 驳回接口先自己锁 客户行 → 认证单 → 审批单，再进这里又锁一遍，层序上是"审批单 → 客户行"，锁顺序机器检查初跑查出，Amos 2026-12-12 定改）。
   */
  public void reject(Reviewer r, long id, String reason, java.util.function.Consumer<Approval> afterLocked) {
    requireTx();
    checkReason(reason, REASON_MAX);
    reject(r, inTx(id), reason, afterLocked);
  }

  /** 驳回，单子已在事务外定位（{@link #locate}，规则 15） */
  public void reject(Reviewer r, Located located, String reason, java.util.function.Consumer<Approval> afterLocked) {
    requireTx();
    String why = checkReason(reason, REASON_MAX);
    Locked l = forDecision(r, located);
    Approval a = l.a();
    long id = a.id();
    afterLocked.accept(a);
    LocalDateTime now = now();
    if (!repo.finish(id, Approval.REJECTED, r.staffId(), why, now)) throw stateChanged();
    repo.insertStep(id, r.staffId(), r.name(), Approval.REJECTED, why, now);
    l.k().handler().onRejected(a, r, why, l.subject());
    audit.write(new Entry(Actor.staff(r.staffId(), r.name()), CATEGORY, OBJECT, String.valueOf(id), "驳回", Map.of("status", Approval.CLAIMED),
        after(r, l, Approval.REJECTED), null, r.ip(), why, false));
    events.publishEvent(finished(l.k(), a, Approval.REJECTED, r.staffId(), why));
  }

  static String checkReason(String reason, int max) {
    if (reason == null || reason.isBlank()) throw new BizException(400, "REASON_REQUIRED", "驳回原因必填");
    String r = reason.strip();
    if (r.codePointCount(0, r.length()) > max) throw new BizException(400, "REASON_TOO_LONG", "原因最多 " + max + " 个字", Map.<String, Object>of("max", max));
    return r;
  }

  /**
   * 撤回（R-16-07）：只有发起人（员工发起的单）；默认只在待领取时能撤，各类型的例外由处理器声明（出金在审核中、已挂起也能撤）。
   * 已挂起时撤回，挂着的原因一并解除。审核人的按钮随即失效，再点提示"单子已撤回"
   */
  public void withdraw(Reviewer r, long id) {
    requireTx();
    withdraw(r, inTx(id));
  }

  /** 撤回，单子已在事务外定位（{@link #locate}，规则 15） */
  public void withdraw(Reviewer r, Located located) {
    requireTx();
    if (located == null) throw notFound();
    Approval peek = located.approval;
    Kind pk = located.kind;
    // 先判看不看得到（看不到 → 404，和详情一致），再判是不是发起人（看得到、不是发起人 → 403），都在锁业务单之前（🟡1）
    if (pk == null || !visible(r, peek, pk)) throw notFound();
    if (!peek.initiatedByStaff(r.staffId())) throw new BizException(403, "NOT_INITIATOR", "只有发起人能撤回");
    doWithdraw(lock(located, r), Actor.staff(r.staffId(), r.name()), r.name(), r.ip(), false);
  }

  /**
   * 客户撤回自己发起的单（门户；第 2 批改杠杆 AC-15-53、15.7"还没人领取 → 能撤回；已领取 → 不能"）。按类型 + 关联对象找单
   * （门户不给审批单号）；不是这位客户发起的、没有这张单一律 404。能不能撤和员工撤回同一套判断（处理器的 {@link ApprovalTypeHandler#withdrawableIn}，
   * 默认只有待领取；领取已过期的先放回再判）。锁顺序同 {@link #withdraw}：处理器先锁业务单，再锁审批单。要在调用方的事务里调。
   */
  public void withdrawByCustomer(String type, String refId, long customerId, Actor actor, String ip) {
    requireTx();
    withdrawByCustomer(byCustomer(type, refId, customerId), actor, ip);
  }

  /**
   * 客户撤回，单子已在事务外定位（{@link #locateByCustomer}，规则 15："RR 快照早于加锁"第 7 次，事务里第一句就是处理器锁业务单）。
   * 生产代码一律先 locateByCustomer、再开事务调这里；上面按类型 + 关联对象在事务里找的写法只留给测试。
   */
  public void withdrawByCustomer(Located located, Actor actor, String ip) {
    requireTx();
    doWithdraw(lock(located, null), actor, actor.name(), ip, true);
  }

  /**
   * 系统撤回（crm-sync-baseline#3，#234 复审 🟡1）：业务对象已经由调用方在本事务里作废（例如 MT5 新基线作废 / 取消），审批单不该留成待办。
   * 只给声明了 {@link ApprovalTypeHandler#systemWithdrawable} 的类型用（没有业务单要锁、作废由调用方写好）：<b>不调处理器</b>
   * （不 lockSubject、不 onWithdrawn——业务单已由调用方处理；也让锁顺序检查不把别的类型处理器的锁算进来）。单子在待领取 / 审核中 / 已挂起都直接撤回
   * （不看发起人、不看 withdrawableIn），领取人随即失效、挂起原因一并解除；审计"撤回"记系统名下、原因写 why；发起人照常收到结果通知。
   * 单子已经结束（别人刚通过 / 驳回 / 撤回）回 false、什么都不改。要在事务外定位（{@link #locateOpenByRef}），在调用方事务里调。
   */
  public boolean withdrawBySystem(Located located, String why) {
    requireTx();
    if (located == null) return false;
    if (!located.kind.handler().systemWithdrawable()) {
      throw new IllegalStateException("类型 " + located.approval.type() + " 没有声明可以系统撤回");
    }
    Approval a = repo.lockForUpdate(located.approval.id());
    if (a == null || a.finished()) return false;
    LocalDateTime now = now();
    if (Approval.SUSPENDED.equals(a.status())) {
      for (Suspend s : repo.activeSuspendsForUpdate(a.id())) repo.removeSuspend(s.id(), Actor.system().name(), now);
    }
    if (!repo.withdraw(a.id(), a.status(), now)) return false;
    audit.write(new Entry(Actor.system(), CATEGORY, OBJECT, String.valueOf(a.id()), "撤回", Map.of("status", a.status()),
        Map.of("status", Approval.WITHDRAWN), null, null, why, false));
    events.publishEvent(finished(located.kind, a, Approval.WITHDRAWN, null, why));
    return true;
  }

  /** 撤回的共同部分（锁好之后）：状态判断、解除挂起、改状态、交回处理器、审计、结果事件。byCustomer：回应里不带领取的员工名（不给客户看员工姓名） */
  private void doWithdraw(Locked l, Actor actor, String byName, String ip, boolean byCustomer) {
    long id = l.a().id();
    Approval a = l.a();
    if (Approval.WITHDRAWN.equals(a.status())) throw refuse("WITHDRAWN", a);
    if (a.finished()) throw refuse("FINISHED", a);
    // 领取已过期、定时任务还没放回的单，界面上显示的是待领取：先放回再按待领取判断（和列表、详情一致）
    if (expired(a, now())) {
      releaseOne(a, Actor.system(), null, WHY_TIMEOUT);
      a = repo.lockForUpdate(id);
    }
    if (!l.k().handler().withdrawableIn(a.status())) {
      if (byCustomer) throw new BizException(409, "NOT_WITHDRAWABLE", Approval.CLAIMED.equals(a.status()) ? "客服已在处理，不能撤回" : "现在不能撤回");
      throw new BizException(409, "NOT_WITHDRAWABLE", Approval.CLAIMED.equals(a.status()) ? a.claimedByName() + " 已领取，不能撤回" : "现在不能撤回",
          a.claimedByName() == null ? Map.of() : Map.<String, Object>of("by", a.claimedByName()));
    }
    LocalDateTime now = now();
    if (Approval.SUSPENDED.equals(a.status())) {
      for (Suspend s : repo.activeSuspendsForUpdate(id)) repo.removeSuspend(s.id(), byName, now);
    }
    if (!repo.withdraw(id, a.status(), now)) throw stateChanged();
    l.k().handler().onWithdrawn(a, l.subject());
    audit.write(new Entry(actor, CATEGORY, OBJECT, String.valueOf(id), "撤回", Map.of("status", a.status()),
        Map.of("status", Approval.WITHDRAWN), null, ip, null, false));
    events.publishEvent(finished(l.k(), a, Approval.WITHDRAWN, null, null));
  }

  // ------------------------------------------------------------------ 挂起（R-16-09；第 1 批只有测试接口调，第 4 批风控、入金冲正接上）

  /** 加一个挂起原因：待领取 / 审核中 / 已挂起 → 已挂起，领取人被释放。返回挂起原因的编号 */
  public long suspend(long id, String reason, Actor actor, String ip) {
    requireTx();
    String why = checkSuspendReason(reason);
    Approval a = lock(id, null).a();
    return suspendLocked(a, why, actor, ip);
  }

  /** 挂起，单子已在事务外定位（{@link #locate}，规则 15） */
  public long suspend(Located located, String reason, Actor actor, String ip) {
    requireTx();
    String why = checkSuspendReason(reason);
    Approval a = lock(located, null).a();
    return suspendLocked(a, why, actor, ip);
  }

  /**
   * B4-6：给出金审批单加一个带代码的挂起原因（风控 / 冲正 / 欠款）。调用方已锁钱包、出金单；这里锁审批单 → 原因行。
   * 已有同代码未撤原因时返回 false，不重复插。
   */
  public boolean addSuspendForWithdrawal(long withdrawalId, String code, String reason, Actor actor) {
    return addSuspendCoded("WITHDRAW", String.valueOf(withdrawalId), code, reason, actor);
  }

  /**
   * 给某种业务单的审批单加一个带代码的挂起原因（B4-6 出金那一套推广到别的类型；第 5 批 B5-8 提佣 CWD 的"风控冻结佣金"用）。
   * 调用方已按全局锁顺序锁好排在审批单之前的行；这里锁审批单 → 原因行。没有审批单、已撤回 / 已结束、已有同代码未撤原因时返回 false。
   */
  public boolean addSuspendCoded(String type, String refId, String code, String reason, Actor actor) {
    return addSuspendCodedAll(type, List.of(refId), code, reason, actor, false) == 1;
  }

  /** 一批出金单的审批单各加一个带代码的挂起原因（按客户挂起：风控、冲正、恢复后差异）；两段式见 {@link #addSuspendCodedAll}。返回加了几张 */
  public int addSuspendForWithdrawals(List<Long> withdrawalIds, String code, String reason, Actor actor) {
    return addSuspendCodedAll("WITHDRAW", withdrawalIds.stream().map(String::valueOf).toList(), code, reason, actor, true);
  }

  /**
   * 一批业务单的审批单各加一个带代码的挂起原因。<b>两段式</b>（rule15-fix，规则 15 #21）：先按传进来的顺序锁完所有审批单（审批单层），
   * 再逐张加锁读还挂着的原因（挂起原因层）、插原因。以前逐张"锁审批单 → 普通读原因"：第一张的普通读定下快照，之后锁的审批单、出金上的原因读的都是旧状态；
   * 改成逐张加锁读又会"锁过原因行再锁下一张审批单"，违反全局锁顺序。没有审批单、已撤回 / 已结束、已有同代码未撤原因的跳过；
   * {@code skipChanged} 为真时，某一张状态已变（FINISHED / WITHDRAWN / STATE_CHANGED）只跳过这一张（按客户挂起的老行为），否则照抛。
   */
  public int addSuspendCodedAll(String type, List<String> refIds, String code, String reason, Actor actor, boolean skipChanged) {
    requireTx();
    List<Approval> locked = new ArrayList<>();
    for (String refId : refIds) {
      Approval a = repo.lockForUpdate(type, refId);
      if (a != null) locked.add(a);
    }
    // 第二段按审批单号从小到大（各事务插原因的位置都往同一个方向走，见 addSuspendLocked）
    locked.sort(java.util.Comparator.comparingLong(Approval::id));
    int n = 0;
    for (Approval a : locked) {
      try {
        if (addSuspendLocked(a, code, reason, actor)) n++;
      } catch (BizException e) {
        if (!skipChanged || !List.of("FINISHED", "WITHDRAWN", "STATE_CHANGED").contains(e.code())) throw e;
      }
    }
    return n;
  }

  /**
   * 审批单已锁：<b>先插</b>这条原因，再加锁读还挂着的原因；已有同代码的（不是刚插的这条）就删掉刚插的、返回 false。
   * 不能"先加锁读、没有再插"（#177 审查 🔴2，SQL 实测）：没有原因的审批单，加锁读锁的是索引上的间隙，两张相邻审批单（不同客户、互不排队）
   * 各自锁了同一个间隙再往里插，互相等对方的间隙锁 → 死锁。先插再读：插入只和别人的间隙锁冲突，自己插之前不持有任何间隙锁，等的一方不会反过来挡住对方。
   * 同一张审批单的原因只在锁住审批单时改（加、撤都先锁审批单），所以"插了再判重"不会和别人的插入交错。
   */
  private boolean addSuspendLocked(Approval a, String code, String reason, Actor actor) {
    if (Approval.WITHDRAWN.equals(a.status()) || a.finished()) return false;
    LocalDateTime now = now();
    long sid = repo.insertSuspend(a.id(), reason, code, actor.name(), now);
    List<Suspend> active = repo.activeSuspendsForUpdate(a.id());
    if (active.stream().anyMatch(x -> x.id() != sid && code.equals(x.code()))) {
      repo.deleteSuspend(sid);
      return false;
    }
    if (Approval.CLAIMED.equals(a.status())) releaseOne(a, actor, null, WHY_SUSPENDED);
    if (!Approval.SUSPENDED.equals(a.status()) && !repo.setSuspended(a.id())) throw stateChanged();
    audit.write(new Entry(actor, CATEGORY, OBJECT, String.valueOf(a.id()), "挂起", Map.of("status", a.status()),
        Map.of("status", Approval.SUSPENDED, "code", code), null, null, reason, false));
    return true;
  }

  /** B4-6：撤一个带代码的审批阶段挂起原因；撤完没有别的原因才回待领取。 */
  public boolean removeSuspendForWithdrawal(long withdrawalId, String code, Actor actor) {
    return removeSuspendCoded("WITHDRAW", String.valueOf(withdrawalId), code, actor);
  }

  /** 撤一个带代码的审批阶段挂起原因（{@link #addSuspendCoded} 的反向）；撤完没有别的原因才回待领取（要重新领取，R-17-05）。 */
  public boolean removeSuspendCoded(String type, String refId, String code, Actor actor) {
    return removeSuspendCodedAll(type, List.of(refId), code, actor) == 1;
  }

  /** 一批出金单的审批单各撤一个带代码的挂起原因；两段式见 {@link #addSuspendCodedAll}。返回撤了几张 */
  public int removeSuspendForWithdrawals(List<Long> withdrawalIds, String code, Actor actor) {
    return removeSuspendCodedAll("WITHDRAW", withdrawalIds.stream().map(String::valueOf).toList(), code, actor);
  }

  /** 一批业务单的审批单各撤一个带代码的挂起原因。两段式（同 {@link #addSuspendCodedAll}）：先锁完所有审批单，再逐张加锁读原因、撤 */
  public int removeSuspendCodedAll(String type, List<String> refIds, String code, Actor actor) {
    requireTx();
    List<Approval> locked = new ArrayList<>();
    for (String refId : refIds) {
      Approval a = repo.lockForUpdate(type, refId);
      if (a != null) locked.add(a);
    }
    int n = 0;
    for (Approval a : locked) {
      if (removeSuspendLocked(a, code, actor)) n++;
    }
    return n;
  }

  /** 审批单已锁：加锁读还挂着的原因 → 撤同代码的那条；撤完没有别的原因才回待领取（要重新领取，R-17-05） */
  private boolean removeSuspendLocked(Approval a, String code, Actor actor) {
    List<Suspend> active = repo.activeSuspendsForUpdate(a.id());
    Suspend s = active.stream().filter(x -> code.equals(x.code())).findFirst().orElse(null);
    if (s == null) return false;
    LocalDateTime now = now();
    if (!repo.removeSuspend(s.id(), actor.name(), now)) throw stateChanged();
    int left = active.size() - 1;
    if (left == 0 && Approval.SUSPENDED.equals(a.status()) && !repo.unsuspend(a.id())) throw stateChanged();
    audit.write(new Entry(actor, CATEGORY, OBJECT, String.valueOf(a.id()), "解除挂起", Map.of("status", a.status()),
        Map.of("status", left == 0 ? Approval.PENDING : a.status(), "code", code, "left", left), null, null, s.reason(), false));
    return true;
  }

  /** B4-6：一张出金单审批阶段还挂着的代码（不带员工手工挂起的 null）。 */
  public List<String> activeCodesForWithdrawal(long withdrawalId) {
    return repo.activeCodes("WITHDRAW", String.valueOf(withdrawalId));
  }

  private long suspendLocked(Approval a, String why, Actor actor, String ip) {
    long id = a.id();
    if (Approval.WITHDRAWN.equals(a.status())) throw refuse("WITHDRAWN", a);
    if (a.finished()) throw refuse("FINISHED", a);
    LocalDateTime now = now();
    if (Approval.CLAIMED.equals(a.status())) releaseOne(a, actor, ip, WHY_SUSPENDED);
    long sid = repo.insertSuspend(id, why, actor.name(), now);
    // 先插、再锁原因行（同 addSuspendLocked，#177 审查 🔴2：先加锁读再插，两张相邻的空审批单会在同一个间隙上互等死锁）
    repo.activeSuspendsForUpdate(id);
    if (!repo.setSuspended(id)) throw stateChanged();
    audit.write(new Entry(actor, CATEGORY, OBJECT, String.valueOf(id), "挂起", Map.of("status", a.status()), Map.of("status", Approval.SUSPENDED, "suspendId", sid),
        null, ip, why, false));
    return sid;
  }

  private static String checkSuspendReason(String reason) {
    if (reason == null || reason.isBlank()) throw new BizException(400, "REASON_REQUIRED", "挂起原因必填");
    String r = reason.strip();
    if (r.codePointCount(0, r.length()) > SUSPEND_REASON_MAX) {
      throw new BizException(400, "REASON_TOO_LONG", "原因最多 " + SUSPEND_REASON_MAX + " 个字", Map.<String, Object>of("max", SUSPEND_REASON_MAX));
    }
    return r;
  }

  /** 解除一个挂起原因；全部解除后回到待领取（要重新领取，R-16-09、R-17-05）。返回还挂着几个 */
  public int unsuspend(long id, long suspendId, Actor actor, String ip) {
    requireTx();
    return unsuspend(inTx(id), suspendId, actor, ip);
  }

  /** 解除挂起，单子已在事务外定位（{@link #locate}，规则 15） */
  public int unsuspend(Located located, long suspendId, Actor actor, String ip) {
    requireTx();
    Approval a = lock(located, null).a();
    long id = a.id();
    List<Suspend> active = repo.activeSuspendsForUpdate(id);
    Suspend s = active.stream().filter(x -> x.id() == suspendId).findFirst().orElse(null);
    if (s == null) throw new BizException(404, "SUSPEND_NOT_FOUND", "没有这个挂起原因，或已经解除");
    LocalDateTime now = now();
    if (!repo.removeSuspend(suspendId, actor.name(), now)) throw stateChanged();
    int left = active.size() - 1;
    if (left == 0 && Approval.SUSPENDED.equals(a.status()) && !repo.unsuspend(id)) throw stateChanged();
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("status", left == 0 ? Approval.PENDING : a.status());
    after.put("suspendId", suspendId);
    after.put("left", left);
    audit.write(new Entry(actor, CATEGORY, OBJECT, String.valueOf(id), "解除挂起", Map.of("status", a.status()), after, null, ip, s.reason(), false));
    return left;
  }

  private static BizException stateChanged() {
    return new BizException(409, "STATE_CHANGED", "这张单刚被别人改过，请刷新");
  }

  // ------------------------------------------------------------------ 查询

  static String wall(LocalDateTime utc) {
    return utc == null ? null : ServerTime.toWall(utc.toInstant(ZoneOffset.UTC)).format(SECOND);
  }

  /** 截止：NORMAL / ORANGE / RED，剩余秒数（负数 = 已超时多久），截止时刻（服务器时间）。已结束的没有 */
  Map<String, Object> due(Approval a, LocalDateTime now) {
    if (a.finished()) return null;
    Duration left = Duration.between(now, a.deadlineAt());
    String state = now.isAfter(a.deadlineAt()) ? "RED" : left.compareTo(ORANGE_WITHIN) < 0 ? "ORANGE" : "NORMAL";
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("state", state);
    m.put("seconds", Math.floorDiv(left.toMillis(), 1000L));
    m.put("deadline", wall(a.deadlineAt()));
    return m;
  }

  private Map<String, Object> row(Reviewer r, Approval a, Kind k, LocalDateTime now) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("id", a.id());
    m.put("no", a.no());
    m.put("type", a.type());
    m.put("typeName", Map.of("zh", k.row().nameZh(), "en", k.row().nameEn()));
    m.put("summary", app.crm.common.text.WalletMask.mask(a.summary())); // 摘要里带着员工写的原因（调账等）：LB-11 打码（crm-scope-fix#2）
    m.put("initiatorType", a.initiatorType());
    m.put("initiatorName", a.initiatorName());
    m.put("createdAt", wall(a.createdAt()));
    // 已过期没人提交的单在定时任务放回之前，按"待领取"显示（和提交时的判断一致）
    boolean stale = expired(a, now);
    m.put("status", stale ? Approval.PENDING : a.status());
    m.put("claimedByName", stale ? null : a.claimedByName());
    m.put("claimedByMe", !stale && a.claimedBy() != null && a.claimedBy() == r.staffId() && Approval.CLAIMED.equals(a.status()));
    m.put("due", due(a, now));
    m.put("finishedAt", wall(a.finishedAt()));
    String why = blocker(r, a, k, now);
    m.put("canAct", why == null);
    if (why != null) m.put("why", why);
    return m;
  }

  /** 列表（R-16-01）：tab = mine 我的待办（待领取 + 自己领取的）/ all 全部（含已结束的） */
  public Map<String, Object> list(Reviewer r, boolean mine) {
    return list(r, mine, (app.crm.common.web.DayRange) null);
  }

  /**
   * 同上，按提交时间段筛（第 6 批 B6-9 LB-2、AC-35-06 L4；"前端显式发"：range 是 null 就不按时间筛，审批中心页面总是发、默认近 30 天）；
   * 按时间段查时另回实际起止 {@code from} / {@code to}（服务器日）。
   * "我的待办"选"全部"是真的不限时间（#125 审查 🟡1：待办不能因为早于 12 个月就永远看不到；和通知中心同一个 {@code ofAllowingAll}），
   * 这时 {@code from} 是 null、没有被挡掉的单；"全部"标签的"全部"仍是最近 12 个月（LB-2）。
   */
  public Map<String, Object> list(Reviewer r, boolean mine, String span, String from, String to) {
    boolean allMine = mine && app.crm.common.web.DayRange.ALL.equals(span == null ? null : span.strip())
        && (from == null || from.isBlank()) && (to == null || to.isBlank());
    return list(r, mine, allMine ? app.crm.common.web.DayRange.ofAllowingAll(span, null, null, clock)
        : app.crm.common.web.DayRange.ofOptional(span, from, to, clock));
  }

  private Map<String, Object> list(Reviewer r, boolean mine, app.crm.common.web.DayRange range) {
    Map<String, TypeRow> types = reviewable(r);
    LocalDateTime now = now();
    List<Map<String, Object>> rows = new ArrayList<>();
    for (Approval a : scopedList(r, types.keySet(), mine ? r.staffId() : null, range)) {
      Kind k = kind(a.type());
      if (k != null) rows.add(row(r, a, k, now));
    }
    List<Map<String, Object>> typeList = types.values().stream()
        .map(t -> Map.<String, Object>of("type", t.type(), "zh", t.nameZh(), "en", t.nameEn())).toList();
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("rows", rows);
    out.put("types", typeList);
    out.put("limit", LIST_MAX);
    out.put("claimMinutes", claimMinutes());
    out.put("canCreateTest", !production && kind("TEST") != null && r.has(Reviewer.VIEW_PERM));
    // 这份列表按哪一刻算的剩余时间、橙红（服务器时间）：页面不自动刷新，写"截至 HH:MM"（PR #17 测试审查 🟢4）
    out.put("now", wall(now));
    if (range != null) {
      out.put("from", range.from() == null ? null : range.from().toString());
      out.put("to", range.to().toString());
      // "我的待办"被时间段挡掉的单数（页面顶部提示"另有 N 条待办早于所选时间段"，可一键看全部）
      // 不限时间（"我的待办"选"全部"）时没有被挡掉的，不用查
      if (mine) out.put("olderMine", range.from() == null ? 0L
          : r.scope().seesAll() ? repo.mineBefore(types.keySet(), r.staffId(), range.startUtc())
          : scoped(r, repo.mineBeforeRows(types.keySet(), r.staffId(), range.startUtc())).size());
    }
    return out;
  }

  /**
   * 列表的单（最多 {@link #LIST_MAX} 张）：全部范围一条查询；按范围看的人一页一页取、过滤掉范围外的，直到凑满或取完
   * （不能先取 500 张再过滤：范围内的单会被范围外的挤掉）
   */
  private List<Approval> scopedList(Reviewer r, java.util.Set<String> types, Long mineOf, app.crm.common.web.DayRange range) {
    if (r.scope().seesAll()) return repo.list(types, mineOf, LIST_MAX, range);
    List<Approval> out = new ArrayList<>();
    for (int offset = 0;; offset += LIST_MAX) {
      List<Approval> page = repo.list(types, mineOf, LIST_MAX, range, offset);
      for (Approval a : scoped(r, page)) {
        if (out.size() >= LIST_MAX) return out;
        out.add(a);
      }
      if (page.size() < LIST_MAX) return out;
    }
  }

  /** 角标、首页待办：能领的单数（待领取、能审的类型、不是自己发起的；按数据范围） */
  public long badge(Reviewer r) {
    if (!r.scope().seesAll()) return scoped(r, repo.claimableRows(reviewable(r).keySet(), r.staffId())).size();
    return repo.claimableCount(reviewable(r).keySet(), r.staffId());
  }

  /** 一种审批类型能领的张数（界面改版 PR2 看板"待审批分布"） */
  public record TypeCount(String type, String zh, String en, long n) {}

  /** 按类型数 {@link #badge} 那批单（同一批：各类型加起来 = badge）；张数 0 的类型不列 */
  public List<TypeCount> claimableByType(Reviewer r) {
    Map<String, TypeRow> types = reviewable(r);
    Map<String, Long> n = new LinkedHashMap<>();
    if (!r.scope().seesAll()) {
      for (Approval a : scoped(r, repo.claimableRows(types.keySet(), r.staffId()))) n.merge(a.type(), 1L, Long::sum);
    } else {
      n.putAll(repo.claimableCountByType(types.keySet(), r.staffId()));
    }
    List<TypeCount> out = new ArrayList<>();
    for (Map.Entry<String, Long> e : n.entrySet()) {
      TypeRow t = types.get(e.getKey());
      if (t != null && e.getValue() > 0) out.add(new TypeCount(t.type(), t.nameZh(), t.nameEn(), e.getValue()));
    }
    out.sort(java.util.Comparator.comparingLong(TypeCount::n).reversed().thenComparing(TypeCount::type));
    return out;
  }

  /** 首页待办的审批那一条（第 1 批 D4-b）：能领的单数（和 {@link #badge} 同一批单）、其中最早的截止时刻（UTC，没有可领的单时是 null） */
  public record ClaimableSummary(long count, LocalDateTime earliestDeadlineUtc) {}

  public ClaimableSummary claimableSummary(Reviewer r) {
    if (!r.scope().seesAll()) {
      List<Approval> rows = scoped(r, repo.claimableRows(reviewable(r).keySet(), r.staffId()));
      return new ClaimableSummary(rows.size(), rows.stream().map(Approval::deadlineAt).min(java.util.Comparator.naturalOrder()).orElse(null));
    }
    var c = repo.claimable(reviewable(r).keySet(), r.staffId());
    return new ClaimableSummary(c.count(), c.earliestDeadline());
  }

  /** "我的待办"标签上的数（产品审查 PR #17 🟡6）：能领的 + 我领取着的（菜单角标、首页待办仍只数能领的） */
  public long mineCount(Reviewer r) {
    var types = reviewable(r).keySet();
    if (!r.scope().seesAll()) return badge(r) + scoped(r, repo.claimedByRows(types, r.staffId())).size();
    return repo.claimableCount(types, r.staffId()) + repo.claimedByCount(types, r.staffId());
  }

  /** 详情：一行 + 审批记录 + 还挂着的原因 + 能点哪些按钮。看不到这种类型、又不是发起人 → 404（不说有没有这张单） */
  public Map<String, Object> detail(Reviewer r, long id) {
    Approval a = repo.peek(id);
    if (a == null) throw notFound();
    Kind k = kind(a.type());
    if (k == null || !visible(r, a, k) || !inScope(r.scope(), r.staffId(), a, k)) throw notFound();
    LocalDateTime now = now();
    Map<String, Object> m = row(r, a, k, now);
    m.put("refId", a.refId());
    m.put("resultReason", app.crm.common.text.WalletMask.mask(a.resultReason())); // LB-11（crm-scope-fix#2）
    m.put("canWithdraw", a.initiatedByStaff(r.staffId()) && !a.finished() && k.handler().withdrawableIn(expired(a, now) ? Approval.PENDING : a.status()));
    m.put("suspends", repo.activeSuspends(id).stream().map(s -> Map.<String, Object>of("id", s.id(), "reason", app.crm.common.text.WalletMask.mask(s.reason()), "at", wall(s.addedAt()), "by", s.addedBy()))
        .toList());
    List<Map<String, Object>> hist = new ArrayList<>();
    for (ApprovalRepo.History h : repo.history(id)) {
      Map<String, Object> x = new LinkedHashMap<>();
      x.put("at", wall(h.at()));
      x.put("actor", h.actorName());
      x.put("actorType", h.actorType());
      x.put("action", h.action());
      // 驳回原因、新建时记下的摘要（带员工写的原因）：LB-11 打码（crm-scope-fix#2）
      if (h.reason() != null) x.put("reason", app.crm.common.text.WalletMask.mask(h.reason()));
      x.put("after", app.crm.common.text.WalletMask.mask(h.afterJson()));
      hist.add(x);
    }
    m.put("history", hist);
    m.put("claimMinutes", claimMinutes());
    if (a.claimedAt() != null && Boolean.TRUE.equals(m.get("claimedByMe"))) m.put("claimUntil", wall(a.claimedAt().plusMinutes(claimMinutes())));
    m.put("isTest", k.row().testOnly());
    // R-16-10：会产生生效时刻的类型在夏令时结束那一小时"通过"变灰（后端 approve 同样拒）
    m.put("dstLocked", dstLocked(k));
    return m;
  }
}
