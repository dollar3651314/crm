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
 * 已禁用的不算。点进去是这个员工的详情页。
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
      LocalDateTime due = "INVITED".equals(s.status()) ? s.inviteExpiresAt() : s.totpResetAt() == null ? null : s.totpResetAt().plus(AdminAuthService.RESET_TTL);
      out.add(new TodoItem(SOURCE, "员工\"" + s.name() + "\"还没绑 2FA", "Staff \"" + s.name() + "\" has not set up 2FA yet", due, "/staff/" + s.id()));
    }
    return out;
  }
}
