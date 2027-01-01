package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * 角色管理、改角色、禁用、恢复（第 1 批 D1；说明书 14 R-14-01～R-14-10，31 R-31-05、R-31-07；技术方案 8.2）。
 * 被拒的用例都核对副作用：状态、角色、权限点、版本号、会话、审计条数都没变。
 */
class RoleAdminTest extends AdminTestSupport {
  private static final Pattern LINK = Pattern.compile("/invite#([A-Za-z0-9_-]{43})");

  long count(String sql, Object... args) {
    return jdbc.queryForObject(sql, Long.class, args);
  }

  String uniq(String p) {
    return p + (System.nanoTime() % 1_000_000);
  }

  Map<String, Object> req(Object... kv) {
    Map<String, Object> m = new java.util.LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
    if (!m.containsKey("reason")) m.put("reason", "按需调整");
    if (!m.containsKey("confirm")) m.put("confirm", true);
    return m;
  }

  long createRole(Cookie by, String name, String scope, String... perms) throws Exception {
    return body(postJson("/api/admin/roles", OFFICE_IP, req("name", name, "dataScope", scope, "perms", List.of(perms)), by).andExpect(status().isOk()))
        .get("id").asLong();
  }

  long audits() {
    return count("SELECT COUNT(*) FROM audit_log");
  }

  int permVersion(long staffId) {
    return jdbc.queryForObject("SELECT perm_version FROM staff WHERE id = ?", Integer.class, staffId);
  }

  int version(long roleId) {
    return jdbc.queryForObject("SELECT version FROM role WHERE id = ?", Integer.class, roleId);
  }

  List<String> perms(long roleId) {
    return jdbc.queryForList("SELECT perm_code FROM role_permission WHERE role_id = ? ORDER BY perm_code", String.class, roleId);
  }

  String stOf(long staffId) {
    return jdbc.queryForObject("SELECT status FROM staff WHERE id = ?", String.class, staffId);
  }

  /** 走一遍邀请：新建员工 → 邮件里的链接 → 设密码 → 绑 2FA；返回能登录的员工 */
  Staff invite(Cookie by, String name, long roleId) throws Exception {
    String email = name.toLowerCase() + System.nanoTime() + "@example.test";
    long id = body(postJson("/api/admin/staff", OFFICE_IP, req("email", email, "name", name, "roleId", roleId), by).andExpect(status().isOk())).get("id").asLong();
    var mails = mailsTo(email);
    Matcher m = LINK.matcher(decoded(mails.getLast()));
    assertThat(m.find()).isTrue();
    String t = m.group(1);
    JsonNode sec = body(postJson("/api/admin/auth/invite/password", OFFICE_IP, Map.of("token", t, "password", PASSWORD)));
    byte[] secret = Reset2faTest.base32(sec.get("manualKey").asString());
    postJson("/api/admin/auth/invite/confirm", OFFICE_IP, Map.of("token", t, "code", code(secret))).andExpect(status().isOk());
    clock.advance(Duration.ofSeconds(30));
    return new Staff(id, email, secret, name);
  }

  /** 测试库里别的用例留下的在职超管先停掉（"只有 SA1 一个在职超管"），用完恢复 */
  List<Long> onlySuperAdmin(long keep) {
    List<Long> others = new ArrayList<>(jdbc.queryForList("SELECT s.id FROM staff s JOIN role r ON r.id = s.role_id WHERE r.code = 'sa' AND s.status = 'ACTIVE'"
        + " AND s.id <> ?", Long.class, keep));
    for (long o : others) jdbc.update("UPDATE staff SET status = 'DISABLED' WHERE id = ?", o);
    return others;
  }

  void putBack(List<Long> ids) {
    for (long o : ids) jdbc.update("UPDATE staff SET status = 'ACTIVE' WHERE id = ?", o);
  }

