package app.crm.home.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.DataScoped;
import app.crm.admin.api.LoginOnly;
import app.crm.admin.api.NoDataScope;
import app.crm.admin.api.Perms;
import app.crm.admin.api.RequiresPermission;
import app.crm.home.internal.HomeTodoService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 首页（第 1 批 D4-b）：待办登录即可看（每个人只看到自己权限内的，权限在 HomeTodoService 和各来源里过滤）；看板要 ZJ-02，数字和日报页同一数据范围（crm-proto-gap#1）。
 */
@RestController
class HomeController {
  private final HomeTodoService svc;

  HomeController(HomeTodoService svc) {
    this.svc = svc;
  }

  @LoginOnly
  @NoDataScope("待办列的是待领取审批单的张数（只按审批类型的权限点，和审批列表一样，带客户的单按归属过滤见项目索引第 9 节）、没绑 2FA 的员工、没填的提醒邮箱类别，不列客户")
  @GetMapping("/api/admin/home/todos")
  Map<String, Object> todos(HttpServletRequest req) {
    return svc.view(AdminContext.of(req));
  }

  @RequiresPermission(Perms.ZJ_02)
  @DataScoped
  @GetMapping("/api/admin/home/dashboard")
  Map<String, Object> dashboard(HttpServletRequest req) {
    return svc.dashboard(AdminContext.of(req));
  }
}
