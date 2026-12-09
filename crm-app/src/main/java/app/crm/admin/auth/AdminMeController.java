package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 登录后的接口：我是谁（顶栏、前端判断有没有登录）；重置员工 2FA（员工详情页的按钮在第 1 批 C 的员工页上接）。 */
@RestController
class AdminMeController {
  record ResetReq(String reason, Boolean confirm) {}

  private final Reset2faService reset;

  AdminMeController(Reset2faService reset) {
    this.reset = reset;
  }

  @GetMapping("/api/admin/me")
  Map<String, Object> me(HttpServletRequest req) {
    AdminContext c = AdminContext.of(req);
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("staffId", c.staffId());
    m.put("name", c.name());
    m.put("superAdmin", c.superAdmin());
    m.put("testAdmin", c.testAdmin());
    return m;
  }

  @PostMapping("/api/admin/staff/{id}/reset-2fa")
  Map<String, Object> reset2fa(@PathVariable long id, @RequestBody ResetReq r, HttpServletRequest req) {
    reset.byAdmin(AdminContext.of(req), id, r.reason(), Boolean.TRUE.equals(r.confirm()));
    return Map.of("ok", true);
  }
}
