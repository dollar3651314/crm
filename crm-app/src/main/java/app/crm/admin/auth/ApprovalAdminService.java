package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.ApprovalCenter;
import app.crm.approval.api.ClaimExpiredException;
import app.crm.approval.api.Reviewer;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.error.BizException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * 审批中心的后台接口背后的事务（第 1 批 D2）：先按全局锁顺序锁住操作人——角色行（共享）→ 角色权限点（共享）→ 员工行（共享）——
 * 在锁内核对他在职、角色没变、这一刻的权限点，再交给 {@link ApprovalCenter}（接着锁业务单 → 审批单）。
 * 这样"编辑角色去掉权限点 / 改员工角色 / 禁用员工"和"领取 / 审批"串行：前者先做完，后者看到的是新权限；后者先做完，前者在同一个事务里把他手上的单释放掉。
 * 写进审计的文字（驳回原因、测试单的"审什么"、挂起原因）在这里按员工名同一套规则查字符（控制字符、方向控制符、看不见的字），驳回原因可以换行。
 */
@Service
public class ApprovalAdminService {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private final StaffAuthRepo repo;
  private final ApprovalCenter center;

  ApprovalAdminService(StaffAuthRepo repo, ApprovalCenter center) {
    this.repo = repo;
    this.center = center;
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

  public Map<String, Object> badge(AdminContext ctx) {
    Reviewer r = view(ctx);
    return Map.of("n", center.badge(r), "mine", center.mineCount(r));
  }

  /** 能领的单数（首页待办用，D4-b） */
  public long claimable(AdminContext ctx) {
    return center.badge(view(ctx));
  }

  /** 能领的单里最早的截止时间（首页待办按它排序；没有可领的单返回 null） */
  public String earliestClaimableDeadline(AdminContext ctx) {
    return center.earliestClaimableDeadline(view(ctx));
  }

  public Map<String, Object> detail(AdminContext ctx, long id) {
    return center.detail(view(ctx), id);
  }

  @Transactional
  public boolean claim(AdminContext ctx, long id) {
    return center.claim(lockReviewer(ctx), id);
  }

  @Transactional
  public Map<String, Object> claimBatch(AdminContext ctx, List<Long> ids) {
    return center.claimBatch(lockReviewer(ctx), ids);
  }

  @Transactional
  public void release(AdminContext ctx, long id) {
    center.release(lockReviewer(ctx), id);
  }

  /** 通过：领取已过期时 ApprovalCenter 放回待领取再抛 ClaimExpiredException，这一步要提交（noRollbackFor） */
  @Transactional(noRollbackFor = ClaimExpiredException.class)
  public void approve(AdminContext ctx, long id) {
    center.approve(lockReviewer(ctx), id);
  }

  @Transactional(noRollbackFor = ClaimExpiredException.class)
  public void reject(AdminContext ctx, long id, String reason) {
    String r = text(reason, ApprovalCenter.REASON_MAX, "REASON_REQUIRED", "驳回原因", true);
    center.reject(lockReviewer(ctx), id, r);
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
