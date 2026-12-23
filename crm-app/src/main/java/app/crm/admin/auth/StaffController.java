package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.NoDataScope;
import app.crm.admin.api.Perms;
import app.crm.admin.api.RequiresPermission;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 员工与角色页（说明书 14，权限点 XT-01 员工与角色；重置 2FA 是 XT-09）。禁用、恢复、改角色、角色管理是第 1 批 D1。 */
@RestController
class StaffController {
  record ReasonReq(String reason, Boolean confirm) {}

  record CreateReq(String email, String name, Long roleId, String reason, Boolean confirm, Long teamId) {}

  record TeamReq(Long teamId, String reason, Boolean confirm) {}

  record NewTeamReq(String name, String reason, Boolean confirm) {}

  record RoleChangeReq(Long roleId, String reason, Boolean confirm) {}

  record RoleReq(String name, String dataScope, List<String> perms, Integer version, String reason, Boolean confirm) {}

  record RoleStatusReq(Integer version, String reason, Boolean confirm) {}

  private final StaffService staff;
  private final Reset2faService reset;
  private final RoleService roles;
  private final TeamService teams;

  StaffController(StaffService staff, Reset2faService reset, RoleService roles, TeamService teams) {
    this.teams = teams;
    this.staff = staff;
    this.reset = reset;
    this.roles = roles;
  }

  @NoDataScope("员工列表按 XT-01 权限点隔离，列的是员工不是客户；dataScope 参数是按员工角色上的数据范围筛选，不是看的人的范围")
  @RequiresPermission(Perms.XT_01)
  @GetMapping("/api/admin/staff")
  List<Map<String, Object>> list(@RequestParam(required = false) String dataScope, @RequestParam(required = false) String span,
      @RequestParam(required = false) String from, @RequestParam(required = false) String to, HttpServletRequest req) {
    return staff.list(AdminContext.of(req), dataScope, span, from, to);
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
    long id = staff.create(AdminContext.of(req), r.email(), r.name(), r.roleId() == null ? 0 : r.roleId(), r.teamId(), r.reason(), Boolean.TRUE.equals(r.confirm()));
    return Map.of("id", id);
  }

  /** 设 / 换员工的团队（第 5 批我方先给第 7 项，V43；XT-01 ★） */
  @RequiresPermission(Perms.XT_01)
  @PostMapping("/api/admin/staff/{id}/team")
  Map<String, Object> setTeam(@PathVariable long id, @RequestBody TeamReq r, HttpServletRequest req) {
    staff.setTeam(AdminContext.of(req), id, r.teamId(), r.reason(), Boolean.TRUE.equals(r.confirm()));
    return Map.of("ok", true);
  }

  @NoDataScope("团队列表是员工的组织结构，按 XT-01 权限点隔离，不是客户数据")
  @RequiresPermission(Perms.XT_01)
  @GetMapping("/api/admin/teams")
  app.crm.common.web.Paging.Page<Map<String, Object>> teams(@RequestParam(required = false) Integer size, @RequestParam(required = false) String after) {
    // 团队是后台维护的小目录（几十个以内），一页给全（同客户标签目录）
    var all = teams.list();
    return new app.crm.common.web.Paging.Page<>(all, all.size(), all.size(), null, Map.of());
  }

  @RequiresPermission(Perms.XT_01)
  @PostMapping("/api/admin/teams")
  Map<String, Object> createTeam(@RequestBody NewTeamReq r, HttpServletRequest req) {
    return Map.of("id", teams.create(AdminContext.of(req), r.name(), r.reason(), Boolean.TRUE.equals(r.confirm())));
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

  @RequiresPermission(Perms.XT_01)
  @PostMapping("/api/admin/staff/{id}/disable")
  Map<String, Object> disable(@PathVariable long id, @RequestBody ReasonReq r, HttpServletRequest req) {
    staff.disable(AdminContext.of(req), id, r.reason(), Boolean.TRUE.equals(r.confirm()));
    return Map.of("ok", true);
  }

  @RequiresPermission(Perms.XT_01)
  @PostMapping("/api/admin/staff/{id}/restore")
  Map<String, Object> restore(@PathVariable long id, @RequestBody ReasonReq r, HttpServletRequest req) {
    staff.restore(AdminContext.of(req), id, r.reason(), Boolean.TRUE.equals(r.confirm()));
    return Map.of("ok", true);
  }

  @RequiresPermission(Perms.XT_01)
  @PostMapping("/api/admin/staff/{id}/role")
  Map<String, Object> changeRole(@PathVariable long id, @RequestBody RoleChangeReq r, HttpServletRequest req) {
    staff.changeRole(AdminContext.of(req), id, r.roleId() == null ? 0 : r.roleId(), r.reason(), Boolean.TRUE.equals(r.confirm()));
    return Map.of("ok", true);
  }

  // ---------------------------------------------------------------- 角色（第 1 批 D1）

  @NoDataScope("角色列表按 XT-01 权限点隔离，列的是角色不是客户")
  @RequiresPermission(Perms.XT_01)
  @GetMapping("/api/admin/roles")
  List<Map<String, Object>> roleList() {
    return roles.list();
  }

  @RequiresPermission(Perms.XT_01)
  @GetMapping("/api/admin/roles/permissions")
  List<Map<String, Object>> permCatalog(HttpServletRequest req) {
    return roles.catalog(AdminContext.of(req));
  }

  @RequiresPermission(Perms.XT_01)
  @GetMapping("/api/admin/roles/{id}")
  Map<String, Object> roleDetail(@PathVariable long id) {
    return roles.detail(id);
  }

  @RequiresPermission(Perms.XT_01)
  @PostMapping("/api/admin/roles")
  Map<String, Object> roleCreate(@RequestBody RoleReq r, HttpServletRequest req) {
    long id = roles.create(AdminContext.of(req), r.name(), r.dataScope(), r.perms(), r.reason(), Boolean.TRUE.equals(r.confirm()));
    return Map.of("id", id);
  }

  @RequiresPermission(Perms.XT_01)
  @PostMapping("/api/admin/roles/{id}")
  Map<String, Object> roleUpdate(@PathVariable long id, @RequestBody RoleReq r, HttpServletRequest req) {
    roles.update(AdminContext.of(req), id, r.version() == null ? -1 : r.version(), r.name(), r.dataScope(), r.perms(), r.reason(),
        Boolean.TRUE.equals(r.confirm()));
    return Map.of("ok", true);
  }

  @RequiresPermission(Perms.XT_01)
  @PostMapping("/api/admin/roles/{id}/disable")
  Map<String, Object> roleDisable(@PathVariable long id, @RequestBody RoleStatusReq r, HttpServletRequest req) {
    roles.setStatus(AdminContext.of(req), id, r.version() == null ? -1 : r.version(), false, r.reason(), Boolean.TRUE.equals(r.confirm()));
    return Map.of("ok", true);
  }

  @RequiresPermission(Perms.XT_01)
  @PostMapping("/api/admin/roles/{id}/enable")
  Map<String, Object> roleEnable(@PathVariable long id, @RequestBody RoleStatusReq r, HttpServletRequest req) {
    roles.setStatus(AdminContext.of(req), id, r.version() == null ? -1 : r.version(), true, r.reason(), Boolean.TRUE.equals(r.confirm()));
    return Map.of("ok", true);
  }
}
