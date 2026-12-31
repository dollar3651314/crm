package app.crm.approval.api;

import java.util.Set;

/**
 * 在审批中心操作的员工。调用方（后台）先按全局锁顺序锁住他的角色行、角色权限点、员工行（共享锁），在锁内读出来的才算数（技术方案 8.4）：
 * 在职、角色没变、权限点是这一刻的。superAdmin 时 perms 不看（全部都有，R-31-05）。
 * linkedCustomerId：员工档案关联的客户号（S-Q54 本人校验）。"客户邮箱和员工邮箱相同"的校验不用做了：Amos 2026-12-18 定邮箱全系统唯一
 * （员工和客户不能用同一邮箱，common.email.EmailOwners），本人只能靠档案关联的客户号认出。
 * scope：客户数据范围（crm-scope-fix#1）。列表、角标、详情按它过滤；领取 / 通过 / 驳回 / 放弃 / 撤回在事务外定位单子时由后台核对（规则 15：事务里不再普通读客户）。
 * 不带 scope 的构造只给测试和不经后台的系统路径用，等于全部范围；正式代码一律带 scope（{@code app.crm.arch.ReviewerScopeTest} 检查）。
 */
public record Reviewer(long staffId, String name, String emailLc, boolean superAdmin, Set<String> perms, Long linkedCustomerId, String ip, CustomerScope scope) {
  /** 审批中心查看（R-16-01：只看自己能审的类型；审任何类型都还要这一个） */
  public static final String VIEW_PERM = "SP-01";

  public Reviewer {
    perms = perms == null ? Set.of() : Set.copyOf(perms);
    if (scope == null) throw new IllegalArgumentException("审批人的数据范围不能为空");
  }

  /** 全部范围（测试、系统路径用；正式代码不许调，见类说明） */
  public Reviewer(long staffId, String name, String emailLc, boolean superAdmin, Set<String> perms, Long linkedCustomerId, String ip) {
    this(staffId, name, emailLc, superAdmin, perms, linkedCustomerId, ip, CustomerScope.ALL);
  }

  public boolean has(String perm) {
    return superAdmin || perms.contains(perm);
  }

  /** 能不能审这种类型：要 SP-01 和这种类型的审核权限点 */
  public boolean canReview(String reviewPerm) {
    return has(VIEW_PERM) && has(reviewPerm);
  }
}
