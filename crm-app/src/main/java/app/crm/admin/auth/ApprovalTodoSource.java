package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.Perms;
import app.crm.approval.api.ApprovalCenter;
import app.crm.home.api.TodoItem;
import app.crm.home.api.TodoSource;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * 首页待办的第 1 个来源（第 1 批 D4-b）：审批中心<b>合成一条</b>"待领取 N 张审批单"，截止写能领的单里最早的那张（Amos 12-10 定，不按原型一张一条）。
 * 数的是和菜单角标同一批单（本人能审的类型、待领取、不是自己发起的）；一张都没有就不出这一条。看这个来源要任意一个审批权限点（SP-0x）。
 */
@Component
class ApprovalTodoSource implements TodoSource {
  static final String SOURCE = "APPROVAL";
  /** 审批中心的权限点（SP-01～SP-09，从权限点目录取，不手写） */
  static final Set<String> PERMS = Perms.ALL.stream().map(Perms.Perm::code).filter(c -> c.startsWith("SP-")).collect(Collectors.toUnmodifiableSet());

  private final ApprovalAdminService approvals;

  ApprovalTodoSource(ApprovalAdminService approvals) {
    this.approvals = approvals;
  }

  @Override
  public String source() {
    return SOURCE;
  }

  @Override
  public Set<String> perms() {
    return PERMS;
  }

  @Override
  public List<TodoItem> items(AdminContext ctx) {
    ApprovalCenter.ClaimableSummary c = approvals.claimableSummary(ctx);
    if (c.count() <= 0) return List.of();
    long n = c.count();
    return List.of(new TodoItem(SOURCE, "待领取审批单 " + n + " 张", n + (n == 1 ? " approval" : " approvals") + " waiting to be claimed",
        c.earliestDeadlineUtc(), "/approvals", "去审批中心领取", "Go to approvals"));
  }
}
