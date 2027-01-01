package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * crm-accept-fix#2（crm-accept-fix#1 遗留 B，Amos 定方案 A）：已邀请、从没激活过的员工被禁用后，可以用同一个邮箱重新邀请。
 * 新建员工（和服务器命令建首位超管）时，按邮箱找到的旧记录是"已禁用、从没激活过"（没用掉过邀请、没绑过 2FA、没登录过）的，
 * 把它的 email_lc 换成占位 disabled:员工号、腾出唯一索引，再插新记录；旧记录保留（仍是已禁用、显示邮箱原样、审计可查）。
 * 激活过又被禁用的照旧占着邮箱（409 EMAIL_EXISTS）。同邮箱两次新建排在邮箱锁上，只成功一次（闸门用例，不靠睡）。
 * 按邮箱取员工的地方（登录、服务器命令重置 2FA、首位超管、详情"已用于新建"）都走 {@link StaffAuthRepo#byEmail}，占位没有 @，只会取到在用的那条。
 */
@org.junit.jupiter.api.extension.ExtendWith(app.crm.arch.TestRows.CleanupAfterClass.class)
class StaffReinviteTest extends ConcurrencySupport {
  @Autowired
  StaffService staffService;
  @Autowired
  InviteService invites;
  @Autowired
  StaffAuthRepo staffRepo;
  @Autowired
  Reset2faService reset2fa;

  @AfterEach
  void tearDown() {
    pool.shutdownNow();
  }

  /** 超管用这个邮箱建一位员工（发邀请），返回 {员工号, 邀请令牌} */
  Object[] invite(Cookie by, String email, String name, String roleCode) throws Exception {
    long id = body(postJson("/api/admin/staff", OFFICE_IP, req("email", email, "name", name, "roleId", roleId(roleCode)), by).andExpect(status().isOk()))
        .get("id").asLong();
    java.util.regex.Matcher m = java.util.regex.Pattern.compile("/invite#([A-Za-z0-9_-]{43})").matcher(decoded(mailsTo(email.strip()).getLast()));
    assertThat(m.find()).isTrue();
    return new Object[] {id, m.group(1)};
  }

  /** 接受邀请：设密码、拿对的码绑 2FA，返回 2FA 密钥 */
  byte[] activate(String token) {
    byte[] secret = Reset2faTest.base32(invites.setPassword(token, PASSWORD, OFFICE_IP).manualKey());
    invites.confirm(token, code(secret), OFFICE_IP);
    return secret;
  }

  String col(String c, long id) {
    return jdbc.queryForObject("SELECT " + c + " FROM staff WHERE id = ?", String.class, id);
  }

  void disable(Cookie by, long id, String reason) throws Exception {
    postJson("/api/admin/staff/" + id + "/disable", OFFICE_IP, Map.of("reason", reason, "confirm", true), by).andExpect(status().isOk());
  }

  static String uniqEmail(String p) {
    return p + System.nanoTime() + "@example.test";
  }

  @Test
  @DisplayName("主流程：已邀请的 A 禁用后，用同一邮箱（大写、带空格）重新邀请 → 200 新员工号；新邀请收信、设密码、绑 2FA、登录都正常；"
      + "旧记录仍是已禁用、显示邮箱原样、email_lc 是 disabled:号、禁用审计还在；新建审计写 disabledBefore；旧链接仍 404；"
      + "按邮箱取员工（登录、服务器命令重置 2FA、byEmail）都取到新的那条；再用同一邮箱新建（新的那条占着）409")
  void reinviteAfterDisablingNeverActivated() throws Exception {
    Staff sa = staff("sa", "重邀超管");
    Cookie saC = login(sa, OFFICE_IP);
    String email = uniqEmail("reinv");
    Object[] a = invite(saC, email, "发错的", "fn");
    long old = (long) a[0];
    String oldToken = (String) a[1];
    invites.setPassword(oldToken, PASSWORD, OFFICE_IP);
    disable(saC, old, "发错人了");
    long disableAudits = count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'staff' AND object_id = ? AND action = '禁用'", String.valueOf(old));
    assertThat(disableAudits).isOne();

    Object[] b = invite(saC, "  " + email.toUpperCase() + " ", "对的人", "op");
    long id = (long) b[0];
    assertThat(id).isNotEqualTo(old);
    assertThat(col("status", id)).isEqualTo("INVITED");
    assertThat(col("email_lc", id)).isEqualTo(email);
    // 旧记录保留
    assertThat(col("status", old)).isEqualTo("DISABLED");
    assertThat(col("email", old)).isEqualTo(email);
    assertThat(col("email_lc", old)).isEqualTo("disabled:" + old);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'staff' AND object_id = ? AND action = '禁用'", String.valueOf(old)))
        .as("禁用审计可查").isEqualTo(disableAudits);
    assertThat(jdbc.queryForObject("SELECT JSON_EXTRACT(after_json, '$.disabledBefore') FROM audit_log WHERE action = '新建员工' AND object_id = ?", Long.class,
        String.valueOf(id))).isEqualTo(old);
    assertThat(jdbc.queryForObject("SELECT JSON_EXTRACT(after_json, '$.voidedBefore') FROM audit_log WHERE action = '新建员工' AND object_id = ?", String.class,
        String.valueOf(id))).as("不是作废记录，不写 voidedBefore").isNull();
    getAs("/api/admin/staff/" + old, OFFICE_IP, saC).andExpect(jsonPath("$.status").value("DISABLED")).andExpect(jsonPath("$.email").value(email))
        .andExpect(jsonPath("$.canRestore").value(false));
    // 旧链接仍无效
    postJson("/api/admin/auth/invite/check", OFFICE_IP, Map.of("token", oldToken)).andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("INVITE_INVALID"));

    // 新邀请：设密码、绑 2FA、登录
    byte[] secret = activate((String) b[1]);
    assertThat(col("status", id)).isEqualTo("ACTIVE");
    // 激活用掉了这一档的码（同一个码只能用一次）：登录用下一档的码（允许前后各一档）
    var step = passwordStep(new Staff(id, email, secret, "对的人"), OFFICE_IP);
    assertThat(step.path("next").asString()).isEqualTo("TOTP");
    postJson("/api/admin/auth/totp", OFFICE_IP, Map.of("ticket", step.get("ticket").asString(), "code", Totp.codeAt(secret, Totp.step(clock.instant()) + 1)))
        .andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT staff_id FROM admin_session WHERE staff_id IN (?, ?) ORDER BY created_at DESC LIMIT 1", Long.class, id, old))
        .as("登录按邮箱取到的是新的那条").isEqualTo(id);
    assertThat(liveSessions(old)).isZero();
    // 按邮箱取员工
    assertThat(staffRepo.byEmail(email).id()).isEqualTo(id);
    assertThat(staffRepo.byEmail("disabled:" + old)).as("占位没有 @，按邮箱取不到").isNull();
    assertThat(reset2fa.byServerCommand(email, "测试", "重置看取到谁", Map.of())).as("服务器命令按邮箱重置 2FA 取到新的那条").isEqualTo(id);
    assertThat(col("status", old)).isEqualTo("DISABLED");

    // 新的那条占着：同一邮箱再建 409，什么都没多
    long staffN = count("SELECT COUNT(*) FROM staff");
    long audits = count("SELECT COUNT(*) FROM audit_log");
    postJson("/api/admin/staff", OFFICE_IP, req("email", email, "name", "再来", "roleId", roleId("op")), saC).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("EMAIL_EXISTS"));
    assertThat(count("SELECT COUNT(*) FROM staff")).isEqualTo(staffN);
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits);
    assertThat(col("email_lc", id)).isEqualTo(email);
  }

  @Test
  @DisplayName("激活过又被禁用的照旧占着邮箱：走完邀请激活再禁用 → 同一邮箱新建 409 EMAIL_EXISTS，email_lc 不变、没多员工 / 审计 / 信；"
      + "只用掉过邀请、只绑过 2FA、只登录过的已禁用行也都不腾（三样任一样都算激活过）")
  void activatedThenDisabledStillHoldsEmail() throws Exception {
    Staff sa = staff("sa", "重邀超管乙");
    Cookie saC = login(sa, OFFICE_IP);
    String email = uniqEmail("actdis");
    Object[] a = invite(saC, email, "激活过的", "fn");
    long old = (long) a[0];
    activate((String) a[1]);
    disable(saC, old, "离职");
    assertThat(col("status", old)).isEqualTo("DISABLED");

    List<Long> holders = new ArrayList<>(List.of(old));
    // 只用掉过邀请（没 2FA、没登录过）
    Staff usedInvite = staff("op", "USEDINV", "DISABLED");
    jdbc.update("UPDATE staff SET totp_secret_enc = NULL WHERE id = ?", usedInvite.id());
    jdbc.update("INSERT INTO staff_invite (token_hash, staff_id, created_at, expires_at, used_at) VALUES (?, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))",
        Tokens.sha256(Tokens.newToken()), usedInvite.id());
    holders.add(usedInvite.id());
    // 只绑过 2FA（staff() 建的已禁用行有 2FA、没邀请记录）
    holders.add(staff("op", "HAS2FA", "DISABLED").id());
    // 只登录过
    Staff loggedIn = staff("op", "LOGGEDIN", "DISABLED");
    jdbc.update("UPDATE staff SET totp_secret_enc = NULL, last_login_at = UTC_TIMESTAMP(3) WHERE id = ?", loggedIn.id());
    holders.add(loggedIn.id());

    long staffN = count("SELECT COUNT(*) FROM staff");
    long audits = count("SELECT COUNT(*) FROM audit_log");
    long mails = count("SELECT COUNT(*) FROM mail_outbox");
    for (long h : holders) {
      String e = col("email", h);
      postJson("/api/admin/staff", OFFICE_IP, req("email", e, "name", "占用", "roleId", roleId("op")), saC).andExpect(status().isConflict())
          .andExpect(jsonPath("$.code").value("EMAIL_EXISTS"));
      assertThat(col("email_lc", h)).as("#" + h).isEqualTo(e.toLowerCase());
      assertThat(col("status", h)).as("#" + h).isEqualTo("DISABLED");
    }
    assertThat(count("SELECT COUNT(*) FROM staff")).isEqualTo(staffN);
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox")).isEqualTo(mails);
  }

  @Test
  @DisplayName("releaseDisabledEmail 只腾\"已禁用、没绑过 2FA、没登录过\"的行：已邀请 / 在职 / 作废的、已禁用但有 2FA 或登录过的都返回 false，email_lc 不变")
  void releaseOnlyNeverActivatedDisabled() {
    List<Staff> keep = new ArrayList<>();
    for (String st : List.of("INVITED", "ACTIVE", "VOIDED", "DISABLED")) keep.add(staff("op", "KEEPD", st));
    Staff loggedIn = staff("op", "KEEPL", "DISABLED");
    jdbc.update("UPDATE staff SET totp_secret_enc = NULL, last_login_at = UTC_TIMESTAMP(3) WHERE id = ?", loggedIn.id());
    keep.add(loggedIn);
    jdbc.update("UPDATE staff SET totp_secret_enc = NULL WHERE id = ?", keep.get(0).id());
    for (Staff s : keep) {
      String st = col("status", s.id());
      assertThat(staffRepo.releaseDisabledEmail(s.id())).as(st + " #" + s.id()).isFalse();
      assertThat(col("email_lc", s.id())).as(st).isEqualTo(s.email());
    }
    Staff d = staff("op", "GONED", "DISABLED");
    jdbc.update("UPDATE staff SET totp_secret_enc = NULL WHERE id = ?", d.id());
    assertThat(staffRepo.neverActivated(d.id())).isTrue();
    assertThat(staffRepo.releaseDisabledEmail(d.id())).isTrue();
    assertThat(col("email_lc", d.id())).isEqualTo("disabled:" + d.id());
    assertThat(col("status", d.id())).isEqualTo("DISABLED");
  }

  @Test
  @DisplayName("服务器命令建首位超管（admin-init）一样：邮箱只被\"已禁用、从没激活过\"的超管旧记录占着 → 建一条新的已邀请超管，旧记录保留、审计写 disabledBefore；"
      + "激活过又被禁用的超管占着 → 409 EMAIL_EXISTS")
  void bootstrapReusesNeverActivatedDisabled() {
    List<Long> others = new ArrayList<>(jdbc.queryForList("SELECT s.id FROM staff s JOIN role r ON r.id = s.role_id WHERE r.code = 'sa' AND s.status = 'ACTIVE'",
        Long.class));
    for (long o : others) jdbc.update("UPDATE staff SET status = 'DISABLED' WHERE id = ?", o);
    try {
      Staff old = staff("sa", "DSA", "DISABLED");
      jdbc.update("UPDATE staff SET totp_secret_enc = NULL WHERE id = ?", old.id());
      Map<String, Object> r = staffService.bootstrap(old.email(), "新超管", "测试", Map.of());
      long id = ((Number) r.get("staffId")).longValue();
      assertThat(id).isNotEqualTo(old.id());
      assertThat(col("status", id)).isEqualTo("INVITED");
      assertThat(col("email_lc", id)).isEqualTo(old.email());
      assertThat(col("status", old.id())).isEqualTo("DISABLED");
      assertThat(col("email_lc", old.id())).isEqualTo("disabled:" + old.id());
      assertThat(jdbc.queryForObject("SELECT JSON_EXTRACT(after_json, '$.disabledBefore') FROM audit_log WHERE action = '首位超管·新建' AND object_id = ?", Long.class,
          String.valueOf(id))).isEqualTo(old.id());
      jdbc.update("UPDATE staff SET status = 'VOIDED' WHERE id = ?", id);

      Staff act = staff("sa", "ASA", "DISABLED");
      long staffN = count("SELECT COUNT(*) FROM staff");
      long audits = count("SELECT COUNT(*) FROM audit_log");
      try {
        staffService.bootstrap(act.email(), "新超管乙", "测试", Map.of());
        throw new AssertionError("应该 409");
      } catch (app.crm.common.error.BizException e) {
        assertThat(e.code()).isEqualTo("EMAIL_EXISTS");
      }
      assertThat(col("email_lc", act.id())).isEqualTo(act.email());
      assertThat(count("SELECT COUNT(*) FROM staff")).isEqualTo(staffN);
      assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits);
    } finally {
      for (long o : others) jdbc.update("UPDATE staff SET status = 'ACTIVE' WHERE id = ?", o);
    }
  }

  @Test
  @DisplayName("并发：两个超管同时用同一个\"已禁用、从没激活过\"的邮箱重新邀请（一个大写、分到不同角色）：闸门锁住旧行，第一个停在腾邮箱、第二个排在邮箱锁上；"
      + "放开后一个 200、一个 409 EMAIL_EXISTS；占着这个邮箱的只有新建的 1 行，旧行是 disabled:号、仍是已禁用，新建审计和邀请信各只多 1")
  void concurrentReinviteOnlyOneWins() throws Exception {
    Cookie c1 = login(staff("sa", "SA1"), OFFICE_IP);
    Cookie c2 = login(staff("sa", "SA2"), OFFICE_IP);
    Staff old = staff("op", "DISNEVER", "DISABLED");
    jdbc.update("UPDATE staff SET totp_secret_enc = NULL WHERE id = ?", old.id());
    String lc = old.email();
    long audits = count("SELECT COUNT(*) FROM audit_log WHERE action = '新建员工'");
    long mails = count("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'STAFF_INVITE'");
    List<Res> r = race("SELECT id FROM staff WHERE id = ? FOR UPDATE", old.id(),
        () -> postJson("/api/admin/staff", OFFICE_IP, req("email", lc, "name", "R1", "roleId", roleId("op")), c1).andReturn(),
        () -> postJson("/api/admin/staff", OFFICE_IP, req("email", lc.toUpperCase(), "name", "R2", "roleId", roleId("fn")), c2).andReturn());
    assertThat(r).containsExactly(new Res(200, "OK"), new Res(409, "EMAIL_EXISTS"));
    assertThat(count("SELECT COUNT(*) FROM staff WHERE email_lc = ?", lc)).isOne();
    assertThat(jdbc.queryForObject("SELECT name FROM staff WHERE email_lc = ?", String.class, lc)).isEqualTo("R1");
    assertThat(count("SELECT COUNT(*) FROM staff WHERE LOWER(email) = ?", lc)).isEqualTo(2);
    assertThat(col("email_lc", old.id())).isEqualTo("disabled:" + old.id());
    assertThat(col("status", old.id())).isEqualTo("DISABLED");
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '新建员工'")).isEqualTo(audits + 1);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'STAFF_INVITE'")).isEqualTo(mails + 1);
  }
}
