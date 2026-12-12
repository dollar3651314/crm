package app.crm.home.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.LoginOnly;
import app.crm.admin.api.Perms;
import app.crm.admin.api.RequiresPermission;
import app.crm.home.internal.HomeTodoService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 首页（第 1 批 D4-b）：待办登录即可看（每个人只看到自己权限内的，权限在 HomeTodoService 和各来源里过滤）；看板框架要 ZJ-02。
 */
@RestController
class HomeController {
  private final HomeTodoService svc;

  HomeController(HomeTodoService svc) {
    this.svc = svc;
  }

  @LoginOnly
  @GetMapping("/api/admin/home/todos")
  Map<String, Object> todos(HttpServletRequest req) {
    return svc.view(AdminContext.of(req));
  }

  @RequiresPermission(Perms.ZJ_02)
  @GetMapping("/api/admin/home/dashboard")
  Map<String, Object> dashboard() {
    return svc.dashboard();
  }
}
