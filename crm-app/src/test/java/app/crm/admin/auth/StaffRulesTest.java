package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.common.error.BizException;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * Amos 12-10 定的两条默认（PR #13 之后单独一个 PR）：
 * ② 查重不算"邀请已作废"的记录：同一邮箱新建生成新记录、旧记录保留；
 * ③ 带 ★ 权限点的角色只有超管能分给员工（新建、改角色、恢复）；谁都不能改自己的角色；不是超管不能改带 ★ 角色的数据范围。
 * 另有 PR #13 运维安全审查 🟢5：服务器命令的 --operator 限长，被拒也一定记审计。被拒的都核对副作用（状态、角色、会话、发信、审计条数）。
 */
class StaffRulesTest extends AdminTestSupport {
  @Autowired
  StaffService staffService;
  @Autowired
  Reset2faService reset2fa;
  @Autowired
  OpsController opsController;

  @Autowired
  StaffAuthRepo staffRepo;

  String opsToken() {
    return opsController.tokenForTests();
  }

  org.springframework.test.web.servlet.ResultActions postOps(String path, String token, Map<String, Object> body) throws Exception {
    return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path).header("X-Crm-Ops", token).contentType("application/json")
        .content(JSON.writeValueAsString(body)));
  }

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

  String col(String c, long staffId) {
    return jdbc.queryForObject("SELECT " + c + " FROM staff WHERE id = ?", String.class, staffId);
  }

  long roleOf(long staffId) {
    return jdbc.queryForObject("SELECT role_id FROM staff WHERE id = ?", Long.class, staffId);
  }

  int permVersion(long staffId) {
    return jdbc.queryForObject("SELECT perm_version FROM staff WHERE id = ?", Integer.class, staffId);
  }

  /** 直接插库造的员工补一条用掉的邀请：算激活过（能恢复） */
  void activated(long staffId) {
    jdbc.update("INSERT INTO staff_invite (token_hash, staff_id, created_at, expires_at, used_at) VALUES (?, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))",
        Tokens.sha256(Tokens.newToken()), staffId);
  }

  /** 有 XT-01、不是超管的"人事"H1（他自己的角色只有 XT-01） */
  Staff hr(Cookie saC) throws Exception {
    long hr = createRole(saC, uniq("人事"), "ALL", "XT-01");
    Staff h1 = staff("op", "H1");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", hr, h1.id());
    return h1;
  }

  // ---------------------------------------------------------------- ② 作废的邀请不算查重

  @Test
  @DisplayName("Amos 12-10 默认②：同一邮箱只有\"邀请已作废\"的旧记录 → 能新建（大小写不同也算同一邮箱），生成新记录、旧记录保留（状态、邮箱、详情都在）；邮箱被已邀请 / 在职 / 已禁用的人占着照样 409，什么都没多")
  void 作废的邀请不算查重() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Cookie saC = login(sa1, OFFICE_IP);
    Staff old = staff("sa", "VOID", "VOIDED");
    String typed = "  " + old.email().toUpperCase() + " ";
    // 邮箱还没被用来新建：详情不给 reusedBy（前端照旧写"要用请用同一邮箱新建员工"）
    getAs("/api/admin/staff/" + old.id(), OFFICE_IP, saC).andExpect(status().isOk()).andExpect(jsonPath("$.reusedBy").doesNotExist());
    long id = body(postJson("/api/admin/staff", OFFICE_IP, req("email", typed, "name", "新的", "roleId", roleId("op")), saC).andExpect(status().isOk()))
        .get("id").asLong();
    assertThat(id).isNotEqualTo(old.id());
    // 新记录：已邀请，邮箱是新输入的、小写那一列就是这个邮箱；发了邀请信
    assertThat(col("status", id)).isEqualTo("INVITED");
    assertThat(col("email_lc", id)).isEqualTo(old.email());
    assertThat(count("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'STAFF_INVITE' AND to_addr = ?", typed.strip())).isEqualTo(1);
    // 旧记录保留：还是"邀请已作废"、显示的邮箱原样，只是小写那一列换成了占位（腾出唯一索引）
    assertThat(col("status", old.id())).isEqualTo("VOIDED");
    assertThat(col("email", old.id())).isEqualTo(old.email());
    assertThat(col("email_lc", old.id())).isEqualTo("voided:" + old.id());
    getAs("/api/admin/staff/" + old.id(), OFFICE_IP, saC).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("VOIDED"))
        .andExpect(jsonPath("$.email").value(old.email()))
        // PR #14 产品审查 🟡1：按邮箱找到现在用着它的新记录，详情写"已用于新建员工「新的」（#新号）"
        .andExpect(jsonPath("$.reusedBy.id").value(id)).andExpect(jsonPath("$.reusedBy.name").value("新的"));
    getAs("/api/admin/staff/" + id, OFFICE_IP, saC).andExpect(jsonPath("$.reusedBy").doesNotExist());
    // 审计：新建员工那条写明顶替了哪条作废的记录
    assertThat(jdbc.queryForObject("SELECT JSON_EXTRACT(after_json, '$.voidedBefore') FROM audit_log WHERE action = '新建员工' AND object_id = ?", Long.class,
        String.valueOf(id))).isEqualTo(old.id());
    // 再用同一个邮箱（现在被"已邀请"的新记录占着）：409，什么都没多
    long staffN = count("SELECT COUNT(*) FROM staff");
    long mails = count("SELECT COUNT(*) FROM mail_outbox");
    long audits = count("SELECT COUNT(*) FROM audit_log");
    postJson("/api/admin/staff", OFFICE_IP, req("email", old.email(), "name", "再来", "roleId", roleId("op")), saC).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("EMAIL_EXISTS"));
    assertThat(count("SELECT COUNT(*) FROM staff")).isEqualTo(staffN);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox")).isEqualTo(mails);
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits);
    assertThat(col("email_lc", id)).isEqualTo(old.email());
    // 在职、已禁用的人占着：照样 409（只有作废的不算）
    for (String st : List.of("ACTIVE", "DISABLED")) {
      Staff holder = staff("op", "HOLD", st);
      postJson("/api/admin/staff", OFFICE_IP, req("email", holder.email(), "name", "占用", "roleId", roleId("op")), saC).andExpect(status().isConflict())
          .andExpect(jsonPath("$.code").value("EMAIL_EXISTS"));
      assertThat(col("email_lc", holder.id())).isEqualTo(holder.email());
      assertThat(col("status", holder.id())).isEqualTo(st);
    }
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox")).isEqualTo(mails);
  }

  @Test
  @DisplayName("PR #14 测试审查 🟢2：releaseVoidedEmail 只腾\"邀请已作废\"的行——对已邀请 / 在职 / 已禁用的行调用返回 false，email_lc、状态都不变")
  void 腾邮箱只认作废的行() {
    for (String st : List.of("INVITED", "ACTIVE", "DISABLED")) {
      Staff s = staff("op", "KEEP", st);
      assertThat(staffRepo.releaseVoidedEmail(s.id())).as(st).isFalse();
      assertThat(col("email_lc", s.id())).as(st).isEqualTo(s.email());
      assertThat(col("status", s.id())).as(st).isEqualTo(st);
    }
    Staff v = staff("op", "GONE", "VOIDED");
    assertThat(staffRepo.releaseVoidedEmail(v.id())).isTrue();
    assertThat(col("email_lc", v.id())).isEqualTo("voided:" + v.id());
  }

  @Test
  @DisplayName("Amos 12-10 默认②：首位超管 admin-init 也一样——邮箱只被\"邀请已作废\"的旧记录占着，建一条新的超管（已邀请），旧记录保留")
  void 首位超管_作废的邀请不算查重() {
    List<Long> others = new ArrayList<>(jdbc.queryForList("SELECT s.id FROM staff s JOIN role r ON r.id = s.role_id WHERE r.code = 'sa' AND s.status = 'ACTIVE'",
        Long.class));
    for (long o : others) jdbc.update("UPDATE staff SET status = 'DISABLED' WHERE id = ?", o);
    try {
      Staff old = staff("sa", "VSA", "VOIDED");
      Map<String, Object> r = staffService.bootstrap(old.email(), "新超管", "测试", Map.of());
      long id = ((Number) r.get("staffId")).longValue();
      assertThat(id).isNotEqualTo(old.id());
      assertThat(col("status", id)).isEqualTo("INVITED");
      assertThat(col("email_lc", id)).isEqualTo(old.email());
      assertThat(col("status", old.id())).isEqualTo("VOIDED");
      assertThat(col("email", old.id())).isEqualTo(old.email());
      jdbc.update("UPDATE staff SET status = 'VOIDED' WHERE id = ?", id);
    } finally {
      for (long o : others) jdbc.update("UPDATE staff SET status = 'ACTIVE' WHERE id = ?", o);
    }
  }

  // ---------------------------------------------------------------- ③ ★ 角色只有超管能分

  @Test
  @DisplayName("Amos 12-10 默认③：不是超管（有 XT-01 的人事 H1）不能新建员工到带 ★ 的角色、不能把人改成带 ★ 的角色、不能把人恢复到带 ★ 的角色：403 HIGH_RISK_ROLE，员工数、角色、状态、会话、权限版本、发信、审计都没变；不带 ★ 的照常；超管都能做")
  void 带星角色只有超管能分() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Cookie saC = login(sa1, OFFICE_IP);
    long star = createRole(saC, uniq("带星"), "ALL", "KH-01", "ZJ-04");
    long plain = createRole(saC, uniq("不带星"), "ALL", "KH-01");
    Staff h1 = hr(saC);
    Cookie hC = login(h1, OFFICE_IP);
    Staff t = staff("op", "T");
    login(t, OFFICE_IP);
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", plain, t.id());
    Staff d = staff("op", "D", "DISABLED");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", star, d.id());
    activated(d.id());
    // 显示：能选的角色里带 ★ 的灰掉；D 的"恢复"灰掉，原因 HIGH_RISK_ROLE；超管看都能点
    JsonNode opts = body(getAs("/api/admin/staff/roles", OFFICE_IP, hC).andExpect(status().isOk()));
    for (JsonNode o : opts) {
      if (o.get("id").asLong() == star) assertThat(o.get("highRisk").asBoolean() && !o.get("assignable").asBoolean()).isTrue();
      if (o.get("id").asLong() == plain) assertThat(!o.get("highRisk").asBoolean() && o.get("assignable").asBoolean()).isTrue();
    }
    getAs("/api/admin/staff/" + d.id(), OFFICE_IP, hC).andExpect(jsonPath("$.canRestore").value(false)).andExpect(jsonPath("$.restoreBlocked").value("HIGH_RISK_ROLE"));
    getAs("/api/admin/staff/" + d.id(), OFFICE_IP, saC).andExpect(jsonPath("$.canRestore").value(true));
    JsonNode saOpts = body(getAs("/api/admin/staff/roles", OFFICE_IP, saC));
    for (JsonNode o : saOpts) assertThat(o.get("assignable").asBoolean()).isTrue();
    // "超管"角色没有 role_permission 行，但拥有全部权限点：也算带 ★（PR #14 测试审查 🟢3，starRoles 里专门加的那一条）
    JsonNode saOpt = null;
    for (JsonNode o : saOpts) if ("sa".equals(o.get("code").asString())) saOpt = o;
    assertThat(saOpt).as("超管能选\"超管\"角色").isNotNull();
    assertThat(saOpt.get("highRisk").asBoolean()).isTrue();

    long staffN = count("SELECT COUNT(*) FROM staff");
    long mails = count("SELECT COUNT(*) FROM mail_outbox");
    long audits = count("SELECT COUNT(*) FROM audit_log");
    long tSessions = liveSessions(t.id());
    int tPv = permVersion(t.id());
    // 新建到带 ★ 的角色
    postJson("/api/admin/staff", OFFICE_IP, req("email", "star" + System.nanoTime() + "@example.test", "name", "S", "roleId", star), hC)
        .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("HIGH_RISK_ROLE")).andExpect(jsonPath("$.perms[0]").value("ZJ-04"));
    // 改成带 ★ 的角色
    postJson("/api/admin/staff/" + t.id() + "/role", OFFICE_IP, req("roleId", star), hC).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("HIGH_RISK_ROLE"));
    // 恢复到带 ★ 的角色
    postJson("/api/admin/staff/" + d.id() + "/restore", OFFICE_IP, req(), hC).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("HIGH_RISK_ROLE"));
    // 副作用：都没变
    assertThat(count("SELECT COUNT(*) FROM staff")).isEqualTo(staffN);
    assertThat(roleOf(t.id())).isEqualTo(plain);
    assertThat(permVersion(t.id())).isEqualTo(tPv);
    assertThat(liveSessions(t.id())).isEqualTo(tSessions);
    assertThat(col("status", d.id())).isEqualTo("DISABLED");
    assertThat(count("SELECT COUNT(*) FROM mail_outbox")).isEqualTo(mails);
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits);

    // 不带 ★ 的：H1 照常能新建、改角色
    long n = body(postJson("/api/admin/staff", OFFICE_IP, req("email", "plain" + System.nanoTime() + "@example.test", "name", "P", "roleId", plain), hC)
        .andExpect(status().isOk())).get("id").asLong();
    assertThat(roleOf(n)).isEqualTo(plain);
    long other = createRole(saC, uniq("也不带星"), "OWN", "KH-02");
    postJson("/api/admin/staff/" + t.id() + "/role", OFFICE_IP, req("roleId", other), hC).andExpect(status().isOk());
    assertThat(roleOf(t.id())).isEqualTo(other);
    // 超管：三件都能做
    postJson("/api/admin/staff", OFFICE_IP, req("email", "sastar" + System.nanoTime() + "@example.test", "name", "SS", "roleId", star), saC)
        .andExpect(status().isOk());
    postJson("/api/admin/staff/" + t.id() + "/role", OFFICE_IP, req("roleId", star), saC).andExpect(status().isOk());
    assertThat(roleOf(t.id())).isEqualTo(star);
    postJson("/api/admin/staff/" + d.id() + "/restore", OFFICE_IP, req(), saC).andExpect(status().isOk());
    assertThat(col("status", d.id())).isEqualTo("ACTIVE");
    // PR #14 产品审查 🟡3：T 现在在带 ★ 的角色 → 人事看详情 fromStarRole = true（弹窗提示改走后只有超管能改回来），超管看是 false；
    // 降级不拦：人事照样能把他改到不带 ★ 的角色，之后 fromStarRole = false
    getAs("/api/admin/staff/" + t.id(), OFFICE_IP, hC).andExpect(jsonPath("$.fromStarRole").value(true)).andExpect(jsonPath("$.canChangeRole").value(true));
    getAs("/api/admin/staff/" + t.id(), OFFICE_IP, saC).andExpect(jsonPath("$.fromStarRole").value(false));
    postJson("/api/admin/staff/" + t.id() + "/role", OFFICE_IP, req("roleId", plain), hC).andExpect(status().isOk());
    assertThat(roleOf(t.id())).isEqualTo(plain);
    getAs("/api/admin/staff/" + t.id(), OFFICE_IP, hC).andExpect(jsonPath("$.fromStarRole").value(false));
  }

  @Test
  @DisplayName("Amos 12-10 默认③：谁都不能改自己的角色——人事 H1 改自己（换个不带 ★ 的）403 CANNOT_CHANGE_OWN_ROLE，角色、权限版本、会话、审计都没变；详情里自己的\"改角色\"不给；别人能改他")
  void 不能改自己的角色() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Cookie saC = login(sa1, OFFICE_IP);
    Staff h1 = hr(saC);
    Cookie hC = login(h1, OFFICE_IP);
    long mine = roleOf(h1.id());
    long plain = createRole(saC, uniq("不带星"), "ALL", "KH-01");
    getAs("/api/admin/staff/" + h1.id(), OFFICE_IP, hC).andExpect(jsonPath("$.self").value(true)).andExpect(jsonPath("$.canChangeRole").value(false));
    getAs("/api/admin/staff/" + sa1.id(), OFFICE_IP, saC).andExpect(jsonPath("$.canChangeRole").value(false));
    long audits = count("SELECT COUNT(*) FROM audit_log");
    long mails = count("SELECT COUNT(*) FROM mail_outbox");
    int pv = permVersion(h1.id());
    long sessions = liveSessions(h1.id());
    postJson("/api/admin/staff/" + h1.id() + "/role", OFFICE_IP, req("roleId", plain), hC).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("CANNOT_CHANGE_OWN_ROLE"));
    assertThat(roleOf(h1.id())).isEqualTo(mine);
    assertThat(permVersion(h1.id())).isEqualTo(pv);
    assertThat(liveSessions(h1.id())).isEqualTo(sessions);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox")).isEqualTo(mails);
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits);
    // 超管来改他：可以
    getAs("/api/admin/staff/" + h1.id(), OFFICE_IP, saC).andExpect(jsonPath("$.canChangeRole").value(true));
    postJson("/api/admin/staff/" + h1.id() + "/role", OFFICE_IP, req("roleId", plain), saC).andExpect(status().isOk());
    assertThat(roleOf(h1.id())).isEqualTo(plain);
  }

  @Test
  @DisplayName("Amos 12-10 默认③：不是超管不能改带 ★ 角色的数据范围——人事 H1 把\"带星\"从全部改成名下 403 HIGH_RISK_SCOPE，范围、版本、权限点、成员的权限版本、发信、审计都没变；不带 ★ 的角色能改范围；超管能改带 ★ 的")
  void 带星角色的数据范围只有超管能改() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Cookie saC = login(sa1, OFFICE_IP);
    long star = createRole(saC, uniq("带星"), "ALL", "KH-01", "ZJ-04");
    long plain = createRole(saC, uniq("不带星"), "ALL", "KH-01");
    Staff m = staff("op", "M");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", star, m.id());
    Staff h1 = hr(saC);
    Cookie hC = login(h1, OFFICE_IP);
    String name = jdbc.queryForObject("SELECT name FROM role WHERE id = ?", String.class, star);
    int v = jdbc.queryForObject("SELECT version FROM role WHERE id = ?", Integer.class, star);
    long audits = count("SELECT COUNT(*) FROM audit_log");
    long mails = count("SELECT COUNT(*) FROM mail_outbox");
    int pv = permVersion(m.id());
    // ★ 集合不变、只改范围（以前这样能过）；顺带加一个不带 ★ 的权限点也一样被拒
    postJson("/api/admin/roles/" + star, OFFICE_IP, req("name", name, "dataScope", "OWN", "perms", List.of("KH-01", "ZJ-04"), "version", v), hC)
        .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("HIGH_RISK_SCOPE")).andExpect(jsonPath("$.fields.dataScope").exists());
    postJson("/api/admin/roles/" + star, OFFICE_IP, req("name", name, "dataScope", "TEAM", "perms", List.of("KH-01", "KH-02", "ZJ-04"), "version", v), hC)
        .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("HIGH_RISK_SCOPE"));
    assertThat(jdbc.queryForMap("SELECT data_scope, version FROM role WHERE id = ?", star)).containsEntry("data_scope", "ALL").containsEntry("version", (long) v);
    assertThat(jdbc.queryForList("SELECT perm_code FROM role_permission WHERE role_id = ? ORDER BY perm_code", String.class, star)).containsExactly("KH-01", "ZJ-04");
    assertThat(permVersion(m.id())).isEqualTo(pv);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox")).isEqualTo(mails);
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits);
    // 范围不变、只改不带 ★ 的权限点：照常可以（以前就可以）
    postJson("/api/admin/roles/" + star, OFFICE_IP, req("name", name, "dataScope", "ALL", "perms", List.of("KH-01", "KH-02", "ZJ-04"), "version", v), hC)
        .andExpect(status().isOk());
    // 不带 ★ 的角色：H1 能改范围
    String pn = jdbc.queryForObject("SELECT name FROM role WHERE id = ?", String.class, plain);
    postJson("/api/admin/roles/" + plain, OFFICE_IP, req("name", pn, "dataScope", "OWN", "perms", List.of("KH-01"), "version", 0), hC).andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT data_scope FROM role WHERE id = ?", String.class, plain)).isEqualTo("OWN");
    // 超管能改带 ★ 的
    postJson("/api/admin/roles/" + star, OFFICE_IP, req("name", name, "dataScope", "OWN", "perms", List.of("KH-01", "KH-02", "ZJ-04"), "version", v + 1), saC)
        .andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT data_scope FROM role WHERE id = ?", String.class, star)).isEqualTo("OWN");
  }

  // ---------------------------------------------------------------- PR #13 运维安全审查 🟢5：服务器命令的 --operator

  @Test
  @DisplayName("PR #13 运维安全审查 🟢5：--operator 超过 64 个字 → reset-2fa、admin-init 都 400 OPERATOR_TOO_LONG、没重置也没建人，各记一条\"拒绝·服务器命令\"；宿主机报来的被拒（经办人、原因超长）也一定记得进审计，按字截短")
  void 服务器命令经办人限长() throws Exception {
    Staff f9 = staff("fn", "F9");
    String longOp = "张".repeat(65);
    long audits = count("SELECT COUNT(*) FROM audit_log");
    long staffN = count("SELECT COUNT(*) FROM staff");
    long mails = count("SELECT COUNT(*) FROM mail_outbox");
    assertThatThrownBy(() -> reset2fa.byServerCommand(String.valueOf(f9.id()), longOp, "测试", Map.of())).isInstanceOf(BizException.class)
        .extracting(e -> ((BizException) e).code()).isEqualTo("OPERATOR_TOO_LONG");
    assertThat(jdbc.queryForObject("SELECT totp_reset_at IS NULL FROM staff WHERE id = ?", Boolean.class, f9.id())).isTrue();
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits);
    // 走接口（宿主机脚本调的那个）：被拒、记一条"拒绝·服务器命令"
    String token = opsToken();
    postOps("/internal/ops/reset-2fa", token, Map.of("staff", String.valueOf(f9.id()), "operator", longOp, "reason", "测试", "identity", Map.of("path", "ssh")))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("OPERATOR_TOO_LONG"));
    postOps("/internal/ops/bootstrap-admin", token, Map.of("email", "op" + System.nanoTime() + "@example.test", "name", "X", "operator", longOp, "identity",
        Map.of("path", "ssh"))).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("OPERATOR_TOO_LONG"));
    assertThat(jdbc.queryForObject("SELECT totp_reset_at IS NULL FROM staff WHERE id = ?", Boolean.class, f9.id())).isTrue();
    assertThat(count("SELECT COUNT(*) FROM staff")).isEqualTo(staffN);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox")).isEqualTo(mails);
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits + 2);
    List<Map<String, Object>> refused = jdbc.queryForList("SELECT actor_name, JSON_UNQUOTE(JSON_EXTRACT(extra_json, '$.command')) AS cmd,"
        + " JSON_EXTRACT(extra_json, '$.operatorTruncated') AS cut FROM audit_log WHERE action = '拒绝·服务器命令' ORDER BY id DESC LIMIT 2");
    assertThat(refused).extracting(r -> r.get("cmd")).containsExactlyInAnyOrder("reset-2fa", "admin-init");
    for (Map<String, Object> r : refused) {
      assertThat((String) r.get("actor_name")).isEqualTo("服务器命令·" + "张".repeat(64) + "…");
      assertThat(String.valueOf(r.get("cut"))).isEqualTo("true");
    }
    // 宿主机脚本报来的被拒：经办人 300 个字、原因 2000 个字，也一定写得进去（以前 actor_name 超长写审计失败，被 || true 吞掉）
    long before = count("SELECT COUNT(*) FROM audit_log");
    postOps("/internal/ops/refused", token, Map.of("command", "reset-2fa", "operator", "李".repeat(300), "why", "因".repeat(2000), "identity", Map.of("path", "ssh")))
        .andExpect(status().isOk());
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(before + 1);
    Map<String, Object> last = jdbc.queryForMap("SELECT actor_name, CHAR_LENGTH(JSON_UNQUOTE(JSON_EXTRACT(extra_json, '$.why'))) AS why_len FROM audit_log"
        + " WHERE action = '拒绝·服务器命令' ORDER BY id DESC LIMIT 1");
    assertThat((String) last.get("actor_name")).isEqualTo("服务器命令·" + "李".repeat(64) + "…");
    assertThat(((Number) last.get("why_len")).intValue()).isEqualTo(501);
    // 正好 64 个字：照常
    String op64 = "王".repeat(64);
    reset2fa.byServerCommand(String.valueOf(f9.id()), op64, "测试", Map.of());
    assertThat(jdbc.queryForObject("SELECT actor_name FROM audit_log WHERE action = '重置 2FA' AND object_id = ? ORDER BY id DESC LIMIT 1", String.class,
        String.valueOf(f9.id()))).isEqualTo("服务器命令·" + op64);
  }
}
