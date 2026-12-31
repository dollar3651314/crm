package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.admin.api.AdminContext;
import app.crm.common.error.BizException;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/** 员工页（第 1 批 C）：权限点 XT-01 / XT-09、新建员工发邀请、接受邀请（设密码 + 绑 2FA 才在职）、重发邀请、首位超管的服务器命令。 */
class StaffPageTest extends AdminTestSupport {
  private static final Pattern LINK = Pattern.compile("/invite#([A-Za-z0-9_-]{43})");

  /** 令牌从这套上下文的 bean 里拿，不读文件（PR #10 测试审查 🟡5） */
  @Autowired
  OpsController opsController;

  @Autowired
  StaffService staffService;

  @Autowired
  StaffAuthRepo repo;

  /** 新建一个角色（只有给定的权限点），返回角色号 */
  long role(String name, String... perms) {
    String n = name + System.nanoTime() % 100000;
    jdbc.update("INSERT INTO role (name, data_scope, builtin, status, created_at) VALUES (?, 'ALL', 0, 'ACTIVE', UTC_TIMESTAMP(3))", n);
    long id = jdbc.queryForObject("SELECT id FROM role WHERE name = ?", Long.class, n);
    for (String p : perms) jdbc.update("INSERT INTO role_permission (role_id, perm_code) VALUES (?, ?)", id, p);
    return id;
  }

  /** 挂在自定义角色上的在职员工 */
  Staff staffWithRole(long roleId, String name) {
    Staff s = staff("op", name);
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", roleId, s.id());
    return s;
  }

  String uniqueEmail(String p) {
    return p + System.nanoTime() + "@Example.test";
  }

  /** 最近一封邀请邮件里的令牌 */
  String inviteToken(String email) {
    var mails = mailsTo(email.toLowerCase()).isEmpty() ? mailsTo(email) : mailsTo(email.toLowerCase());
    assertThat(mails).as("邀请邮件").isNotEmpty();
    Matcher m = LINK.matcher(decoded(mails.getLast()));
    assertThat(m.find()).as("邀请邮件里有链接").isTrue();
    return m.group(1);
  }

  long count(String sql, Object... args) {
    return jdbc.queryForObject(sql, Long.class, args);
  }

  /** 发送队列清空后，模拟 SMTP 收到的全部邮件（不按收件人筛，免得大小写不同漏掉） */
  List<app.crm.notify.fake.FakeSmtp.Message> allMails() {
    sender.flush();
    return List.copyOf(SMTP.messages);
  }

  /** Redis 里会话活动键的个数（登录成功才会有） */
  int sessionKeys() {
    var keys = redis.keys("adm:act:*");
    return keys == null ? 0 : keys.size();
  }

  JsonNode create(Cookie by, String email, String name, long roleId) throws Exception {
    return body(postJson("/api/admin/staff", OFFICE_IP, Map.of("email", email, "name", name, "roleId", roleId, "reason", "新同事入职", "confirm", true), by));
  }

