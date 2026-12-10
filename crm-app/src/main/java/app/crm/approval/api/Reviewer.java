package app.crm.approval.api;

import java.util.Set;

/**
 * 在审批中心操作的员工。调用方（后台）先按全局锁顺序锁住他的角色行、角色权限点、员工行（共享锁），在锁内读出来的才算数（技术方案 8.4）：
 * 在职、角色没变、权限点是这一刻的。superAdmin 时 perms 不看（全部都有，R-31-05）。
 * linkedCustomerId：员工档案关联的客户号（S-Q54 本人校验）；emailLc 留给第 2 批"客户邮箱和员工邮箱相同"的校验。
 */
public record Reviewer(long staffId, String name, String emailLc, boolean superAdmin, Set<String> perms, Long linkedCustomerId, String ip) {
  /** 审批中心查看（R-16-01：只看自己能审的类型；审任何类型都还要这一个） */
  public static final String VIEW_PERM = "SP-01";

  public Reviewer {
    perms = perms == null ? Set.of() : Set.copyOf(perms);
  }

  public boolean has(String perm) {
    return superAdmin || perms.contains(perm);
  }

  /** 能不能审这种类型：要 SP-01 和这种类型的审核权限点 */
  public boolean canReview(String reviewPerm) {
    return has(VIEW_PERM) && has(reviewPerm);
  }
}
