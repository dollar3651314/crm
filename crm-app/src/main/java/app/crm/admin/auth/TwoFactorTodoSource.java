package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.Perms;
import app.crm.home.api.TodoItem;
import app.crm.home.api.TodoSource;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 首页待办的第 2 个来源（第 1 批 D4-b）：员工"某某"还没绑 2FA，一个员工一条（原型 todos() 的写法）。只给有 XT-01（员工与角色）的人。
 * 算"没绑"的：已邀请还没激活的（截止 = 有效邀请的到期时刻）、在职但 2FA 被重置还没重新绑的（截止 = 重置后 24 小时，R-14-11）。
 * 已禁用的不算。已邀请、但邀请链接全被作废的：标题改成"请重发邀请"、没有截止；看的人重发不了（对方是超管、自己不是）就不给（PR #26 联合审查 🟢4）。
 * 点进去是这个员工的详情页（有"重发邀请"按钮）。
 */
@Component
class TwoFactorTodoSource implements TodoSource {
  static final String SOURCE = "STAFF_2FA";

  private final StaffAuthRepo repo;

  TwoFactorTodoSource(StaffAuthRepo repo) {
    this.repo = repo;
  }

  @Override
  public String source() {
    return SOURCE;
  }

  @Override
  public Set<String> perms() {
    return Set.of(Perms.XT_01);
  }

  @Override
  public List<TodoItem> items(AdminContext ctx) {
    if (!ctx.has(Perms.XT_01)) return List.of();
    List<TodoItem> out = new ArrayList<>();
    for (StaffAuthRepo.No2fa s : repo.without2fa()) {
      boolean invited = "INVITED".equals(s.status());
      if (invited && s.inviteExpiresAt() == null) {
        // 邀请链接全被作废了（PR #26 联合审查 🟢4）：他自己已经绑不了，能做的只有重发邀请。看的人重发不了（超管只有超管能邀请，和员工页的
        // canResendInvite 同一条）就不给这条，免得留一条谁也处理不掉的待办
        if ("sa".equals(s.roleCode()) && !ctx.superAdmin()) continue;
        out.add(new TodoItem(SOURCE, "员工\"" + s.name() + "\"没有有效的邀请链接，请重发邀请", "Staff \"" + s.name() + "\" has no valid invite link; resend the invite",
            null, "/staff/" + s.id(), "去重发邀请", "Resend the invite"));
        continue;
      }
      LocalDateTime due = invited ? s.inviteExpiresAt() : s.totpResetAt() == null ? null : s.totpResetAt().plus(AdminAuthService.RESET_TTL);
      out.add(new TodoItem(SOURCE, "员工\"" + s.name() + "\"还没绑 2FA", "Staff \"" + s.name() + "\" has not set up 2FA yet", due, "/staff/" + s.id(), "去员工与角色",
          "Go to staff"));
    }
    return out;
  }
}