  @Test
  @DisplayName("AC-14-64 超管 SA1 看自己的员工详情没有\"重置 2FA\"；\"人事\"角色（有 XT-01、没有 XT-09）的 H1 看 F9 的详情也没有，调接口被拒，审计记\"越权访问\"")
  void AC_14_64_按钮和越权() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Staff f9 = staff("fn", "F9");
    Staff h1 = staffWithRole(role("人事", "XT-01"), "H1");
    Cookie saC = login(sa1, OFFICE_IP);
    Cookie hC = login(h1, OFFICE_IP);
    getAs("/api/admin/staff/" + sa1.id(), OFFICE_IP, saC).andExpect(status().isOk()).andExpect(jsonPath("$.self").value(true))
        .andExpect(jsonPath("$.canReset2fa").value(false));
    getAs("/api/admin/staff/" + f9.id(), OFFICE_IP, saC).andExpect(jsonPath("$.canReset2fa").value(true));
    getAs("/api/admin/me", OFFICE_IP, hC).andExpect(jsonPath("$.perms.length()").value(1)).andExpect(jsonPath("$.perms[0]").value("XT-01"));
    getAs("/api/admin/staff/" + f9.id(), OFFICE_IP, hC).andExpect(status().isOk()).andExpect(jsonPath("$.canReset2fa").value(false));
    long resets = count("SELECT COUNT(*) FROM audit_log WHERE action = '重置 2FA'");
    postJson("/api/admin/staff/" + f9.id() + "/reset-2fa", OFFICE_IP, Map.of("reason", "x", "confirm", true), hC).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '重置 2FA'")).as("被拒不记重置审计").isEqualTo(resets);
    var a = jdbc.queryForMap("SELECT action, extra_json FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND object_id = ?", h1.id(), String.valueOf(f9.id()));
    assertThat(a.get("action")).isEqualTo("越权访问");
    assertThat(String.valueOf(a.get("extra_json"))).contains("XT-09").contains("POST /api/admin/staff/{id}/reset-2fa");
    assertThat(jdbc.queryForObject("SELECT totp_reset_at IS NULL FROM staff WHERE id = ?", Boolean.class, f9.id())).isTrue();
  }

  @Test
  @DisplayName("PR #10 运维安全审查 🟡5：对方是超管时只有超管能重置他的 2FA——有 XT-09 的\"安全管理员\"重置超管被拒（SUPER_ADMIN_ONLY，不改库、不发邮件），详情里也不给按钮；重置普通员工照常")
  void 超管的2FA只有超管能重置() throws Exception {
    Staff sa2 = staff("sa", "SA2");
    Staff f9 = staff("fn", "F9");
    Staff s1 = staffWithRole(role("安全管理员", "XT-01", "XT-09"), "S1");
    Cookie sC = login(s1, OFFICE_IP);
    getAs("/api/admin/staff/" + sa2.id(), OFFICE_IP, sC).andExpect(status().isOk()).andExpect(jsonPath("$.canReset2fa").value(false));
    getAs("/api/admin/staff/" + f9.id(), OFFICE_IP, sC).andExpect(jsonPath("$.canReset2fa").value(true));
    sender.flush();
    SMTP.reset();
    long audits = count("SELECT COUNT(*) FROM audit_log WHERE action = '重置 2FA'");
    postJson("/api/admin/staff/" + sa2.id() + "/reset-2fa", OFFICE_IP, Map.of("reason", "x", "confirm", true), sC).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("SUPER_ADMIN_ONLY"));
    assertThat(count("SELECT COUNT(*) FROM staff WHERE id = ? AND totp_reset_at IS NULL AND totp_secret_enc IS NOT NULL", sa2.id())).isOne();
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '重置 2FA'")).isEqualTo(audits);
    assertThat(allMails()).isEmpty();
    postJson("/api/admin/staff/" + f9.id() + "/reset-2fa", OFFICE_IP, Map.of("reason", "手机丢了", "confirm", true), sC).andExpect(status().isOk());
    // 超管看超管：照常能重置
    Cookie saC = login(staff("sa", "SA1"), OFFICE_IP);
    getAs("/api/admin/staff/" + sa2.id(), OFFICE_IP, saC).andExpect(jsonPath("$.canReset2fa").value(true));
  }

  @Test
  @DisplayName("PR #10 产品审查 🟡2：员工列表和详情的 2FA 状态——重置后 24 小时内\"已重置·待重新绑定\"，满 24 小时没绑是\"重置已过期\"")
  void 重置已过期的状态() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Staff f9 = staff("fn", "F9");
    Cookie saC = login(sa1, OFFICE_IP);
    postJson("/api/admin/staff/" + f9.id() + "/reset-2fa", OFFICE_IP, Map.of("reason", "手机丢了", "confirm", true), saC).andExpect(status().isOk());
    clock.set(T0.plus(Duration.ofHours(24)).minusSeconds(1));
    getAs("/api/admin/staff/" + f9.id(), OFFICE_IP, login(sa1, OFFICE_IP)).andExpect(jsonPath("$.resetPending").value(true))
        .andExpect(jsonPath("$.resetExpired").value(false));
    clock.set(T0.plus(Duration.ofHours(24)));
    Cookie c = login(sa1, OFFICE_IP);
    getAs("/api/admin/staff/" + f9.id(), OFFICE_IP, c).andExpect(jsonPath("$.resetPending").value(false)).andExpect(jsonPath("$.resetExpired").value(true))
        .andExpect(jsonPath("$.has2fa").value(false));
    JsonNode row = null;
    for (JsonNode r : body(getAs("/api/admin/staff", OFFICE_IP, c))) if (r.get("id").asLong() == f9.id()) row = r;
    assertThat(row).isNotNull();
    assertThat(row.get("resetExpired").asBoolean()).isTrue();
    assertThat(row.get("resetPending").asBoolean()).isFalse();
    getAs("/api/admin/staff/" + sa1.id(), OFFICE_IP, c).andExpect(jsonPath("$.resetPending").value(false)).andExpect(jsonPath("$.resetExpired").value(false));
  }

  @Test
  @DisplayName("R-31-01 没有 XT-01 的财务打开员工页接口被拒、记\"越权访问\"；超管的\"我是谁\"返回全部 67 个权限点")
  void 员工页要XT01() throws Exception {
    Staff f1 = staff("fn", "F1");
    Staff sa1 = staff("sa", "SA1");
    Cookie fC = login(f1, OFFICE_IP);
    getAs("/api/admin/staff", OFFICE_IP, fC).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
    assertThat(jdbc.queryForList("SELECT action FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ?", String.class, f1.id())).containsExactly("越权访问");
    getAs("/api/admin/me", OFFICE_IP, fC).andExpect(jsonPath("$.perms").isArray());
    JsonNode me = body(getAs("/api/admin/me", OFFICE_IP, fC));
    assertThat(me.get("perms").toString()).contains("ZJ-01").contains("XT-08").doesNotContain("XT-01").doesNotContain("XT-09");
    getAs("/api/admin/me", OFFICE_IP, login(sa1, OFFICE_IP)).andExpect(jsonPath("$.perms.length()").value(67));
  }

  @Test
  @DisplayName("AC-14-55 F9 已邀请、设了密码还没绑 2FA：密码登录被拒、调后台接口 401，仍是\"已邀请\"；绑好 2FA 才在职，之后能登录；链接再点提示\"已激活，请登录\"")
  void AC_14_55_没绑2FA不在职() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Cookie saC = login(sa1, OFFICE_IP);
    String email = uniqueEmail("f9");
    long id = create(saC, email, "F9", roleId("fn")).get("id").asLong();
    assertThat(jdbc.queryForObject("SELECT status FROM staff WHERE id = ?", String.class, id)).isEqualTo("INVITED");
    String token = inviteToken(email);
    postJson("/api/admin/auth/invite/check", OFFICE_IP, Map.of("token", token)).andExpect(status().isOk()).andExpect(jsonPath("$.name").value("F9"))
        .andExpect(jsonPath("$.passwordSet").value(false));
    postJson("/api/admin/auth/invite/password", OFFICE_IP, Map.of("token", token, "password", "onlyletters")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("PASSWORD_WEAK"));
    assertThat(count("SELECT COUNT(*) FROM staff WHERE id = ? AND password_hash IS NULL AND status = 'INVITED'", id)).as("弱密码没存").isOne();
    JsonNode sec = body(postJson("/api/admin/auth/invite/password", OFFICE_IP, Map.of("token", token, "password", PASSWORD)).andExpect(status().isOk()));
    byte[] secret = Reset2faTest.base32(sec.get("manualKey").asString());
    // 设了密码、没绑 2FA：密码登录被拒，没有会话，调后台接口 401
    int keysBefore = sessionKeys();
    var refused = postJson("/api/admin/auth/login", OFFICE_IP, Map.of("email", email, "password", PASSWORD)).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("NOT_ACTIVE")).andExpect(jsonPath("$.reason").value("INVITED")).andReturn();
    // 被拒的登录没有副作用：不下发 Cookie、不建会话（库里没有、Redis 里没有活动键）、不出登录票据（PR #10 测试审查 🟡2）
    assertThat(refused.getResponse().getHeaders("Set-Cookie")).isEmpty();
    assertThat(count("SELECT COUNT(*) FROM admin_session WHERE staff_id = ?", id)).isZero();
    assertThat(count("SELECT COUNT(*) FROM admin_login_ticket WHERE staff_id = ?", id)).isZero();
    assertThat(sessionKeys()).isEqualTo(keysBefore);
    getAs("/api/admin/me", OFFICE_IP).andExpect(status().isUnauthorized());
    getAs("/api/admin/staff", OFFICE_IP).andExpect(status().isUnauthorized());
    assertThat(jdbc.queryForObject("SELECT status FROM staff WHERE id = ?", String.class, id)).isEqualTo("INVITED");
    // 绑 2FA：码不对不激活
    postJson("/api/admin/auth/invite/confirm", OFFICE_IP, Map.of("token", token, "code", wrongCode(secret))).andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value("BAD_TOTP"));
    assertThat(jdbc.queryForObject("SELECT status FROM staff WHERE id = ?", String.class, id)).isEqualTo("INVITED");
    postJson("/api/admin/auth/invite/confirm", OFFICE_IP, Map.of("token", token, "code", code(secret))).andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT status FROM staff WHERE id = ?", String.class, id)).isEqualTo("ACTIVE");
    postJson("/api/admin/auth/invite/check", OFFICE_IP, Map.of("token", token)).andExpect(status().isConflict())
        .andExpect(jsonPath("$.message").value("已激活，请登录"));
    clock.advance(Duration.ofSeconds(30));
    Cookie c = login(new Staff(id, email, secret, "F9"), OFFICE_IP);
    getAs("/api/admin/me", OFFICE_IP, c).andExpect(status().isOk()).andExpect(jsonPath("$.staffId").value(id));
    assertThat(jdbc.queryForList("SELECT action FROM audit_log WHERE object_type = 'staff' AND object_id = ? ORDER BY id", String.class, String.valueOf(id)))
        .containsExactly("新建员工", "登录失败", "接受邀请"); // 中间那条是"已邀请"时用密码登录被拒（NOT_ACTIVE）
    assertThat(jdbc.queryForObject("SELECT high_risk FROM audit_log WHERE object_type = 'staff' AND object_id = ? AND action = '新建员工'", Boolean.class, String.valueOf(id))).isTrue();
  }

  @Test
  @DisplayName("AC-14-54 邀请发出 72 小时后链接过期；SA1 重发后旧链接作废、新链接能激活")
  void AC_14_54_过期和重发() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Cookie saC = login(sa1, OFFICE_IP);
    String email = uniqueEmail("f9b");
    long id = create(saC, email, "F9", roleId("fn")).get("id").asLong();
    String old = inviteToken(email);
    clock.set(T0.plus(Duration.ofHours(72)).minusSeconds(1));
    postJson("/api/admin/auth/invite/check", OFFICE_IP, Map.of("token", old)).andExpect(status().isOk());
    clock.set(T0.plus(Duration.ofHours(72)));
    postJson("/api/admin/auth/invite/check", OFFICE_IP, Map.of("token", old)).andExpect(status().isGone())
        .andExpect(jsonPath("$.message").value("邀请已过期，请联系超管重发"));
    // 过期的令牌也设不了密码：410，库里密码仍是空的（PR #10 测试审查 🟡3）
    postJson("/api/admin/auth/invite/password", OFFICE_IP, Map.of("token", old, "password", PASSWORD)).andExpect(status().isGone())
        .andExpect(jsonPath("$.code").value("INVITE_EXPIRED"));
    assertThat(count("SELECT COUNT(*) FROM staff WHERE id = ? AND password_hash IS NULL", id)).isOne();
    saC = login(sa1, OFFICE_IP);
    getAs("/api/admin/staff/" + id, OFFICE_IP, saC).andExpect(jsonPath("$.canResendInvite").value(true));
    postJson("/api/admin/staff/" + id + "/resend-invite", OFFICE_IP, Map.of("reason", "过期了", "confirm", true), saC).andExpect(status().isOk());
    String fresh = inviteToken(email);
    assertThat(fresh).isNotEqualTo(old);
    // 重发的邀请信也写角色名（第 1 批 D3b：以前重发时角色是空的）
    String roleName = jdbc.queryForObject("SELECT r.name FROM staff s JOIN role r ON r.id = s.role_id WHERE s.id = ?", String.class, id);
    var resent = mailsTo(email.toLowerCase()).isEmpty() ? mailsTo(email) : mailsTo(email.toLowerCase());
    assertThat(decoded(resent.getLast())).contains("（角色：" + roleName + "）");
    postJson("/api/admin/auth/invite/check", OFFICE_IP, Map.of("token", old)).andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("INVITE_INVALID"));
    postJson("/api/admin/auth/invite/password", OFFICE_IP, Map.of("token", old, "password", PASSWORD)).andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("INVITE_INVALID"));
    assertThat(count("SELECT COUNT(*) FROM staff WHERE id = ? AND password_hash IS NULL", id)).as("作废的令牌设不了密码").isOne();
    JsonNode sec = body(postJson("/api/admin/auth/invite/password", OFFICE_IP, Map.of("token", fresh, "password", PASSWORD)).andExpect(status().isOk()));
    byte[] secret = Reset2faTest.base32(sec.get("manualKey").asString());
    // 作废的旧令牌拿对的码去绑也不行：404，仍是"已邀请"（PR #10 测试审查 🟡3）
    postJson("/api/admin/auth/invite/confirm", OFFICE_IP, Map.of("token", old, "code", code(secret))).andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("INVITE_INVALID"));
    assertThat(jdbc.queryForObject("SELECT status FROM staff WHERE id = ?", String.class, id)).isEqualTo("INVITED");
    postJson("/api/admin/auth/invite/confirm", OFFICE_IP, Map.of("token", fresh, "code", code(secret))).andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT status FROM staff WHERE id = ?", String.class, id)).isEqualTo("ACTIVE");
  }

  @Test
  @DisplayName("AC-14-02 新建员工邮箱和已有的只差大小写 → \"邮箱已存在\"、不发邀请；原因必填；\"人事\"不能给超管角色，也选不到销售类角色")
  void AC_14_02_新建员工的拦截() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Staff f1 = staff("fn", "F1");
    Staff h1 = staffWithRole(role("人事", "XT-01"), "H1");
    Cookie saC = login(sa1, OFFICE_IP);
    Cookie hC = login(h1, OFFICE_IP);
    sender.flush();
    SMTP.reset();
    long staffN = count("SELECT COUNT(*) FROM staff");
    long inviteN = count("SELECT COUNT(*) FROM staff_invite");
    long createdN = count("SELECT COUNT(*) FROM audit_log WHERE action = '新建员工'");
    // 每个被拒的请求之后都核对：没多员工、没多邀请、没发任何邮件、没记"新建员工"（PR #10 测试审查 🟡2）
    Runnable nothingHappened = () -> {
      assertThat(count("SELECT COUNT(*) FROM staff")).as("员工数").isEqualTo(staffN);
      assertThat(count("SELECT COUNT(*) FROM staff_invite")).as("邀请数").isEqualTo(inviteN);
      assertThat(allMails()).as("被拒后不发任何邮件（不按收件人大小写筛）").isEmpty();
      assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '新建员工'")).as("新建员工审计").isEqualTo(createdN);
    };
    postJson("/api/admin/staff", OFFICE_IP, Map.of("email", f1.email().toUpperCase(), "name", "X", "roleId", roleId("fn"), "reason", "r", "confirm", true), saC)
        .andExpect(status().isConflict()).andExpect(jsonPath("$.message").value("邮箱已存在"));
    nothingHappened.run();
    postJson("/api/admin/staff", OFFICE_IP, Map.of("email", uniqueEmail("x"), "name", "X", "roleId", roleId("fn"), "reason", " ", "confirm", true), saC)
        .andExpect(jsonPath("$.code").value("REASON_REQUIRED"));
    nothingHappened.run();
    postJson("/api/admin/staff", OFFICE_IP, Map.of("email", uniqueEmail("y"), "name", "Y", "roleId", roleId("sa"), "reason", "r", "confirm", true), hC)
        .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SUPER_ADMIN_ONLY"));
    nothingHappened.run();
    postJson("/api/admin/staff", OFFICE_IP, Map.of("email", uniqueEmail("z"), "name", "Z", "roleId", roleId("sl"), "reason", "r", "confirm", true), saC)
        .andExpect(jsonPath("$.code").value("TEAM_REQUIRED"));
    nothingHappened.run();
    List<String> hRoles = body(getAs("/api/admin/staff/roles", OFFICE_IP, hC)).findValuesAsString("code");
    // 第 5 批团队（V43）上线后销售类角色可选（带 needsTeam，新建要带团队，见 TeamScopeTest）；"超管"仍只有超管看得到
    assertThat(hRoles).contains("fn", "cs", "sl", "slm").doesNotContain("sa");
    assertThat(body(getAs("/api/admin/staff/roles", OFFICE_IP, saC)).findValuesAsString("code")).contains("sa");
  }

  private String opsToken() {
    return opsController.tokenForTests();
  }

  private org.springframework.test.web.servlet.ResultActions ops(String path, Map<String, ?> body) throws Exception {
    return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path).header("X-Crm-Ops", opsToken())
        .contentType("application/json").content(JSON.writeValueAsString(body)));
  }

  @Test
  @DisplayName("首位超管（crm admin-init）：有在职超管就拒绝；没有时建\"已邀请\"的超管、返回链接、高危审计记服务器登录身份；同一邮箱或换邮箱再执行都作废所有没激活的超管旧链接；邮箱被占用时什么都不动；激活后就是超管，其余\"已邀请\"的超管行作废（之后正常邀请的不受影响）")
  void 首位超管() throws Exception {
    Map<String, String> id = Map.of("path", "ssh-key", "loginUser", "amos", "loginUid", "1000", "sshKeyFingerprint", "SHA256:x");
    staff("sa", "SA0");
    String email = uniqueEmail("boss");
    long staffN = count("SELECT COUNT(*) FROM staff");
    long inviteN = count("SELECT COUNT(*) FROM staff_invite");
    ops("/internal/ops/bootstrap-admin", Map.of("email", email, "name", "Amos", "operator", "Amos", "identity", id)).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("SUPER_ADMIN_EXISTS"));
    // 被拒没有副作用：没建这个邮箱的员工、没多邀请（PR #10 测试审查 🟡2）
    assertThat(count("SELECT COUNT(*) FROM staff WHERE email_lc = ?", email.toLowerCase())).isZero();
    assertThat(count("SELECT COUNT(*) FROM staff")).isEqualTo(staffN);
    assertThat(count("SELECT COUNT(*) FROM staff_invite")).isEqualTo(inviteN);
    // 没有在职超管（把测试库里已有的都停掉；用例结束时在 finally 里恢复，别的用例还要用）
    List<Long> stopped = jdbc.queryForList("SELECT id FROM staff WHERE status = 'ACTIVE' AND role_id = ?", Long.class, roleId("sa"));
    try {
      jdbc.update("UPDATE staff SET status = 'DISABLED' WHERE status = 'ACTIVE' AND role_id = ?", roleId("sa"));
      firstAdminFlow(email, id, inviteN);
    } finally {
      for (long sid : stopped) jdbc.update("UPDATE staff SET status = 'ACTIVE' WHERE id = ?", sid);
    }
  }

  @Test
  @DisplayName("首位超管（crm-prod-loadtest-flow#1 ①）：在职超管只有压测账号（@loadtest.invalid，压测没收尾）→ 409 LOADTEST_ADMIN_ACTIVE、提示先 crm loadtest finish，什么都不建；"
      + "还有真超管在职 → 照旧 SUPER_ADMIN_EXISTS")
  void 首位超管_只有压测账号在职() throws Exception {
    Map<String, String> id = Map.of("path", "ssh-key", "loginUser", "amos", "loginUid", "1000", "sshKeyFingerprint", "SHA256:x");
    // 本用例造的员工（SA0、压测账号）结束时删掉，不增加本类的留行
    app.crm.arch.LeftoverRowsGuard.Marks marks = app.crm.arch.TestRows.mark();
    staff("sa", "SA0");
    String email = uniqueEmail("boss-lt");
    long staffN = count("SELECT COUNT(*) FROM staff");
    long inviteN = count("SELECT COUNT(*) FROM staff_invite");
    List<Long> stopped = jdbc.queryForList("SELECT id FROM staff WHERE status = 'ACTIVE' AND role_id = ?", Long.class, roleId("sa"));
    try {
      jdbc.update("UPDATE staff SET status = 'DISABLED' WHERE status = 'ACTIVE' AND role_id = ?", roleId("sa"));
      String lt = "lt-admin-" + System.nanoTime() + "@loadtest.invalid";
      jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at) VALUES (?, ?, '压测管理员', ?, 'ACTIVE', 'x', UTC_TIMESTAMP())",
          lt, lt, roleId("sa"));
      ops("/internal/ops/bootstrap-admin", Map.of("email", email, "name", "Amos", "operator", "Amos", "identity", id)).andExpect(status().isConflict())
          .andExpect(jsonPath("$.code").value("LOADTEST_ADMIN_ACTIVE"))
          .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("crm loadtest finish")));
      assertThat(count("SELECT COUNT(*) FROM staff WHERE email_lc = ?", email.toLowerCase())).isZero();
      assertThat(count("SELECT COUNT(*) FROM staff_invite")).isEqualTo(inviteN);
      // 压测账号之外还有真超管在职：照旧"已经有在职超管"
      jdbc.update("UPDATE staff SET status = 'ACTIVE' WHERE id = ?", stopped.get(0));
      ops("/internal/ops/bootstrap-admin", Map.of("email", email, "name", "Amos", "operator", "Amos", "identity", id)).andExpect(status().isConflict())
          .andExpect(jsonPath("$.code").value("SUPER_ADMIN_EXISTS"));
      assertThat(count("SELECT COUNT(*) FROM staff")).isEqualTo(staffN + 1);
    } finally {
      for (long sid : stopped) jdbc.update("UPDATE staff SET status = 'ACTIVE' WHERE id = ?", sid);
      app.crm.arch.TestRows.deleteSince(marks);
    }
  }

  private void firstAdminFlow(String email, Map<String, String> id, long inviteN) throws Exception {
    ops("/internal/ops/bootstrap-admin", Map.of("email", email, "name", "Amos", "identity", id)).andExpect(jsonPath("$.code").value("OPERATOR_REQUIRED"));
    assertThat(count("SELECT COUNT(*) FROM staff WHERE email_lc = ?", email.toLowerCase())).isZero();
    assertThat(count("SELECT COUNT(*) FROM staff_invite")).isEqualTo(inviteN);
    JsonNode r = body(ops("/internal/ops/bootstrap-admin", Map.of("email", email, "name", "Amos", "operator", "Amos", "identity", id)).andExpect(status().isOk()));
    long sid = r.get("staffId").asLong();
    String link1 = r.get("link").asString();
    assertThat(link1).startsWith("http://127.0.0.1:8081/admin/invite#");
    assertThat(mailsTo(email.toLowerCase())).as("链接只打印在终端上，不发邮件").isEmpty();
    var a = jdbc.queryForMap("SELECT actor_name, action, high_risk, extra_json FROM audit_log WHERE object_type = 'staff' AND object_id = ? ORDER BY id DESC LIMIT 1", String.valueOf(sid));
    assertThat(a.get("actor_name")).isEqualTo("服务器命令·Amos");
    assertThat(a.get("action")).isEqualTo("首位超管·新建");
    assertThat(a.get("high_risk")).isEqualTo(true);
    assertThat(String.valueOf(a.get("extra_json"))).contains("amos");
    // 同一个邮箱再执行一次：旧链接作废
    String link2 = body(ops("/internal/ops/bootstrap-admin", Map.of("email", email, "name", "Amos", "operator", "Amos", "identity", id))).get("link").asString();
    String t1 = link1.substring(link1.indexOf('#') + 1);
    String t2 = link2.substring(link2.indexOf('#') + 1);
    postJson("/api/admin/auth/invite/check", OFFICE_IP, Map.of("token", t1)).andExpect(jsonPath("$.code").value("INVITE_INVALID"));
    // 换一个邮箱再执行：别的"已邀请、没激活"超管的旧链接也作废（链接漏了，激活前重跑一次就作废，PR #10 运维安全复审 🟡N1）
    String other = uniqueEmail("boss-other");
    String link3 = body(ops("/internal/ops/bootstrap-admin", Map.of("email", other, "name", "Amos2", "operator", "Amos", "identity", id)).andExpect(status().isOk()))
        .get("link").asString();
    String t3 = link3.substring(link3.indexOf('#') + 1);
    postJson("/api/admin/auth/invite/check", OFFICE_IP, Map.of("token", t2)).andExpect(jsonPath("$.code").value("INVITE_INVALID"));
    postJson("/api/admin/auth/invite/check", OFFICE_IP, Map.of("token", t3)).andExpect(status().isOk());
    assertThat(String.valueOf(jdbc.queryForObject("SELECT after_json FROM audit_log WHERE object_type = 'staff' AND action = '首位超管·新建' AND object_id = ?",
        String.class, String.valueOf(count("SELECT id FROM staff WHERE email_lc = ?", other.toLowerCase()))))).contains("\"revokedOldLinks\": 1");
    // 回到原来的邮箱再执行一次：t3 也作废，用新链接激活
    String link4 = body(ops("/internal/ops/bootstrap-admin", Map.of("email", email, "name", "Amos", "operator", "Amos", "identity", id))).get("link").asString();
    String t4 = link4.substring(link4.indexOf('#') + 1);
    postJson("/api/admin/auth/invite/check", OFFICE_IP, Map.of("token", t3)).andExpect(jsonPath("$.code").value("INVITE_INVALID"));
    postJson("/api/admin/auth/invite/password", OFFICE_IP, Map.of("token", t2, "password", PASSWORD)).andExpect(status().isNotFound());
    assertThat(count("SELECT COUNT(*) FROM staff WHERE email_lc = ? AND password_hash IS NULL AND status = 'INVITED'", email.toLowerCase()))
        .as("作废的链接设不了密码").isOne();
    // 邮箱已被普通员工占用：409 EMAIL_EXISTS，而且什么都没动——邀请中的超管链接 t4 照样能用，没多出邀请、员工、"首位超管"审计（PR #11 测试审查 🟡B）
    String taken = uniqueEmail("taken");
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, created_at) VALUES (?, ?, 'T', ?, 'ACTIVE', NOW())", taken, taken.toLowerCase(), roleId("fn"));
    long staffN = count("SELECT COUNT(*) FROM staff");
    long inviteN2 = count("SELECT COUNT(*) FROM staff_invite");
    long revokedN = count("SELECT COUNT(*) FROM staff_invite WHERE revoked_at IS NOT NULL");
    long bootAudits = count("SELECT COUNT(*) FROM audit_log WHERE action = '首位超管·新建'");
    ops("/internal/ops/bootstrap-admin", Map.of("email", taken, "name", "Amos", "operator", "Amos", "identity", id)).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("EMAIL_EXISTS"));
    postJson("/api/admin/auth/invite/check", OFFICE_IP, Map.of("token", t4)).andExpect(status().isOk());
    assertThat(count("SELECT COUNT(*) FROM staff")).isEqualTo(staffN);
    assertThat(count("SELECT COUNT(*) FROM staff_invite")).isEqualTo(inviteN2);
    assertThat(count("SELECT COUNT(*) FROM staff_invite WHERE revoked_at IS NOT NULL")).as("没有作废任何链接").isEqualTo(revokedN);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '首位超管·新建'")).isEqualTo(bootAudits);
    JsonNode sec = body(postJson("/api/admin/auth/invite/password", OFFICE_IP, Map.of("token", t4, "password", PASSWORD)));
    byte[] secret = Reset2faTest.base32(sec.get("manualKey").asString());
    postJson("/api/admin/auth/invite/confirm", OFFICE_IP, Map.of("token", t4, "code", code(secret))).andExpect(status().isOk());
    clock.advance(Duration.ofSeconds(30));
    Cookie amosC = login(new Staff(sid, email, secret, "Amos"), OFFICE_IP);
    getAs("/api/admin/me", OFFICE_IP, amosC).andExpect(jsonPath("$.superAdmin").value(true));
    // 首位超管激活后：换邮箱重跑留下的另一个"已邀请"超管行作废——单独的状态"邀请已作废"（VOIDED，不算已禁用；Amos 12-10 按默认），
    // 记高危审计（PR #11 运维安全复审 🟢3）
    long otherId = count("SELECT id FROM staff WHERE email_lc = ?", other.toLowerCase());
    assertThat(jdbc.queryForObject("SELECT status FROM staff WHERE id = ?", String.class, otherId)).isEqualTo("VOIDED");
    var voided = jdbc.queryForMap("SELECT actor_id, high_risk, reason FROM audit_log WHERE action = '首位超管·作废其余邀请' AND object_id = ?",
        String.valueOf(otherId));
    assertThat(((Number) voided.get("actor_id")).longValue()).isEqualTo(sid);
    assertThat(voided.get("high_risk")).isEqualTo(true);
    assertThat(voided.get("reason")).isEqualTo("首位超管激活时自动作废");
    assertThat(count("SELECT COUNT(*) FROM staff_invite WHERE staff_id = ? AND used_at IS NULL AND revoked_at IS NULL", otherId)).isZero();
    // 详情显示作废的原因、时间、经办人；没有恢复、重发、禁用、改角色的按钮
    getAs("/api/admin/staff/" + otherId, OFFICE_IP, amosC).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("VOIDED"))
        .andExpect(jsonPath("$.voided.reason").value("首位超管激活时自动作废")).andExpect(jsonPath("$.voided.by").value("Amos"))
        .andExpect(jsonPath("$.voided.at").isNotEmpty()).andExpect(jsonPath("$.canRestore").value(false))
        .andExpect(jsonPath("$.canResendInvite").value(false)).andExpect(jsonPath("$.canDisable").value(false))
        .andExpect(jsonPath("$.canChangeRole").value(false));
    // 列表里也是"邀请已作废"、每行的按钮标志都是 false（宽屏列表行里的按钮按它显示）；Amos 自己是最后一个在职超管，没有禁用、改角色
    getAs("/api/admin/staff", OFFICE_IP, amosC).andExpect(status().isOk())
        .andExpect(jsonPath("$[?(@.id == " + otherId + ")].status").value("VOIDED"))
        .andExpect(jsonPath("$[?(@.id == " + otherId + ")].canRestore").value(false))
        .andExpect(jsonPath("$[?(@.id == " + otherId + ")].canResendInvite").value(false))
        .andExpect(jsonPath("$[?(@.id == " + otherId + ")].canChangeRole").value(false))
        .andExpect(jsonPath("$[?(@.id == " + sid + ")].lastSuperAdmin").value(true))
        .andExpect(jsonPath("$[?(@.id == " + sid + ")].canDisable").value(false))
        .andExpect(jsonPath("$[?(@.id == " + sid + ")].canChangeRole").value(false));
    // 被作废的这一行不能恢复、不能重发、不能禁用、不能改角色（接口也拒，INVITE_VOIDED），状态不变、不记审计（PR #11 产品复审 🟡2③、Amos 12-10）
    long audits = count("SELECT COUNT(*) FROM audit_log");
    long invites0 = count("SELECT COUNT(*) FROM staff_invite WHERE staff_id = ?", otherId);
    for (String act : List.of("restore", "resend-invite", "disable")) {
      postJson("/api/admin/staff/" + otherId + "/" + act, OFFICE_IP, Map.of("reason", "试一下", "confirm", true), amosC).andExpect(status().isConflict())
          .andExpect(jsonPath("$.code").value("INVITE_VOIDED"));
    }
    postJson("/api/admin/staff/" + otherId + "/role", OFFICE_IP, Map.of("roleId", roleId("fn"), "reason", "试一下", "confirm", true), amosC)
        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("INVITE_VOIDED"));
    assertThatThrownBy(() -> staffService.restore(saCtx(sid), otherId, "试恢复", true)).isInstanceOfSatisfying(BizException.class,
        e -> assertThat(e.code()).isEqualTo("INVITE_VOIDED"));
    assertThat(jdbc.queryForObject("SELECT status FROM staff WHERE id = ?", String.class, otherId)).isEqualTo("VOIDED");
    assertThat(jdbc.queryForObject("SELECT role_id FROM staff WHERE id = ?", Long.class, otherId)).isEqualTo(roleId("sa"));
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits);
    assertThat(count("SELECT COUNT(*) FROM staff_invite WHERE staff_id = ?", otherId)).isEqualTo(invites0);
    // 已经有在职超管了：再执行被拒，b2 没建出来、没多邀请
    String b2 = uniqueEmail("b2");
    long invites = count("SELECT COUNT(*) FROM staff_invite");
    ops("/internal/ops/bootstrap-admin", Map.of("email", b2, "name", "B", "operator", "Amos", "identity", id))
        .andExpect(jsonPath("$.code").value("SUPER_ADMIN_EXISTS"));
    assertThat(count("SELECT COUNT(*) FROM staff WHERE email_lc = ?", b2.toLowerCase())).isZero();
    assertThat(count("SELECT COUNT(*) FROM staff_invite")).isEqualTo(invites);
    assertThat(allMails()).noneMatch(m -> m.to().toString().toLowerCase().contains(b2.toLowerCase()));
    // 已有在职超管时正常邀请的超管：X 激活不作废同时邀请的 Y（只有"首位超管激活"才清理）
    String x = uniqueEmail("sa-x");
    String y = uniqueEmail("sa-y");
    long xId = create(amosC, x, "X", roleId("sa")).get("id").asLong();
    long yId = create(amosC, y, "Y", roleId("sa")).get("id").asLong();
    String tx = inviteToken(x);
    String ty = inviteToken(y);
    byte[] xs = Reset2faTest.base32(body(postJson("/api/admin/auth/invite/password", OFFICE_IP, Map.of("token", tx, "password", PASSWORD))).get("manualKey").asString());
    postJson("/api/admin/auth/invite/confirm", OFFICE_IP, Map.of("token", tx, "code", code(xs))).andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT status FROM staff WHERE id = ?", String.class, xId)).isEqualTo("ACTIVE");
    assertThat(jdbc.queryForObject("SELECT status FROM staff WHERE id = ?", String.class, yId)).isEqualTo("INVITED");
    postJson("/api/admin/auth/invite/check", OFFICE_IP, Map.of("token", ty)).andExpect(status().isOk());
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '首位超管·作废其余邀请' AND object_id = ?", String.valueOf(yId))).isZero();
  }

  private static AdminContext saCtx(long id) {
    return new AdminContext(id, "SA", "sa@example.test", "sa", java.util.Set.of(), OFFICE_IP, "h", false);
  }

  @Test
  @DisplayName("恢复（已禁用 → 在职）：从没激活过的员工（没用掉过邀请链接）不能恢复，状态不变、不记审计；激活过再被禁用的能恢复；没禁用的回 NOT_DISABLED；生产代码里把员工改成在职的只有 activate、restore 两处（PR #11 产品复审 🟡2③）")
  void 恢复只认激活过的() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Cookie saC = login(sa1, OFFICE_IP);
    AdminContext ctx = saCtx(sa1.id());
    // ① 邀请了、设了密码、没绑 2FA，然后被禁用：不能恢复
    String e1 = uniqueEmail("never");
    long never = create(saC, e1, "N1", roleId("fn")).get("id").asLong();
    postJson("/api/admin/auth/invite/password", OFFICE_IP, Map.of("token", inviteToken(e1), "password", PASSWORD)).andExpect(status().isOk());
    jdbc.update("UPDATE staff SET status = 'DISABLED' WHERE id = ?", never);
    long audits = count("SELECT COUNT(*) FROM audit_log WHERE action = '恢复'");
    // 错误码必须是 NEVER_ACTIVATED：服务层的 everActivated 被拿掉时，会落到 SQL 那一层报 STATE_CHANGED，这里就失败
    //（服务层和 SQL 层各有自己能抓到的断言，PR #11 测试复审 🟢3）
    assertThatThrownBy(() -> staffService.restore(ctx, never, "回来上班", true)).isInstanceOfSatisfying(BizException.class,
        e -> assertThat(e.code()).isEqualTo("NEVER_ACTIVATED"));
    assertThat(jdbc.queryForObject("SELECT status FROM staff WHERE id = ?", String.class, never)).isEqualTo("DISABLED");
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '恢复'")).isEqualTo(audits);
    // 绕过服务层直接调 SQL 也不行（双保险）
    assertThat(repo.restore(never)).isFalse();
    assertThat(jdbc.queryForObject("SELECT status FROM staff WHERE id = ?", String.class, never)).isEqualTo("DISABLED");
    // ② 激活过、再被禁用：能恢复，记高危审计
    String e2 = uniqueEmail("back");
    long back = create(saC, e2, "B1", roleId("fn")).get("id").asLong();
    String t = inviteToken(e2);
    byte[] secret = Reset2faTest.base32(body(postJson("/api/admin/auth/invite/password", OFFICE_IP, Map.of("token", t, "password", PASSWORD))).get("manualKey").asString());
    postJson("/api/admin/auth/invite/confirm", OFFICE_IP, Map.of("token", t, "code", code(secret))).andExpect(status().isOk());
    jdbc.update("UPDATE staff SET status = 'DISABLED' WHERE id = ?", back);
    staffService.restore(ctx, back, "回来上班", true);
    assertThat(jdbc.queryForObject("SELECT status FROM staff WHERE id = ?", String.class, back)).isEqualTo("ACTIVE");
    assertThat(jdbc.queryForObject("SELECT high_risk FROM audit_log WHERE action = '恢复' AND object_id = ? ORDER BY id DESC LIMIT 1", Boolean.class,
        String.valueOf(back))).isTrue();
    // ③ 没禁用的不用恢复
    assertThatThrownBy(() -> staffService.restore(ctx, back, "x", true)).isInstanceOfSatisfying(BizException.class,
        e -> assertThat(e.code()).isEqualTo("NOT_DISABLED"));
    // ⑤ 原因必填、要勾二次确认：被拒时状态不变、不写审计
    jdbc.update("UPDATE staff SET status = 'DISABLED' WHERE id = ?", back);
    long audits5 = count("SELECT COUNT(*) FROM audit_log WHERE action = '恢复'");
    assertThatThrownBy(() -> staffService.restore(ctx, back, " ", true)).isInstanceOfSatisfying(BizException.class,
        e -> assertThat(e.code()).isEqualTo("REASON_REQUIRED"));
    assertThatThrownBy(() -> staffService.restore(ctx, back, null, true)).isInstanceOfSatisfying(BizException.class,
        e -> assertThat(e.code()).isEqualTo("REASON_REQUIRED"));
    assertThatThrownBy(() -> staffService.restore(ctx, back, "回来上班", false)).isInstanceOfSatisfying(BizException.class,
        e -> assertThat(e.code()).isEqualTo("CONFIRM_REQUIRED"));
    assertThat(jdbc.queryForObject("SELECT status FROM staff WHERE id = ?", String.class, back)).isEqualTo("DISABLED");
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '恢复'")).isEqualTo(audits5);
    // ⑥ 超管行（激活过、被禁用）只有超管能恢复：有 XT-01 的非超管被拒 403 SUPER_ADMIN_ONLY，状态不变、不写审计；超管能恢复
    String e3 = uniqueEmail("sa-back");
    long saBack = create(saC, e3, "SB1", roleId("sa")).get("id").asLong();
    String t3 = inviteToken(e3);
    // 顺带：给"已邀请"的超管重发邀请也只有超管能做（StaffService.resend 的同类判断以前没有测试，删了也不会被发现）
    AdminContext notSaEarly = new AdminContext(back, "B1", e2, "fn", java.util.Set.of("XT-01"), OFFICE_IP, "h2", false);
    long invitesBefore = count("SELECT COUNT(*) FROM staff_invite WHERE staff_id = ?", saBack);
    assertThatThrownBy(() -> staffService.resend(notSaEarly, saBack, "再发一次", true)).isInstanceOfSatisfying(BizException.class,
        e -> assertThat(e.code()).isEqualTo("SUPER_ADMIN_ONLY"));
    assertThat(count("SELECT COUNT(*) FROM staff_invite WHERE staff_id = ?", saBack)).isEqualTo(invitesBefore);
    assertThat(inviteToken(e3)).isEqualTo(t3);
    byte[] secret3 = Reset2faTest.base32(body(postJson("/api/admin/auth/invite/password", OFFICE_IP, Map.of("token", t3, "password", PASSWORD))).get("manualKey").asString());
    postJson("/api/admin/auth/invite/confirm", OFFICE_IP, Map.of("token", t3, "code", code(secret3))).andExpect(status().isOk());
    jdbc.update("UPDATE staff SET status = 'DISABLED' WHERE id = ?", saBack);
    AdminContext notSa = new AdminContext(back, "B1", e2, "fn", java.util.Set.of("XT-01"), OFFICE_IP, "h2", false);
    assertThat(notSa.superAdmin()).isFalse();
    assertThatThrownBy(() -> staffService.restore(notSa, saBack, "回来上班", true)).isInstanceOfSatisfying(BizException.class, e -> {
      assertThat(e.code()).isEqualTo("SUPER_ADMIN_ONLY");
      assertThat(e.status()).isEqualTo(403);
    });
    assertThat(jdbc.queryForObject("SELECT status FROM staff WHERE id = ?", String.class, saBack)).isEqualTo("DISABLED");
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '恢复'")).isEqualTo(audits5);
    staffService.restore(ctx, saBack, "回来上班", true);
    assertThat(jdbc.queryForObject("SELECT status FROM staff WHERE id = ?", String.class, saBack)).isEqualTo("ACTIVE");
    // ④ 以后加"恢复"接口必须走 restore：生产代码里把员工改成在职的 SQL 只有 activate、restore 两处
    // 只认改 staff 表的（第 5 批 B5-1 PR #90 审查：以前按全仓找任何表的 status = 'ACTIVE'，方案版本、链路额度版本也被算进来）；
    // 先把 Java 里 "..." + "..." 拼接的字符串接起来，再在同一句 SQL 里找 UPDATE staff … SET / , [别名.]status = 'ACTIVE'
    Pattern staffActive = Pattern.compile("UPDATE\\s+staff\\b[^\";]*?(?:SET|,)\\s*(?:\\w+\\.)?status\\s*=\\s*'ACTIVE'", Pattern.CASE_INSENSITIVE);
    // 反例：这些仍要算进来（红）；别的表不算
    for (String bad : List.of("UPDATE staff SET status = 'ACTIVE' WHERE id = ?", "UPDATE staff s SET s.name = ?, s.status = 'ACTIVE' WHERE s.id = ?",
        "update staff set failed_count = 0, status='ACTIVE' where id = ?")) {
      assertThat(staffActive.matcher(bad).find()).as(bad).isTrue();
    }
    for (String ok : List.of("UPDATE plan_version SET status = 'ACTIVE' WHERE id = ?", "UPDATE staff_invite SET status = 'ACTIVE'",
        "SELECT COUNT(*) FROM staff s WHERE s.status = 'ACTIVE'")) {
      assertThat(staffActive.matcher(ok).find()).as(ok).isFalse();
    }
    List<String> hits = new java.util.ArrayList<>();
    try (var files = java.nio.file.Files.walk(java.nio.file.Path.of("src/main/java"))) {
      for (var f : files.filter(x -> x.toString().endsWith(".java")).toList()) {
        String src = java.nio.file.Files.readString(f).replaceAll("\"\\s*\\+\\s*\"", "");
        var m = staffActive.matcher(src);
        while (m.find()) hits.add(f.getFileName().toString());
      }
    }
    assertThat(hits).containsExactly("StaffAuthRepo.java", "StaffAuthRepo.java");
  }

  @Test
  @DisplayName("证书快到期（crm update 调 /internal/ops/cert-expiry）：发安全类提醒给 SECURITY_ALERT_EMAILS，24 小时最多一封；域名不合法 400；令牌不对 404（PR #10 运维安全审查 🟡④）")
  void 证书到期提醒() throws Exception {
    jdbc.update("DELETE FROM mail_outbox WHERE kind = 'CERT_EXPIRY'");
    sender.flush();
    SMTP.reset();
    Map<String, String> req = Map.of("domain", "crm.example.test", "notAfter", "notAfter=Dec 20 08:00:00 2026 GMT");
    ops("/internal/ops/cert-expiry", req).andExpect(status().isOk()).andExpect(jsonPath("$.sent").value(2)).andExpect(jsonPath("$.throttled").value(false));
    assertThat(mailsTo("alert1@example.test")).singleElement().satisfies(m -> assertThat(decoded(m)).contains("crm.example.test").contains("Dec 20"));
    // 同一天再调：不再发
    clock.advance(Duration.ofHours(23));
    ops("/internal/ops/cert-expiry", req).andExpect(jsonPath("$.sent").value(0)).andExpect(jsonPath("$.throttled").value(true));
    assertThat(allMails()).hasSize(2);
    // 过了 24 小时：再提醒一次
    clock.advance(Duration.ofHours(1).plusSeconds(1));
    ops("/internal/ops/cert-expiry", req).andExpect(jsonPath("$.sent").value(2));
    assertThat(allMails()).hasSize(4);
    ops("/internal/ops/cert-expiry", Map.of("domain", "a b; rm", "notAfter", "x")).andExpect(status().isBadRequest());
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/internal/ops/cert-expiry").header("X-Crm-Ops", "wrong")
        .contentType("application/json").content(JSON.writeValueAsString(req))).andExpect(status().isNotFound());
    assertThat(allMails()).hasSize(4);
  }

  @Test
  @DisplayName("磁盘（crm update 调 /internal/ops/disk，B6-7）：70% 写一条中级提醒发 SECURITY_ALERT_EMAILS，69% 自动关；路径、百分比不合法 400；令牌不对 404")
  void 磁盘用量上报() throws Exception {
    String clean = "DELETE FROM mt_alert WHERE open_key LIKE 'MON:MON_DISK:/opt/b67-disk%'";
    jdbc.update(clean);
    jdbc.update("DELETE FROM mail_outbox WHERE kind = 'MONITOR_ALERT'");
    jdbc.update("DELETE FROM monitor_count WHERE kind LIKE 'MON_DISK:/opt/b67-disk%'");
    // 邮件名额行带 GATE: 前缀：不删的话同一 UTC 小时在同一个库里第二次跑，名额挡住了信（问题索引 #113；crm-gate-clean#1 机器检查 MonitorCountCleanupTest）
    jdbc.update("DELETE FROM monitor_count WHERE kind LIKE 'GATE:MON_DISK:/opt/b67-disk%'");
    try {
      ops("/internal/ops/disk", Map.of("path", "/opt/b67-disk", "usedPercent", 70)).andExpect(status().isOk()).andExpect(jsonPath("$.over").value(true));
      assertThat(jdbc.queryForList("SELECT status FROM mt_alert WHERE open_key = 'MON:MON_DISK:/opt/b67-disk'", String.class)).containsExactly("OPEN");
      assertThat(jdbc.queryForList("SELECT to_addr FROM mail_outbox WHERE kind = 'MONITOR_ALERT' ORDER BY to_addr", String.class))
          .containsExactly("alert1@example.test", "alert2@example.test");
      ops("/internal/ops/disk", Map.of("path", "/opt/b67-disk", "usedPercent", 69)).andExpect(jsonPath("$.over").value(false));
      assertThat(jdbc.queryForList("SELECT status FROM mt_alert WHERE open_key = 'MON:MON_DISK:/opt/b67-disk'", String.class)).containsExactly("ACK");
      ops("/internal/ops/disk", Map.of("path", "/opt/b67-disk; rm", "usedPercent", 70)).andExpect(status().isBadRequest());
      ops("/internal/ops/disk", Map.of("path", "/opt/b67-disk", "usedPercent", 101)).andExpect(status().isBadRequest());
      mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/internal/ops/disk").header("X-Crm-Ops", "wrong")
          .contentType("application/json").content("{\"path\":\"/opt/b67-disk\",\"usedPercent\":90}")).andExpect(status().isNotFound());
      assertThat(jdbc.queryForList("SELECT status FROM mt_alert WHERE open_key = 'MON:MON_DISK:/opt/b67-disk'", String.class)).containsExactly("ACK");
    } finally {
      jdbc.update(clean);
      jdbc.update("DELETE FROM mail_outbox WHERE kind = 'MONITOR_ALERT'");
      jdbc.update("DELETE FROM monitor_count WHERE kind LIKE 'MON_DISK:/opt/b67-disk%'");
      jdbc.update("DELETE FROM monitor_count WHERE kind LIKE 'GATE:MON_DISK:/opt/b67-disk%'");
    }
  }

  @Test
  @DisplayName("夜间任务链入口（crm nightly --from-timer）：记一条\"系统·定时器\"审计、回 5 步的名字，拉起一轮链（异步）；没有服务器命令令牌一律 404")
  void 夜间任务链入口() throws Exception {
    ops("/internal/ops/nightly", Map.of("identity", Map.of("path", "timer", "invocationId", "abc"))).andExpect(status().isOk())
        .andExpect(jsonPath("$.tasks.length()").value(5)).andExpect(jsonPath("$.tasks[1]").value("日结"));
    // 拉起的那一轮在调度线程上跑：等它做完，免得和后面的用例同时跑
    assertThat(opsController.lastKickForTests()).isNotNull();
    opsController.lastKickForTests().get(60, java.util.concurrent.TimeUnit.SECONDS);
    nightlyMailsCleanup();
    var a = jdbc.queryForMap("SELECT actor_type, actor_name, category, extra_json FROM audit_log WHERE action = '夜间任务链' ORDER BY id DESC LIMIT 1");
    assertThat(a.get("actor_name")).isEqualTo("系统·定时器");
    assertThat(a.get("category")).isEqualTo("系统");
    assertThat(String.valueOf(a.get("extra_json"))).contains("abc");
    String nightly = "SELECT COUNT(*) FROM audit_log WHERE action IN ('夜间任务链', '拒绝·服务器命令')";
    long audits = count(nightly);
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/internal/ops/nightly").header("X-Crm-Ops", "wrong")
        .contentType("application/json").content("{}")).andExpect(status().isNotFound());
    // 令牌不对：不跑、不记审计（PR #10 测试审查 🟡2；按动作计数，不数整张表，C80）
    assertThat(count(nightly)).isEqualTo(audits);
  }

  /** 链在这套上下文里跑过一轮（库里别的用例留下没结的天）可能发了夜间链提醒：删掉，免得后面数安全类邮件的用例多数到 */
  void nightlyMailsCleanup() {
    jdbc.update("DELETE FROM mail_outbox WHERE kind IN ('NIGHTLY_ALERT', 'MONITOR_ALERT') AND status = 'PENDING'");
  }

  @Test
  @DisplayName("crm nightly status / rerun（13.9）：status 回 5 步；rerun 经办人\"服务器命令·姓名\"+ 登录身份记审计、从第 3 步重跑；没填 --operator、--from 0 / 6 / 没填、日期不对 → 400 并记\"拒绝·服务器命令\"；前面没完成 → 409 不记拒绝")
  void 夜间任务链状态和重跑() throws Exception {
    // 随机日子要早于测试时钟最早的值（TestClockConfig 2026-12-09，测试里没有更早的 set）：2020-01-01 + 2000 天 = 2025-06-23 为止。
    // 原来 + 3000 天能落到 2028 年，比上下文时钟晚就成了"还没过完"（NIGHTLY_NOT_DUE），CI 上偶发红
    java.time.LocalDate d = java.time.LocalDate.of(2020, 1, 1).plusDays(System.nanoTime() % 2000);
    java.sql.Date sd = java.sql.Date.valueOf(d);
    java.time.LocalDateTime t = java.time.LocalDateTime.of(2020, 1, 1, 0, 0);
    jdbc.update("INSERT INTO nightly_run (server_day, step, status, attempt, started_utc, ended_utc) VALUES (?, 1, 'DONE', 1, ?, ?), (?, 2, 'DONE', 1, ?, ?),"
        + " (?, 3, 'FAILED', 1, ?, ?)", sd, t, t, sd, t, t, sd, t, t);
    // 第 ① 步做完的标记（B6-2 起第 ③ 步真对账，只在整天补拉完成标记对得上后比；这一天 MT5 没有成交，对出来"一致 0、差异 0"）
    jdbc.update("INSERT INTO settle_run (server_day, refill_deals, refill_pages, refill_last_partial, refill_done_utc) VALUES (?, 0, 1, 1, ?)"
        + " ON DUPLICATE KEY UPDATE refill_done_utc = VALUES(refill_done_utc), refill_last_partial = 1", sd, t);
    Map<String, String> idn = Map.of("path", "ssh-key", "loginUser", "amos", "loginUid", "1000", "sshKeyFingerprint", "SHA256:n");
    ops("/internal/ops/nightly/status", Map.of("day", d.toString())).andExpect(status().isOk()).andExpect(jsonPath("$.steps.length()").value(5))
        .andExpect(jsonPath("$.steps[2].status").value("FAILED")).andExpect(jsonPath("$.steps[3].status").doesNotExist());
    ops("/internal/ops/nightly/status", Map.of("day", "2020-13-01")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("NIGHTLY_BAD_DAY"));

    String refused = "SELECT COUNT(*) FROM audit_log WHERE action = '拒绝·服务器命令' AND extra_json LIKE '%nightly rerun%'";
    long r0 = count(refused);
    ops("/internal/ops/nightly/rerun", Map.of("day", d.toString(), "from", 3, "identity", idn)).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("OPERATOR_REQUIRED"));
    ops("/internal/ops/nightly/rerun", Map.of("day", d.toString(), "from", 0, "operator", "Amos", "identity", idn)).andExpect(jsonPath("$.code").value("NIGHTLY_BAD_STEP"));
    ops("/internal/ops/nightly/rerun", Map.of("day", d.toString(), "from", 6, "operator", "Amos", "identity", idn)).andExpect(jsonPath("$.code").value("NIGHTLY_BAD_STEP"));
    ops("/internal/ops/nightly/rerun", Map.of("day", d.toString(), "operator", "Amos", "identity", idn)).andExpect(jsonPath("$.code").value("NIGHTLY_BAD_STEP"));
    ops("/internal/ops/nightly/rerun", Map.of("day", "21-01-2020", "from", 3, "operator", "Amos", "identity", idn)).andExpect(jsonPath("$.code").value("NIGHTLY_BAD_DAY"));
    assertThat(count(refused)).as("5 次不合格各记一条拒绝").isEqualTo(r0 + 5);
    ops("/internal/ops/nightly/rerun", Map.of("day", d.toString(), "from", 4, "operator", "Amos", "identity", idn)).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("NIGHTLY_EARLIER_NOT_DONE"));
    assertThat(count(refused)).as("409 不算命令不合格，不记拒绝").isEqualTo(r0 + 5);

    ops("/internal/ops/nightly/rerun", Map.of("day", d.toString(), "from", 3, "operator", "Amos", "identity", idn)).andExpect(status().isOk())
        .andExpect(jsonPath("$.steps[0].status").value("DONE")).andExpect(jsonPath("$.steps[2].status").value("PENDING"))
        .andExpect(jsonPath("$.steps[2].operator").value("服务器命令·Amos"));
    var a = jdbc.queryForMap("SELECT actor_type, actor_name, extra_json FROM audit_log WHERE action = '夜间任务链·重跑' AND object_id = ? ORDER BY id DESC LIMIT 1", d.toString());
    assertThat(a.get("actor_type")).isEqualTo("SERVER_CMD");
    assertThat(a.get("actor_name")).isEqualTo("服务器命令·Amos");
    assertThat(String.valueOf(a.get("extra_json"))).contains("SHA256:n");
    // 重跑后拉起一轮（异步）：第 ③④⑤ 步接着做完（⑤ 是 B6-7 的核对），①② 不重做
    opsController.lastKickForTests().get(60, java.util.concurrent.TimeUnit.SECONDS);
    nightlyMailsCleanup();
    assertThat(jdbc.queryForList("SELECT CONCAT(step, ':', status, ':', attempt) FROM nightly_run WHERE server_day = ? ORDER BY step", String.class, sd))
        .containsExactly("1:DONE:1", "2:DONE:1", "3:DONE:2", "4:DONE:1", "5:DONE:1");
  }

  @Test
  @DisplayName("PR #8 运维安全复审 🟡4：同一 IPv6 /48 里换 /64 地址，每分钟合计 100 次后直接拒（不再给新的 /64 建键）")
  void 按48汇总限次() throws Exception {
    for (int i = 0; i < 100; i++) {
      postJson("/api/admin/auth/login", "2001:db8:1:" + Integer.toHexString(i) + "::1", Map.of("email", "nobody@example.test", "password", "x"))
          .andExpect(status().isUnauthorized());
    }
    long keysBefore = redis.keys("rl:login:2001*").size();
    postJson("/api/admin/auth/login", "2001:db8:1:ffff::1", Map.of("email", "nobody@example.test", "password", "x")).andExpect(status().isTooManyRequests());
    assertThat(redis.keys("rl:login:2001*").size()).isEqualTo(keysBefore);
    // 别的 /48 不受影响
    postJson("/api/admin/auth/login", "2001:db8:2::1", Map.of("email", "nobody@example.test", "password", "x")).andExpect(status().isUnauthorized());
    assertThat((long) redis.keys("rl:login:2001*").size()).as("别的 /48 照常计数（建了自己的键）").isGreaterThan(keysBefore);
  }

  @org.springframework.beans.factory.annotation.Autowired
  @org.springframework.beans.factory.annotation.Qualifier("requestMappingHandlerMapping")
  org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping mappings;

  @Test
  @DisplayName("技术方案 8.2：/api/admin/** 的每个接口（登录那几个除外）都声明了权限点或\"登录即可\"，声明的权限点都在 31 的总表里；权限点总表和库一致")
  void 每个后台接口都声明了权限点() {
    int n = 0;
    for (var e : mappings.getHandlerMethods().entrySet()) {
      var paths = e.getKey().getPatternValues();
      if (paths.stream().noneMatch(p -> p.startsWith("/api/admin/")) || paths.stream().allMatch(p -> p.startsWith("/api/admin/auth/"))) continue;
      java.util.List<String> d = AdminInterceptor.declared(e.getValue());
      assertThat(d).as(paths.toString()).isNotNull();
      // 声明了多个（任一即可）时每个都要在总表里
      for (String p : d) assertThat(app.crm.admin.api.Perms.CODES).as(paths.toString()).contains(p);
      n++;
    }
    assertThat(n).isGreaterThanOrEqualTo(7);
    Map<String, Boolean> db = new java.util.LinkedHashMap<>();
    jdbc.query("SELECT code, high_risk FROM permission", rs -> {
      db.put(rs.getString(1), rs.getBoolean(2));
    });
    assertThat(PermissionCatalogCheck.problems(db)).isEmpty();
    db.put("ZZ-99", false);
    db.put("XT-09", false);
    assertThat(PermissionCatalogCheck.problems(db)).containsExactly("XT-09 的 ★ 和代码不一致", "代码里没有 ZZ-99");
  }
}
