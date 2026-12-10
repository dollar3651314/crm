package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.LoginOnly;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeSet;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 登录后的"我是谁"：顶栏、前端判断有没有登录，并按返回的权限点显示菜单和按钮（R-31-01）。 */
@RestController
class AdminMeController {
  @LoginOnly
  @GetMapping("/api/admin/me")
  Map<String, Object> me(HttpServletRequest req) {
    AdminContext c = AdminContext.of(req);
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("staffId", c.staffId());
    m.put("name", c.name());
    m.put("superAdmin", c.superAdmin());
    m.put("testAdmin", c.testAdmin());
    m.put("perms", new TreeSet<>(c.effectivePerms()));
    return m;
  }
}
