package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.ApprovalDecisions;
import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalCenter;
import app.crm.approval.api.ClaimExpiredException;
import app.crm.approval.api.Reviewer;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.error.BizException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * 审批中心的后台接口背后的事务（第 1 批 D2）：先按全局锁顺序锁住操作人——角色行（共享）→ 角色权限点（共享）→ 员工行（共享）——
 * 在锁内核对他在职、角色没变、这一刻的权限点，再交给 {@link ApprovalCenter}（接着锁业务单 → 审批单）。
 * 这样"编辑角色去掉权限点 / 改员工角色 / 禁用员工"和"领取 / 审批"串行：前者先做完，后者看到的是新权限；后者先做完，前者在同一个事务里把他手上的单释放掉。
 * 写进审计的文字（驳回原因、测试单的"审什么"、挂起原因）在这里按员工名同一套规则查字符（控制字符、方向控制符、看不见的字），驳回原因可以换行。
 * 别的模块的后台接口（KYC 驳回）经 {@link ApprovalDecisions} 走同一条路径（PR #24 联合审查 🟡3）。
 */
@Service
public class ApprovalAdminService implements ApprovalDecisions {
  /** "通过"的事务超时（秒）：技术方案 10.5 第 4 条"事务超时设 30 秒"（B145）；和 {@code EffectiveTime.MAX_HOLD} 同一个数 */
  public static final int APPROVE_TX_TIMEOUT_SECONDS = 30;

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ApprovalAdminService.class);
  /** 批量领取里某一张碰上数据库忙（等锁超时、死锁、查询超时）时的原因码：这一张没领，可以再试 */
  public static final String BUSY = "BUSY";
  private final StaffAuthRepo repo;
  private final ApprovalCenter center;
  private final TransactionTemplate tx;

  ApprovalAdminService(StaffAuthRepo repo, ApprovalCenter center, PlatformTransactionManager txm) {
    this.repo = repo;
    this.center = center;
    this.tx = new TransactionTemplate(txm);
  }

  /** 角色的权限点能不能审某种类型（审核权限点 + SP-01；超管全部能审）：释放手上的单时按它判断 */
  static Predicate<String> canReview(boolean superAdmin, java.util.Collection<String> perms) {
    Set<String> p = Set.copyOf(perms);
    return reviewPerm -> superAdmin || (p.contains(Reviewer.VIEW_PERM) && p.contains(reviewPerm));
  }

  /**
   * 锁住操作人（全局顺序：角色行 → 角色权限点 → 员工行，都是共享锁），返回这一刻的身份。先不加锁看一眼他在哪个角色，锁上后角色变了 → 403 NO_PERMISSION（请刷新）。
   * 测试管理员不能审批（接口也不在它的允许列表里）
   */
  Reviewer lockReviewer(AdminContext ctx) {
    if (ctx.testAdmin()) throw new BizException(403, "TEST_ADMIN_FORBIDDEN", "测试管理员不能审批");
    StaffAuthRepo.Reviewing peek = repo.reviewer(ctx.staffId());
    if (peek == null) throw new BizException(401, "UNAUTHORIZED", "请重新登录");
    StaffAuthRepo.RoleRow role = repo.roleForShare(peek.roleId());
    List<String> perms = role == null ? List.of() : repo.rolePermsForShare(role.id());
    StaffAuthRepo.Reviewing s = repo.reviewerForShare(ctx.staffId());
    if (s == null || !"ACTIVE".equals(s.status())) throw new BizException(401, "UNAUTHORIZED", "请重新登录");
    if (role == null || s.roleId() != role.id() || !"ACTIVE".equals(role.status())) {
      throw new BizException(403, "NO_PERMISSION", "你的权限刚被修改，请刷新后再试");
    }
    return new Reviewer(s.id(), s.name(), s.emailLc(), "sa".equals(role.code()), Set.copyOf(perms), s.linkedCustomerId(), ctx.ip());
  }

  /** 只读接口用的身份：按会话里的权限点（每次请求现查），不加锁 */
  Reviewer view(AdminContext ctx) {
    if (ctx.testAdmin()) throw new BizException(403, "TEST_ADMIN_FORBIDDEN", "测试管理员不能审批");
    StaffAuthRepo.Reviewing s = repo.reviewer(ctx.staffId());
    return new Reviewer(ctx.staffId(), ctx.name(), s == null ? "" : s.emailLc(), ctx.superAdmin(), ctx.effectivePerms(), s == null ? null : s.linkedCustomerId(),
        ctx.ip());
  }

  /** 写进审批单、审计的文字：必填（按看不见的字判）、最多 max 个字、不能有控制 / 方向控制 / 看不见的字；multiline 时可以换行（\r\n 统一成 \n） */
  static String text(String v, int max, String code, String label, boolean multiline) {
    String s = v == null ? "" : v.replace("\r\n", "\n").strip();
    if (Reset2faService.blank(s)) throw new BizException(400, code, label + "必填");
    if (s.codePointCount(0, s.length()) > max) throw new BizException(400, code.replace("REQUIRED", "TOO_LONG"), label + "最多 " + max + " 个字", Map.<String, Object>of("max", max));
    Reset2faService.checkChars(code.replace("REQUIRED", "BAD_CHAR"), label, multiline ? s.replace('\n', ' ') : s);
    return s;
  }

  public Map<String, Object> list(AdminContext ctx, boolean mine) {
    return center.list(view(ctx), mine);
  }

  /** 第 6 批 B6-9 LB-2（AC-35-06 L4）：按提交时间筛，span / from / to 都空不筛（见 {@link app.crm.common.web.DayRange#ofOptional}） */
  public Map<String, Object> list(AdminContext ctx, boolean mine, String span, String from, String to) {
    return center.list(view(ctx), mine, span, from, to);
  }

  public Map<String, Object> badge(AdminContext ctx) {
    Reviewer r = view(ctx);
    return Map.of("n", center.badge(r), "mine", center.mineCount(r));
  }

  /** 首页待办的审批那一条：能领的单数和最早截止（第 1 批 D4-b）。测试管理员不能审批，没有这一条 */
  public ApprovalCenter.ClaimableSummary claimableSummary(AdminContext ctx) {
    if (ctx.testAdmin()) return new ApprovalCenter.ClaimableSummary(0, null);
    return center.claimableSummary(view(ctx));
  }

  public Map<String, Object> detail(AdminContext ctx, long id) {
    return center.detail(view(ctx), id);
  }

  @Transactional
  public boolean claim(AdminContext ctx, long id) {
    return center.claim(lockReviewer(ctx), id);
  }

  /**
   * 批量领取（R-16-03、AC-16-52）：<b>每张单单独一个事务</b>，事务里先锁操作人、再领这一张（PR #24 联合审查 🟡1）。
   * 以前整批一个事务：第二张单的客户行排在第一张单的审批单之后，两个单号交错的批量领取互相等客户行死锁（AdminKycTest 真并发 5 轮 5 次）。
   * 现在一个事务里只锁一张单的业务单和审批单，和单张领取一样。领不到的跳过；操作人中途被禁用 / 改了角色时，下一张在锁操作人时被拒（401 / 403），
   * 已经领到的那几张由禁用 / 改角色在它自己的事务里释放（和单张领取先后发生时一样）。先单独锁一次操作人：身份不对时和以前一样先回 401 / 403，再看单号。
   * 这个方法本身不开事务（不加 @Transactional），不然每张单的事务会并进外层、又变回一个事务锁多张。
   */
  public Map<String, Object> claimBatch(AdminContext ctx, List<Long> ids) {
    tx.executeWithoutResult(st -> lockReviewer(ctx));
    List<Long> sorted = ApprovalCenter.batchIds(ids);
    List<String> codes = new ArrayList<>();
    for (long id : sorted) {
      String code;
      try {
        code = tx.execute(st -> center.claimOne(lockReviewer(ctx), id));
      } catch (TransientDataAccessException e) {
        // 这一张等锁超时、被选为死锁牺牲方、查询超时（PR #25 联合审查 🟢1）：这一张的事务已回滚，记 BUSY 接着领下一张，
        // 不让整个请求报错、看不出前面已经领到哪几张（每张单独提交）
        log.warn("批量领取审批单 {} 时数据库忙，跳过：{}", id, ApprovalCenter.errorText(e));
        code = BUSY;
      }
      codes.add(code);
    }
    return ApprovalCenter.batchResult(sorted, codes);
  }

  @Transactional
  public void release(AdminContext ctx, long id) {
    center.release(lockReviewer(ctx), id);
  }

  /**
   * 通过：领取已过期时 ApprovalCenter 放回待领取再抛 ClaimExpiredException，这一步要提交（noRollbackFor）。
   * 事务超时 30 秒（技术方案 10.5 第 4 条前半句，B145）：通过会产生生效时刻（返佣方案复核等，{@code EffectiveTime}），从取 s 到提交不能超过 30 秒；
   * Spring 的超时只在执行语句时查（JdbcTemplate 把剩余秒数设成语句超时），提交前那一下由 {@code EffectiveTime} 登记的提交前回调再查（后半句，不动）。
   */
  @Transactional(timeout = APPROVE_TX_TIMEOUT_SECONDS, noRollbackFor = ClaimExpiredException.class)
  public void approve(AdminContext ctx, long id) {
    approve(ctx, id, null);
  }

  /** 通过并写说明（B5-4 提佣有红条时必填，R-11-12）；说明的字符检查同驳回原因，可空 */
  @Transactional(timeout = APPROVE_TX_TIMEOUT_SECONDS, noRollbackFor = ClaimExpiredException.class)
  public void approve(AdminContext ctx, long id, String note) {
    String n = note == null || note.isBlank() ? null : text(note, ApprovalCenter.REASON_MAX, "NOTE_REQUIRED", "通过说明", true);
    center.approve(lockReviewer(ctx), id, n);
  }

  @Transactional(noRollbackFor = ClaimExpiredException.class)
  public void reject(AdminContext ctx, long id, String reason) {
    String r = text(reason, ApprovalCenter.REASON_MAX, "REASON_REQUIRED", "驳回原因", true);
    center.reject(lockReviewer(ctx), id, r);
  }

  /** 带"锁好之后"动作的驳回（KYC 驳回写逐项原因）：和上面同一条路径——查原因字符、锁操作人（带关联客户号）、领取过期放回要提交 */
  @Override
  @Transactional(noRollbackFor = ClaimExpiredException.class)
  public void reject(AdminContext ctx, long id, String reason, Consumer<Approval> afterLocked) {
    String r = text(reason, ApprovalCenter.REASON_MAX, "REASON_REQUIRED", "驳回原因", true);
    center.reject(lockReviewer(ctx), id, r, afterLocked);
  }

  @Transactional
  public void withdraw(AdminContext ctx, long id) {
    center.withdraw(lockReviewer(ctx), id);
  }

  // ---------------------------------------------------------------- 测试类型（只在非生产；生产没有 TEST 的处理器，ApprovalCenter 也拒）

  /** 新建一张测试审批单：发起人是自己；failOnApprove = 通过时"原流程"不过（R-16-08）；deadlineMinutes 空 = 按类型配置（24 小时），否则只能是 1440 / 180 / -60 */
  @Transactional
  public long createTest(AdminContext ctx, String summary, boolean failOnApprove, Integer deadlineMinutes) {
    String s = text(summary, ApprovalCenter.SUMMARY_MAX, "SUMMARY_REQUIRED", "审什么", false);
    Reviewer r = lockReviewer(ctx);
    String payload = JSON.writeValueAsString(Map.of("failOnApprove", failOnApprove));
    return center.create("TEST", null, s, payload, "STAFF", r.staffId(), r.name(), Actor.staff(r.staffId(), r.name()), r.ip(), deadlineMinutes);
  }

  /** 测试接口：给一张测试单加挂起原因（第 4 批风控限制、入金冲正接上真的） */
  @Transactional
  public long suspendTest(AdminContext ctx, long id, String reason) {
    String s = text(reason, ApprovalCenter.SUSPEND_REASON_MAX, "REASON_REQUIRED", "挂起原因", true);
    Reviewer r = lockReviewer(ctx);
    requireTestType(r, id);
    return center.suspend(id, s, Actor.staff(r.staffId(), r.name()), r.ip());
  }

  @Transactional
  public int unsuspendTest(AdminContext ctx, long id, long suspendId) {
    Reviewer r = lockReviewer(ctx);
    requireTestType(r, id);
    return center.unsuspend(id, suspendId, Actor.staff(r.staffId(), r.name()), r.ip());
  }

  private void requireTestType(Reviewer r, long id) {
    Map<String, Object> d = center.detail(r, id);
    if (!Boolean.TRUE.equals(d.get("isTest"))) throw new BizException(403, "TEST_ONLY", "只有测试审批单能用这个接口");
  }
}
