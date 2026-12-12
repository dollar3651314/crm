package app.crm.home.internal;

import app.crm.admin.api.AdminContext;
import app.crm.admin.auth.ApprovalAdminService;
import app.crm.home.api.TodoItem;
import app.crm.home.api.TodoSource;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 待办来源：审批中心（D4-b）。
 *
 * <p>按任务书"审批中心合成一条：待领取 N 张，取最早截止"，<b>不按类型拆成多条</b>；截止时间用能领的单里最早的那个，
 * 首页据此把它排到最前（审批单有 24 小时的硬期限，最先超时）。看不到自己能审的单的人（没有 SP-0x 或都没配）
 * 时 {@code claimable} 为 0，直接不出这一条。
 */
@Component
class ApprovalTodoSource implements TodoSource {
  private final ApprovalAdminService approvals;

  ApprovalTodoSource(ApprovalAdminService approvals) {
    this.approvals = approvals;
  }

  @Override
  public String source() {
    return "APPROVAL";
  }

  @Override
  public List<TodoItem> items(AdminContext ctx) {
    long n = approvals.claimable(ctx);
    if (n <= 0) return List.of();
    String due = approvals.earliestClaimableDeadline(ctx);
    TodoItem item = new TodoItem("APPROVAL", "待领取审批 " + n + " 张", "Claim " + n + " pending approval" + (n == 1 ? "" : "s"),
        due, "/admin/approvals", TodoItem.WARN);
    return List.of(item);
  }

  /** 给用例看的：这条待办在不超时时是 WARN（审批 24 小时到期，一律按"要今天办"处理） */
  static Map<String, Object> shape(TodoItem i) {
    return Map.of("source", i.source(), "level", i.level());
  }
}