  @Test
  @DisplayName("AC-14-01 主路径（接口）：SA1 复制\"财务\"为\"财务助理\"只留 ZJ-01 → 新建 F9 → F9 接受邀请、登录只有 ZJ-01 → SA1 把 F9 改成\"财务\"，F9 下一次请求带\"权限已变更\"、菜单多出审批（SP-01），再下一次不带 → 禁用 F9，F9 的会话全部失效；审计有角色新建、员工新建、改角色、禁用 4 条")
  void AC_14_01_主路径() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Cookie saC = login(sa1, OFFICE_IP);
    // 复制 = 前端带出原角色的权限点和数据范围，改名另存（走新建）
    JsonNode fin = body(getAs("/api/admin/roles/" + roleId("fn"), OFFICE_IP, saC).andExpect(status().isOk()));
    assertThat(fin.get("perms").toString()).contains("ZJ-01").contains("SP-05");
    String name = uniq("财务助理");
    long helper = createRole(saC, name, fin.get("dataScope").asString(), "ZJ-01");
    getAs("/api/admin/roles/" + helper, OFFICE_IP, saC).andExpect(jsonPath("$.perms.length()").value(1)).andExpect(jsonPath("$.perms[0]").value("ZJ-01"))
        .andExpect(jsonPath("$.dataScope").value("ALL")).andExpect(jsonPath("$.builtin").value(false));
    Staff f9 = invite(saC, "F9", helper);
    assertThat(stOf(f9.id())).isEqualTo("ACTIVE");
    Cookie f9C = login(f9, OFFICE_IP);
    getAs("/api/admin/me", OFFICE_IP, f9C).andExpect(jsonPath("$.perms.length()").value(1)).andExpect(jsonPath("$.perms[0]").value("ZJ-01"))
        .andExpect(header().doesNotExist(AdminInterceptor.PERM_CHANGED_HEADER));
    // 改成"财务"：下一次请求带"权限已变更"、权限点多出 SP-01（菜单多出审批中心），再下一次不带
    postJson("/api/admin/staff/" + f9.id() + "/role", OFFICE_IP, req("roleId", roleId("fn"), "reason", "转正"), saC).andExpect(status().isOk());
    getAs("/api/admin/me", OFFICE_IP, f9C).andExpect(status().isOk()).andExpect(header().string(AdminInterceptor.PERM_CHANGED_HEADER, "1"))
        .andExpect(jsonPath("$.perms[?(@ == 'SP-01')]").exists());
    getAs("/api/admin/me", OFFICE_IP, f9C).andExpect(header().doesNotExist(AdminInterceptor.PERM_CHANGED_HEADER));
    // 禁用：F9 所有会话失效
    clock.advance(Duration.ofSeconds(30)); // 同一个 2FA 码只能用一次
    Cookie f9C2 = login(f9, OFFICE_IP);
    postJson("/api/admin/staff/" + f9.id() + "/disable", OFFICE_IP, req("reason", "离职"), saC).andExpect(status().isOk());
    assertThat(stOf(f9.id())).isEqualTo("DISABLED");
    getAs("/api/admin/me", OFFICE_IP, f9C).andExpect(status().isUnauthorized());
    getAs("/api/admin/me", OFFICE_IP, f9C2).andExpect(status().isUnauthorized());
    assertThat(count("SELECT COUNT(*) FROM admin_session WHERE staff_id = ? AND revoked_at IS NULL", f9.id())).isZero();
    // 审计 4 条，都是高危、带原因
    assertThat(jdbc.queryForList("SELECT action FROM audit_log WHERE high_risk = 1 AND ((object_type = 'role' AND object_id = ?) OR (object_type = 'staff' AND object_id = ?))"
        + " AND action IN ('新建角色', '新建员工', '改角色', '禁用') ORDER BY id", String.class, String.valueOf(helper), String.valueOf(f9.id())))
        .containsExactly("新建角色", "新建员工", "改角色", "禁用");
    var change = jdbc.queryForMap("SELECT before_json, after_json, reason FROM audit_log WHERE action = '改角色' AND object_id = ?", String.valueOf(f9.id()));
    assertThat(String.valueOf(change.get("before_json"))).contains(name);
    assertThat(String.valueOf(change.get("after_json"))).contains("财务");
    assertThat(change.get("reason")).isEqualTo("转正");
  }

  @Test
  @DisplayName("权限已变更：改了角色的权限点后，这个角色的员工下一次请求因新权限被拒时错误码是 PERM_CHANGED（不是 FORBIDDEN），再下一次是 FORBIDDEN；没用这个角色的人不受影响")
  void 改权限点后下一次请求() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Cookie saC = login(sa1, OFFICE_IP);
    long hr = createRole(saC, uniq("人事"), "ALL", "XT-01", "KH-01");
    Staff h1 = staff("op", "H1");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", hr, h1.id());
    Staff other = staff("op", "O1");
    Cookie hC = login(h1, OFFICE_IP);
    Cookie oC = login(other, OFFICE_IP);
    getAs("/api/admin/staff", OFFICE_IP, hC).andExpect(status().isOk());
    postJson("/api/admin/roles/" + hr, OFFICE_IP, req("name", jdbc.queryForObject("SELECT name FROM role WHERE id = ?", String.class, hr), "dataScope", "ALL",
        "perms", List.of("KH-01"), "version", version(hr)), saC).andExpect(status().isOk());
    getAs("/api/admin/staff", OFFICE_IP, hC).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("PERM_CHANGED"))
        .andExpect(header().string(AdminInterceptor.PERM_CHANGED_HEADER, "1"));
    getAs("/api/admin/staff", OFFICE_IP, hC).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
    getAs("/api/admin/me", OFFICE_IP, oC).andExpect(header().doesNotExist(AdminInterceptor.PERM_CHANGED_HEADER));
  }

  @Test
  @DisplayName("AC-14-51 \"财务助理\"有 F9 在用：停用被拒，提示\"先把 1 位员工换成别的角色\"，角色状态、版本、审计都不变；F9 换走后能停用，停用后不能再分给员工、新建员工也选不到")
  void AC_14_51_有人在用不能停用() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Cookie saC = login(sa1, OFFICE_IP);
    long helper = createRole(saC, uniq("财务助理"), "ALL", "ZJ-01");
    Staff f9 = invite(saC, "F9", helper);
    int v = version(helper);
    long audits = count("SELECT COUNT(*) FROM audit_log");
    postJson("/api/admin/roles/" + helper + "/disable", OFFICE_IP, req("version", v), saC).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("ROLE_IN_USE")).andExpect(jsonPath("$.n").value(1))
        .andExpect(jsonPath("$.message").value("先把 1 位员工换成别的角色"));
    assertThat(jdbc.queryForObject("SELECT status FROM role WHERE id = ?", String.class, helper)).isEqualTo("ACTIVE");
    assertThat(version(helper)).isEqualTo(v);
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits);
    // 已禁用的员工不算"在用"
    postJson("/api/admin/staff/" + f9.id() + "/role", OFFICE_IP, req("roleId", roleId("fn")), saC).andExpect(status().isOk());
    postJson("/api/admin/roles/" + helper + "/disable", OFFICE_IP, req("version", v), saC).andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT status FROM role WHERE id = ?", String.class, helper)).isEqualTo("DISABLED");
    getAs("/api/admin/staff/roles", OFFICE_IP, saC).andExpect(jsonPath("$[?(@.id == " + helper + ")]").doesNotExist());
    long staffN = count("SELECT COUNT(*) FROM staff");
    Cookie f9C = login(f9, OFFICE_IP);
    long audits2 = audits(), invites = count("SELECT COUNT(*) FROM staff_invite");
    int pv = permVersion(f9.id());
    long f9Sessions = liveSessions(f9.id());
    assertThat(f9Sessions).isPositive();
    postJson("/api/admin/staff", OFFICE_IP, req("email", "x" + System.nanoTime() + "@example.test", "name", "X", "roleId", helper), saC)
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("ROLE_INVALID"));
    postJson("/api/admin/staff/" + f9.id() + "/role", OFFICE_IP, req("roleId", helper), saC).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("ROLE_INVALID"));
    // 副作用（PR #12 测试审查 🟢1，照 AC_14_52）：没建出员工和邀请、F9 角色和权限版本没变、F9 的会话还在、审计条数没变
    assertThat(count("SELECT COUNT(*) FROM staff")).isEqualTo(staffN);
    assertThat(count("SELECT COUNT(*) FROM staff_invite")).isEqualTo(invites);
    assertThat(jdbc.queryForObject("SELECT role_id FROM staff WHERE id = ?", Long.class, f9.id())).isEqualTo(roleId("fn"));
    assertThat(permVersion(f9.id())).isEqualTo(pv);
    assertThat(liveSessions(f9.id())).isEqualTo(f9Sessions);
    getAs("/api/admin/me", OFFICE_IP, f9C).andExpect(status().isOk()).andExpect(header().doesNotExist(AdminInterceptor.PERM_CHANGED_HEADER));
    assertThat(audits()).isEqualTo(audits2);
    // 再启用
    postJson("/api/admin/roles/" + helper + "/enable", OFFICE_IP, req("version", version(helper)), saC).andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT status FROM role WHERE id = ?", String.class, helper)).isEqualTo("ACTIVE");
  }

  @Test
  @DisplayName("AC-14-52 只有 SA1 一个在职超管：禁用自己、把自己改成别的角色（谁都不能改自己的角色）、停用\"超管\"角色、去掉\"超管\"的 XT-08 都不让，状态、角色、会话、审计都不变；有第二个超管后 SA1 能禁用他")
  void AC_14_52_最后一个超管() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    List<Long> others = onlySuperAdmin(sa1.id());
    try {
      Cookie saC = login(sa1, OFFICE_IP);
      long sa = roleId("sa");
      int v = version(sa);
      long audits = count("SELECT COUNT(*) FROM audit_log");
      getAs("/api/admin/staff/" + sa1.id(), OFFICE_IP, saC).andExpect(jsonPath("$.lastSuperAdmin").value(true)).andExpect(jsonPath("$.canDisable").value(false))
          .andExpect(jsonPath("$.canChangeRole").value(false));
      // 禁用自己：谁都不能禁用自己（Amos 2026-12-11），先于"最后一个超管"被拒；"最后一个超管不能禁用"只剩并发时两个超管互相禁用会碰到（StaffConcurrencyTest）
      postJson("/api/admin/staff/" + sa1.id() + "/disable", OFFICE_IP, req(), saC).andExpect(status().isForbidden())
          .andExpect(jsonPath("$.code").value("CANNOT_DISABLE_SELF"));
      // 改自己的角色：谁都不能改自己的角色（Amos 12-10 默认③），先于"最后一个超管"被拒；"最后一个超管不能改成别的角色"只剩并发时两个超管互改会碰到（StaffConcurrencyTest）
      postJson("/api/admin/staff/" + sa1.id() + "/role", OFFICE_IP, req("roleId", roleId("op")), saC).andExpect(status().isForbidden())
          .andExpect(jsonPath("$.code").value("CANNOT_CHANGE_OWN_ROLE"));
      postJson("/api/admin/roles/" + sa + "/disable", OFFICE_IP, req("version", v), saC).andExpect(status().isConflict())
          .andExpect(jsonPath("$.code").value("SUPER_ADMIN_ROLE_LOCKED"));
      List<String> all = Perms_ALL_BUT("XT-08", "SP-06");
      postJson("/api/admin/roles/" + sa, OFFICE_IP, req("name", "超管", "dataScope", "ALL", "perms", all, "version", v), saC).andExpect(status().isConflict())
          .andExpect(jsonPath("$.code").value("SUPER_ADMIN_ROLE_LOCKED"));
      // 副作用：都没变
      assertThat(stOf(sa1.id())).isEqualTo("ACTIVE");
      assertThat(jdbc.queryForObject("SELECT role_id FROM staff WHERE id = ?", Long.class, sa1.id())).isEqualTo(sa);
      assertThat(jdbc.queryForObject("SELECT status FROM role WHERE id = ?", String.class, sa)).isEqualTo("ACTIVE");
      assertThat(version(sa)).isEqualTo(v);
      assertThat(perms(sa)).isEmpty();
      getAs("/api/admin/me", OFFICE_IP, saC).andExpect(status().isOk()).andExpect(jsonPath("$.perms[?(@ == 'XT-08')]").exists());
      assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits);
      // 有第二个在职超管：SA1 能禁用他
      Staff sa2 = staff("sa", "SA2");
      getAs("/api/admin/staff/" + sa1.id(), OFFICE_IP, saC).andExpect(jsonPath("$.lastSuperAdmin").value(false));
      postJson("/api/admin/staff/" + sa2.id() + "/disable", OFFICE_IP, req(), saC).andExpect(status().isOk());
      assertThat(stOf(sa2.id())).isEqualTo("DISABLED");
    } finally {
      putBack(others);
    }
  }

  static List<String> Perms_ALL_BUT(String... except) {
    List<String> out = new ArrayList<>(app.crm.admin.api.Perms.CODES);
    out.removeAll(List.of(except));
    return out;
  }

  @Test
  @DisplayName("AC-14-60 SA1、SA2 同时打开\"财务助理\"编辑：SA1 加 ZJ-02 保存成功；SA2 用旧版本加 KH-01 保存 → 409\"角色已被别人改过，请刷新\"，角色只有 SA1 的改动、只有 SA1 那条审计")
  void AC_14_60_同时改角色() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Staff sa2 = staff("sa", "SA2");
    Cookie c1 = login(sa1, OFFICE_IP);
    Cookie c2 = login(sa2, OFFICE_IP);
    String name = uniq("财务助理");
    long helper = createRole(c1, name, "ALL", "ZJ-01");
    int v = body(getAs("/api/admin/roles/" + helper, OFFICE_IP, c2)).get("version").asInt();
    assertThat(body(getAs("/api/admin/roles/" + helper, OFFICE_IP, c1)).get("version").asInt()).isEqualTo(v);
    postJson("/api/admin/roles/" + helper, OFFICE_IP, req("name", name, "dataScope", "ALL", "perms", List.of("ZJ-01", "ZJ-02"), "version", v), c1)
        .andExpect(status().isOk());
    long audits = count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'role' AND object_id = ?", String.valueOf(helper));
    postJson("/api/admin/roles/" + helper, OFFICE_IP, req("name", name, "dataScope", "ALL", "perms", List.of("ZJ-01", "KH-01"), "version", v), c2)
        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ROLE_CHANGED")).andExpect(jsonPath("$.message").value("角色已被别人改过，请刷新"));
    assertThat(perms(helper)).containsExactly("ZJ-01", "ZJ-02");
    assertThat(version(helper)).isEqualTo(v + 1);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'role' AND object_id = ?", String.valueOf(helper))).isEqualTo(audits);
    // 停用也按版本：旧版本被拒
    postJson("/api/admin/roles/" + helper + "/disable", OFFICE_IP, req("version", v), c2).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("ROLE_CHANGED"));
    assertThat(jdbc.queryForObject("SELECT status FROM role WHERE id = ?", String.class, helper)).isEqualTo("ACTIVE");
    assertThat(version(helper)).isEqualTo(v + 1);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'role' AND object_id = ?", String.valueOf(helper))).isEqualTo(audits);
  }

  @Test
  @DisplayName("AC-31-04 \"人事\"角色（有 XT-01）的 H1：权限点目录里 ★ 都不能勾；保存\"财务助理\"带上 ZJ-04（★）→ 403、角色没变；去掉角色已有的 ★ 也不行；只改非 ★ 的可以；新建带 ★ 的角色被拒、没建出来")
  void AC_31_04_星号只有超管能分() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Cookie saC = login(sa1, OFFICE_IP);
    long hr = createRole(saC, uniq("人事"), "ALL", "XT-01");
    Staff h1 = staff("op", "H1");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", hr, h1.id());
    Cookie hC = login(h1, OFFICE_IP);
    // 目录：★ 的 assignable = false；超管看全部 true
    JsonNode cat = body(getAs("/api/admin/roles/permissions", OFFICE_IP, hC).andExpect(status().isOk()));
    int hi = 0;
    for (JsonNode g : cat) for (JsonNode p : g.get("perms")) {
      if (p.get("highRisk").asBoolean()) {
        hi++;
        assertThat(p.get("assignable").asBoolean()).as(p.get("code").asString()).isFalse();
      } else assertThat(p.get("assignable").asBoolean()).isTrue();
      assertThat(p.get("code").asString()).isNotEqualTo("SP-06");
    }
    assertThat(hi).isGreaterThan(20);
    for (JsonNode g : body(getAs("/api/admin/roles/permissions", OFFICE_IP, saC))) for (JsonNode p : g.get("perms")) assertThat(p.get("assignable").asBoolean()).isTrue();
    String name = uniq("财务助理");
    long helper = createRole(saC, name, "ALL", "ZJ-01", "ZJ-03");
    int v = version(helper);
    long audits = count("SELECT COUNT(*) FROM audit_log WHERE action <> '越权·★'");
    long stars0 = count("SELECT COUNT(*) FROM audit_log WHERE action = '越权·★'");
    postJson("/api/admin/roles/" + helper, OFFICE_IP, req("name", name, "dataScope", "ALL", "perms", List.of("ZJ-01", "ZJ-03", "ZJ-04"), "version", v), hC)
        .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("HIGH_RISK_PERM")).andExpect(jsonPath("$.perms[0]").value("ZJ-04"));
    postJson("/api/admin/roles/" + helper, OFFICE_IP, req("name", name, "dataScope", "ALL", "perms", List.of("ZJ-01"), "version", v), hC)
        .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("HIGH_RISK_PERM")).andExpect(jsonPath("$.perms[0]").value("ZJ-03"));
    long roles = count("SELECT COUNT(*) FROM role");
    postJson("/api/admin/roles", OFFICE_IP, req("name", uniq("偷偷"), "dataScope", "ALL", "perms", List.of("KH-01", "XT-01")), hC)
        .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("HIGH_RISK_PERM"));
    assertThat(perms(helper)).containsExactly("ZJ-01", "ZJ-03");
    assertThat(version(helper)).isEqualTo(v);
    assertThat(count("SELECT COUNT(*) FROM role")).isEqualTo(roles);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action <> '越权·★'")).isEqualTo(audits);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '越权·★'")).as("绕过页面的 ★ 请求被拒另记\"越权·★\"：同一个人、接口、结果一分钟一条（StarRefusalAuditTest）").isEqualTo(stars0 + 2);
    // 只动非 ★：可以（★ 的 ZJ-03 原样保留）
    postJson("/api/admin/roles/" + helper, OFFICE_IP, req("name", name, "dataScope", "ALL", "perms", List.of("ZJ-01", "ZJ-02", "ZJ-03"), "version", v), hC)
        .andExpect(status().isOk());
    assertThat(perms(helper)).containsExactly("ZJ-01", "ZJ-02", "ZJ-03");
  }

  @Test
  @DisplayName("XT-06 通知模板是 ★（V8，PR #19 运维安全审查 🟡1）：有 XT-01 的非超管把 XT-06 加进角色、新建带 XT-06 的角色 → 403 HIGH_RISK_PERM，角色、权限点、版本、审计都没变；库里和代码里 XT-06 都是 ★；超管能加")
  void XT06_是星号只有超管能分() throws Exception {
    assertThat(jdbc.queryForObject("SELECT high_risk FROM permission WHERE code = 'XT-06'", Integer.class)).isEqualTo(1);
    assertThat(app.crm.admin.api.Perms.BY_CODE.get("XT-06").highRisk()).isTrue();
    Staff sa1 = staff("sa", "SA1");
    Cookie saC = login(sa1, OFFICE_IP);
    long hr = createRole(saC, uniq("人事"), "ALL", "XT-01");
    Staff h1 = staff("op", "H1");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", hr, h1.id());
    Cookie hC = login(h1, OFFICE_IP);
    // 目录里 XT-06 标 ★、非超管勾不了
    boolean seen = false;
    for (JsonNode g : body(getAs("/api/admin/roles/permissions", OFFICE_IP, hC).andExpect(status().isOk()))) for (JsonNode p : g.get("perms")) {
      if (!"XT-06".equals(p.get("code").asString())) continue;
      seen = true;
      assertThat(p.get("highRisk").asBoolean()).isTrue();
      assertThat(p.get("assignable").asBoolean()).isFalse();
    }
    assertThat(seen).isTrue();
    String name = uniq("文案");
    long helper = createRole(saC, name, "ALL", "KH-01");
    int v = version(helper);
    long roles = count("SELECT COUNT(*) FROM role");
    long rp = count("SELECT COUNT(*) FROM role_permission");
    long audits = count("SELECT COUNT(*) FROM audit_log WHERE action <> '越权·★'");
    long stars0 = count("SELECT COUNT(*) FROM audit_log WHERE action = '越权·★'");
    postJson("/api/admin/roles/" + helper, OFFICE_IP, req("name", name, "dataScope", "ALL", "perms", List.of("KH-01", "XT-06"), "version", v), hC)
        .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("HIGH_RISK_PERM")).andExpect(jsonPath("$.perms[0]").value("XT-06"));
    postJson("/api/admin/roles", OFFICE_IP, req("name", uniq("偷偷"), "dataScope", "ALL", "perms", List.of("KH-01", "XT-06")), hC)
        .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("HIGH_RISK_PERM")).andExpect(jsonPath("$.perms[0]").value("XT-06"));
    assertThat(perms(helper)).containsExactly("KH-01");
    assertThat(version(helper)).isEqualTo(v);
    assertThat(count("SELECT COUNT(*) FROM role")).isEqualTo(roles);
    assertThat(count("SELECT COUNT(*) FROM role_permission")).isEqualTo(rp);
    assertThat(count("SELECT COUNT(*) FROM role_permission WHERE perm_code = 'XT-06' AND role_id = ?", helper)).isZero();
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action <> '越权·★'")).isEqualTo(audits);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '越权·★'")).as("绕过页面的 ★ 请求被拒另记\"越权·★\"：同一个人、接口、结果一分钟一条（StarRefusalAuditTest）").isEqualTo(stars0 + 2);
    // 超管照样能加
    postJson("/api/admin/roles/" + helper, OFFICE_IP, req("name", name, "dataScope", "ALL", "perms", List.of("KH-01", "XT-06"), "version", v,
        "reason", "给文案改通知模板", "confirm", true), saC).andExpect(status().isOk());
    assertThat(perms(helper)).containsExactly("KH-01", "XT-06");
  }

  @Test
  @DisplayName("新建、编辑角色的校验：一次报出全部问题（名称、数据范围、权限点）；同名 409；作废的 SP-06、不认识的编号拒绝；原因必填、二次确认；预置角色不能改名；被拒都没建出、没改、不记审计")
  void 角色校验() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Cookie saC = login(sa1, OFFICE_IP);
    long roles = count("SELECT COUNT(*) FROM role");
    long audits = count("SELECT COUNT(*) FROM audit_log");
    postJson("/api/admin/roles", OFFICE_IP, req("name", " ", "dataScope", "SOME", "perms", List.of()), saC).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("ROLE_INVALID_INPUT")).andExpect(jsonPath("$.fields.name").exists()).andExpect(jsonPath("$.fields.dataScope").exists())
        .andExpect(jsonPath("$.fields.perms").value("至少勾一个权限点"));
    postJson("/api/admin/roles", OFFICE_IP, req("name", uniq("x"), "dataScope", "ALL", "perms", List.of("SP-06", "ZZ-99")), saC)
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.fields.perms").value("不认识的权限点：SP-06、ZZ-99"));
    postJson("/api/admin/roles", OFFICE_IP, req("name", "财务", "dataScope", "ALL", "perms", List.of("ZJ-01")), saC).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("ROLE_NAME_EXISTS"));
    postJson("/api/admin/roles", OFFICE_IP, req("name", uniq("y"), "dataScope", "ALL", "perms", List.of("ZJ-01"), "reason", ""), saC)
        .andExpect(jsonPath("$.code").value("REASON_REQUIRED"));
    postJson("/api/admin/roles", OFFICE_IP, req("name", uniq("y"), "dataScope", "ALL", "perms", List.of("ZJ-01"), "confirm", false), saC)
        .andExpect(jsonPath("$.code").value("CONFIRM_REQUIRED"));
    long fn = roleId("fn");
    int v = version(fn);
    List<String> fnPerms = perms(fn);
    postJson("/api/admin/roles/" + fn, OFFICE_IP, req("name", "财务2", "dataScope", "ALL", "perms", fnPerms, "version", v), saC)
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PRESET_NAME"));
    assertThat(count("SELECT COUNT(*) FROM role")).isEqualTo(roles);
    assertThat(version(fn)).isEqualTo(v);
    assertThat(perms(fn)).isEqualTo(fnPerms);
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits);
    // 新建的角色能改名；改名撞上别的角色 409
    long mine = createRole(saC, uniq("临时"), "OWN", "KH-01");
    long roleAudits = count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'role' AND object_id = ?", String.valueOf(mine));
    postJson("/api/admin/roles/" + mine, OFFICE_IP, req("name", "运营", "dataScope", "OWN", "perms", List.of("KH-01"), "version", version(mine)), saC)
        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ROLE_NAME_EXISTS"));
    assertThat(jdbc.queryForObject("SELECT data_scope FROM role WHERE id = ?", String.class, mine)).isEqualTo("OWN");
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'role' AND object_id = ?", String.valueOf(mine))).isEqualTo(roleAudits);
    assertThat(roleAudits).as("新建记了一条").isEqualTo(1);
    String nn = uniq("改名后");
    postJson("/api/admin/roles/" + mine, OFFICE_IP, req("name", nn, "dataScope", "TEAM", "perms", List.of("KH-01"), "version", version(mine)), saC)
        .andExpect(status().isOk());
    assertThat(jdbc.queryForMap("SELECT name, data_scope FROM role WHERE id = ?", mine)).containsEntry("name", nn).containsEntry("data_scope", "TEAM");
  }

  @Test
  @DisplayName("禁用、恢复、改角色的接口要 XT-01：没有的员工被拒、记\"越权访问\"、对方状态不变；超管行只有超管能禁用、改角色；禁用只对在职的；恢复后能重新登录（原密码和 2FA）")
  void 禁用恢复改角色的权限和边界() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Cookie saC = login(sa1, OFFICE_IP);
    Staff f9 = staff("fn", "F9");
    Staff op = staff("op", "OP1");
    Cookie opC = login(op, OFFICE_IP);
    long denied = count("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND action = '越权访问' AND object_id = ?", op.id(), String.valueOf(f9.id()));
    for (String act : List.of("disable", "restore")) {
      postJson("/api/admin/staff/" + f9.id() + "/" + act, OFFICE_IP, req(), opC).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }
    postJson("/api/admin/staff/" + f9.id() + "/role", OFFICE_IP, req("roleId", roleId("cs")), opC).andExpect(status().isForbidden());
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND action = '越权访问' AND object_id = ?", op.id(), String.valueOf(f9.id()))).isEqualTo(denied + 3);
    assertThat(stOf(f9.id())).isEqualTo("ACTIVE");
    // 有 XT-01 的人事：超管行不能禁用、不能改角色，也不能把人改成超管
    long hr = createRole(saC, uniq("人事"), "ALL", "XT-01");
    Staff h1 = staff("op", "H1");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", hr, h1.id());
    Cookie hC = login(h1, OFFICE_IP);
    Staff sa2 = staff("sa", "SA2");
    Cookie sa2C = login(sa2, OFFICE_IP);
    long audits = count("SELECT COUNT(*) FROM audit_log WHERE action <> '越权·★'");
    long stars0 = count("SELECT COUNT(*) FROM audit_log WHERE action = '越权·★'");
    int pvSa2 = permVersion(sa2.id()), pvF9 = permVersion(f9.id());
    postJson("/api/admin/staff/" + sa2.id() + "/disable", OFFICE_IP, req(), hC).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SUPER_ADMIN_ONLY"));
    postJson("/api/admin/staff/" + sa2.id() + "/role", OFFICE_IP, req("roleId", roleId("op")), hC).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("SUPER_ADMIN_ONLY"));
    postJson("/api/admin/staff/" + f9.id() + "/role", OFFICE_IP, req("roleId", roleId("sa")), hC).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("SUPER_ADMIN_ONLY"));
    // 副作用（PR #12 测试审查 🟢1，照 AC_14_52）：状态、角色、权限版本没变，SA2 的会话还在、照常能用，审计条数没变
    assertThat(stOf(sa2.id())).isEqualTo("ACTIVE");
    assertThat(jdbc.queryForObject("SELECT role_id FROM staff WHERE id = ?", Long.class, sa2.id())).isEqualTo(roleId("sa"));
    assertThat(jdbc.queryForObject("SELECT role_id FROM staff WHERE id = ?", Long.class, f9.id())).isEqualTo(roleId("fn"));
    assertThat(permVersion(sa2.id())).isEqualTo(pvSa2);
    assertThat(permVersion(f9.id())).isEqualTo(pvF9);
    assertThat(liveSessions(sa2.id())).isEqualTo(1);
    getAs("/api/admin/me", OFFICE_IP, sa2C).andExpect(status().isOk());
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action <> '越权·★'")).isEqualTo(audits);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '越权·★'")).as("绕过页面的 ★ 请求被拒另记\"越权·★\"：同一个人、接口、结果一分钟一条（StarRefusalAuditTest）").isEqualTo(stars0 + 2);
    // 改角色：原因必填、同一个角色不算改、销售类要团队（第 2 批）
    postJson("/api/admin/staff/" + f9.id() + "/role", OFFICE_IP, req("roleId", roleId("cs"), "reason", " "), saC).andExpect(jsonPath("$.code").value("REASON_REQUIRED"));
    postJson("/api/admin/staff/" + f9.id() + "/role", OFFICE_IP, req("roleId", roleId("fn")), saC).andExpect(jsonPath("$.code").value("SAME_ROLE"));
    postJson("/api/admin/staff/" + f9.id() + "/role", OFFICE_IP, req("roleId", roleId("sl")), saC).andExpect(jsonPath("$.code").value("TEAM_REQUIRED"));
    assertThat(jdbc.queryForObject("SELECT perm_version FROM staff WHERE id = ?", Integer.class, f9.id())).isZero();
    assertThat(jdbc.queryForObject("SELECT role_id FROM staff WHERE id = ?", Long.class, f9.id())).isEqualTo(roleId("fn"));
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action <> '越权·★'")).isEqualTo(audits);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '越权·★'")).as("不是 ★ 被拒，不记\"越权·★\"").isEqualTo(stars0 + 2);
    // 禁用：原因必填；已邀请的也能禁用（crm-accept-fix#1 整体验收 🟡2 改了要求：以前这里断言"已邀请的不能禁用 409 NOT_ACTIVE"，现在能禁用、记一条禁用审计，
    // 链接作废等细节在 StaffInviteDisableTest）；禁用后再禁用 409；恢复后原密码 + 2FA 能登录
    postJson("/api/admin/staff/" + f9.id() + "/disable", OFFICE_IP, req("confirm", false), saC).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("CONFIRM_REQUIRED"));
    assertThat(stOf(f9.id())).isEqualTo("ACTIVE");
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action <> '越权·★'")).isEqualTo(audits);
    Staff inv = staff("fn", "INV1", "INVITED");
    postJson("/api/admin/staff/" + inv.id() + "/disable", OFFICE_IP, req(), saC).andExpect(status().isOk());
    assertThat(stOf(inv.id())).isEqualTo("DISABLED");
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action <> '越权·★'")).isEqualTo(audits + 1);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '禁用' AND object_id = ?", String.valueOf(inv.id()))).isOne();
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '越权·★'")).as("不是 ★ 被拒，不记\"越权·★\"").isEqualTo(stars0 + 2);
    Cookie f9C = login(f9, OFFICE_IP);
    // f9 是直接插库造的（没走邀请）：补一条用掉的邀请，表示激活过
    jdbc.update("INSERT INTO staff_invite (token_hash, staff_id, created_at, expires_at, used_at) VALUES (?, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))",
        Tokens.sha256(Tokens.newToken()), f9.id());
    postJson("/api/admin/staff/" + f9.id() + "/disable", OFFICE_IP, req(), saC).andExpect(status().isOk());
    getAs("/api/admin/me", OFFICE_IP, f9C).andExpect(status().isUnauthorized());
    long auditsDisabled = count("SELECT COUNT(*) FROM audit_log WHERE action <> '越权·★'");
    postJson("/api/admin/staff/" + f9.id() + "/disable", OFFICE_IP, req(), saC).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("NOT_ACTIVE"));
    assertThat(stOf(f9.id())).isEqualTo("DISABLED");
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action <> '越权·★'")).isEqualTo(auditsDisabled);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '越权·★'")).as("不是 ★ 被拒，不记\"越权·★\"").isEqualTo(stars0 + 2);
    getAs("/api/admin/staff/" + f9.id(), OFFICE_IP, saC).andExpect(jsonPath("$.canRestore").value(true)).andExpect(jsonPath("$.canDisable").value(false));
    postJson("/api/admin/staff/" + f9.id() + "/restore", OFFICE_IP, req("reason", "回来了"), saC).andExpect(status().isOk());
    assertThat(stOf(f9.id())).isEqualTo("ACTIVE");
    clock.advance(Duration.ofSeconds(30));
    getAs("/api/admin/me", OFFICE_IP, login(f9, OFFICE_IP)).andExpect(status().isOk());
  }

  @Test
  @DisplayName("PR #12 运维安全审查 🟢2、PR #13 产品审查 🟡2：禁用 X → 停用 X 的角色 → 详情和列表的恢复按钮灰掉（restoreBlocked）→ 恢复 X 被拒（400 ROLE_INVALID，专门的提示带角色名），X 还是已禁用、没有会话、角色和权限版本没变、不记审计；角色重新启用后能恢复")
  void 恢复时角色已停用() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Cookie saC = login(sa1, OFFICE_IP);
    long helper = createRole(saC, uniq("临时角色"), "ALL", "ZJ-01");
    Staff x = invite(saC, "X", helper);
    postJson("/api/admin/staff/" + x.id() + "/disable", OFFICE_IP, req("reason", "暂停"), saC).andExpect(status().isOk());
    postJson("/api/admin/roles/" + helper + "/disable", OFFICE_IP, req("version", version(helper)), saC).andExpect(status().isOk());
    long audits = audits();
    int pv = permVersion(x.id());
    // 恢复按钮灰掉：详情、列表都是 canRestore = false、restoreBlocked = ROLE_DISABLED（PR #13 产品审查 🟡2）
    getAs("/api/admin/staff/" + x.id(), OFFICE_IP, saC).andExpect(jsonPath("$.canRestore").value(false))
        .andExpect(jsonPath("$.restoreBlocked").value("ROLE_DISABLED"));
    getAs("/api/admin/staff", OFFICE_IP, saC).andExpect(jsonPath("$[?(@.id == " + x.id() + ")].canRestore").value(false))
        .andExpect(jsonPath("$[?(@.id == " + x.id() + ")].restoreBlocked").value("ROLE_DISABLED"));
    String roleName = jdbc.queryForObject("SELECT name FROM role WHERE id = ?", String.class, helper);
    postJson("/api/admin/staff/" + x.id() + "/restore", OFFICE_IP, req("reason", "回来了"), saC).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("ROLE_INVALID")).andExpect(jsonPath("$.reason").value("ROLE_DISABLED"))
        .andExpect(jsonPath("$.role").value(roleName))
        .andExpect(jsonPath("$.message").value("这位员工的角色「" + roleName + "」已停用，请先到「角色」页重新启用它，再来恢复"));
    assertThat(stOf(x.id())).isEqualTo("DISABLED");
    assertThat(liveSessions(x.id())).isZero();
    assertThat(jdbc.queryForObject("SELECT role_id FROM staff WHERE id = ?", Long.class, x.id())).isEqualTo(helper);
    assertThat(permVersion(x.id())).isEqualTo(pv);
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits);
    // X 还是登录不了
    postJson("/api/admin/auth/login", OFFICE_IP, Map.of("email", x.email(), "password", PASSWORD)).andExpect(status().isForbidden());
    assertThat(liveSessions(x.id())).isZero();
    // 角色重新启用后能恢复
    postJson("/api/admin/roles/" + helper + "/enable", OFFICE_IP, req("version", version(helper)), saC).andExpect(status().isOk());
    getAs("/api/admin/staff/" + x.id(), OFFICE_IP, saC).andExpect(jsonPath("$.canRestore").value(true)).andExpect(jsonPath("$.restoreBlocked").doesNotExist());
    postJson("/api/admin/staff/" + x.id() + "/restore", OFFICE_IP, req("reason", "回来了"), saC).andExpect(status().isOk());
    assertThat(stOf(x.id())).isEqualTo("ACTIVE");
  }

  @Test
  @DisplayName("PR #12 运维安全审查 🟢2 第二道：在职员工的角色是停用的（库里直接改出来的），他一个权限点都没有，调要 XT-01 的接口被拒")
  void 角色停用时没有权限点() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Cookie saC = login(sa1, OFFICE_IP);
    long hr = createRole(saC, uniq("人事"), "ALL", "XT-01", "KH-01");
    Staff h1 = staff("op", "H1");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", hr, h1.id());
    Cookie hC = login(h1, OFFICE_IP);
    getAs("/api/admin/me", OFFICE_IP, hC).andExpect(jsonPath("$.perms.length()").value(2));
    jdbc.update("UPDATE role SET status = 'DISABLED' WHERE id = ?", hr);
    getAs("/api/admin/me", OFFICE_IP, hC).andExpect(status().isOk()).andExpect(jsonPath("$.perms.length()").value(0));
    getAs("/api/admin/staff", OFFICE_IP, hC).andExpect(status().isForbidden());
    jdbc.update("UPDATE role SET status = 'ACTIVE' WHERE id = ?", hr);
    getAs("/api/admin/staff", OFFICE_IP, hC).andExpect(status().isOk());
  }

  @Test
  @DisplayName("PR #12 运维安全审查 🟢4：原因最多 500 个字（和审计表 reason 列、前端输入框同一上限，C108）：501 个字 400 REASON_TOO_LONG、什么都没改；正好 500 个字（含表情这类两个 UTF-16 单元的字）可以")
  void 原因长度上限() throws Exception {
    assertThat(jdbc.queryForObject("SELECT CHARACTER_MAXIMUM_LENGTH FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'audit_log'"
        + " AND COLUMN_NAME = 'reason'", Long.class)).as("审计表 reason 列和 Reasons.MAX 一样").isEqualTo((long) Reasons.MAX);
    Staff sa1 = staff("sa", "SA1");
    Cookie saC = login(sa1, OFFICE_IP);
    Staff f9 = staff("fn", "F9");
    login(f9, OFFICE_IP);
    long helper = createRole(saC, uniq("长原因"), "ALL", "ZJ-01");
    long other = createRole(saC, uniq("长原因2"), "ALL", "KH-01");
    // 已邀请的（重发邀请用）、已禁用的（恢复用）
    String invEmail = "inv" + System.nanoTime() + "@example.test";
    long inv = body(postJson("/api/admin/staff", OFFICE_IP, req("email", invEmail, "name", "Inv", "roleId", helper), saC).andExpect(status().isOk())).get("id").asLong();
    Staff off = staff("fn", "OFF");
    login(off, OFFICE_IP);
    postJson("/api/admin/staff/" + off.id() + "/disable", OFFICE_IP, req("reason", "停用"), saC).andExpect(status().isOk());
    String tooLong = "字".repeat(Reasons.MAX + 1);
    long audits = audits();
    long staffN = count("SELECT COUNT(*) FROM staff");
    long roleN = count("SELECT COUNT(*) FROM role");
    long mails = count("SELECT COUNT(*) FROM mail_outbox");
    long invites = count("SELECT COUNT(*) FROM staff_invite WHERE staff_id = ? AND revoked_at IS NULL", inv);
    long f9Sessions = liveSessions(f9.id());
    int pv = permVersion(f9.id());
    int v = version(helper);
    postJson("/api/admin/staff/" + f9.id() + "/disable", OFFICE_IP, req("reason", tooLong), saC).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("REASON_TOO_LONG")).andExpect(jsonPath("$.max").value(500));
    postJson("/api/admin/staff", OFFICE_IP, req("email", "long" + System.nanoTime() + "@example.test", "name", "L", "roleId", helper, "reason", tooLong), saC)
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("REASON_TOO_LONG"));
    postJson("/api/admin/roles/" + helper + "/disable", OFFICE_IP, req("version", v, "reason", tooLong), saC).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("REASON_TOO_LONG"));
    postJson("/api/admin/staff/" + f9.id() + "/reset-2fa", OFFICE_IP, req("reason", tooLong), saC).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("REASON_TOO_LONG"));
    // PR #13 测试审查 🟢2：其余带原因的接口——重发邀请、恢复、改角色、新建角色、编辑角色
    postJson("/api/admin/staff/" + inv + "/resend-invite", OFFICE_IP, req("reason", tooLong), saC).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("REASON_TOO_LONG"));
    postJson("/api/admin/staff/" + off.id() + "/restore", OFFICE_IP, req("reason", tooLong), saC).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("REASON_TOO_LONG"));
    postJson("/api/admin/staff/" + f9.id() + "/role", OFFICE_IP, req("roleId", other, "reason", tooLong), saC).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("REASON_TOO_LONG"));
    postJson("/api/admin/roles", OFFICE_IP, req("name", uniq("长原因新"), "dataScope", "ALL", "perms", List.of("ZJ-01"), "reason", tooLong), saC)
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("REASON_TOO_LONG"));
    postJson("/api/admin/roles/" + helper, OFFICE_IP, req("name", uniq("改名"), "dataScope", "OWN", "perms", List.of("ZJ-01", "ZJ-02"), "version", v, "reason", tooLong),
        saC).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("REASON_TOO_LONG"));
    // 副作用：F9 的会话还在、权限版本没变、角色没变；已邀请的链接没作废、没多发信；已禁用的还是已禁用；没多出角色；角色名、范围、权限点没变
    assertThat(liveSessions(f9.id())).isEqualTo(f9Sessions);
    assertThat(permVersion(f9.id())).isEqualTo(pv);
    assertThat(jdbc.queryForObject("SELECT role_id FROM staff WHERE id = ?", Long.class, f9.id())).isNotEqualTo(other);
    assertThat(count("SELECT COUNT(*) FROM staff_invite WHERE staff_id = ? AND revoked_at IS NULL", inv)).isEqualTo(invites);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox")).as("被拒不发信（邀请、安全提醒）").isEqualTo(mails);
    assertThat(stOf(off.id())).isEqualTo("DISABLED");
    assertThat(count("SELECT COUNT(*) FROM role")).isEqualTo(roleN);
    assertThat(jdbc.queryForMap("SELECT data_scope, version FROM role WHERE id = ?", helper)).containsEntry("data_scope", "ALL").containsEntry("version", (long) v);
    assertThat(jdbc.queryForList("SELECT perm_code FROM role_permission WHERE role_id = ?", String.class, helper)).containsExactly("ZJ-01");
    // 副作用：F9 还在职、2FA 没重置，没多出员工，角色没停用，审计条数没变
    assertThat(stOf(f9.id())).isEqualTo("ACTIVE");
    assertThat(jdbc.queryForObject("SELECT totp_reset_at IS NULL FROM staff WHERE id = ?", Boolean.class, f9.id())).isTrue();
    assertThat(count("SELECT COUNT(*) FROM staff")).isEqualTo(staffN);
    assertThat(jdbc.queryForObject("SELECT status FROM role WHERE id = ?", String.class, helper)).isEqualTo("ACTIVE");
    assertThat(version(helper)).isEqualTo(v);
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits);
    // 正好 500 个字可以（前后空白不算；表情在 Java 里占两个单元，按字算是 1 个）
    String max = "  " + "😀".repeat(10) + "字".repeat(Reasons.MAX - 10) + "  ";
    postJson("/api/admin/staff/" + f9.id() + "/disable", OFFICE_IP, req("reason", max), saC).andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT reason FROM audit_log WHERE action = '禁用' AND object_id = ? ORDER BY id DESC LIMIT 1", String.class,
        String.valueOf(f9.id()))).isEqualTo(max.strip());
  }
}
