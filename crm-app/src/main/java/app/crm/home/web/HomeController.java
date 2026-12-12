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
 * 首页（D4-b）：待办 + 看板框架。
 *
 * <p>待办 {@code /api/admin/home/todos} 登录即可看（每个人看到的是自己权限内的那几条，权限在来源里过滤）；
 * 看板 {@code /api/admin/home/dashboard} 要有 {@link Perms#ZJ_02}。
 */
@RestController
public class HomeController {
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
  Map<String, Object> dashboard(HttpServletRequest req) {
    return svc.dashboard(AdminContext.of(req));
  }
}
