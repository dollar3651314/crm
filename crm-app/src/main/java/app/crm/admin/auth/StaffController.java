package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.Perms;
import app.crm.admin.api.RequiresPermission;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 员工页（说明书 14，权限点 XT-01 员工与角色；重置 2FA 是 XT-09）。角色编辑、禁用、恢复在后面的批次。 */
@RestController
class StaffController {
  record ReasonReq(String reason, Boolean confirm) {}

  record CreateReq(String email, String name, Long roleId, String reason, Boolean confirm) {}

  private final StaffService staff;
  private final Reset2faService reset;

  StaffController(StaffService staff, Reset2faService reset) {
    this.staff = staff;
    this.reset = reset;
  }

  @RequiresPermission(Perms.XT_01)
  @GetMapping("/api/admin/staff")
  List<Map<String, Object>> list() {
    return staff.list();
  }

  @RequiresPermission(Perms.XT_01)
  @GetMapping("/api/admin/staff/{id}")
  Map<String, Object> detail(@PathVariable long id, HttpServletRequest req) {
    return staff.detail(AdminContext.of(req), id);
  }

  @RequiresPermission(Perms.XT_01)
  @GetMapping("/api/admin/staff/roles")
  List<Map<String, Object>> roles(HttpServletRequest req) {
    return staff.assignableRoles(AdminContext.of(req));
  }

  @RequiresPermission(Perms.XT_01)
  @PostMapping("/api/admin/staff")
  Map<String, Object> create(@RequestBody CreateReq r, HttpServletRequest req) {
    long id = staff.create(AdminContext.of(req), r.email(), r.name(), r.roleId() == null ? 0 : r.roleId(), r.reason(), Boolean.TRUE.equals(r.confirm()));
    return Map.of("id", id);
  }

  @RequiresPermission(Perms.XT_01)
  @PostMapping("/api/admin/staff/{id}/resend-invite")
  Map<String, Object> resend(@PathVariable long id, @RequestBody ReasonReq r, HttpServletRequest req) {
    staff.resend(AdminContext.of(req), id, r.reason(), Boolean.TRUE.equals(r.confirm()));
    return Map.of("ok", true);
  }

  @RequiresPermission(Perms.XT_09)
  @PostMapping("/api/admin/staff/{id}/reset-2fa")
  Map<String, Object> reset2fa(@PathVariable long id, @RequestBody ReasonReq r, HttpServletRequest req) {
    reset.byAdmin(AdminContext.of(req), id, r.reason(), Boolean.TRUE.equals(r.confirm()));
    return Map.of("ok", true);
  }
}
