package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.admin.api.AdminContext;
import app.crm.common.error.BizException;
import app.crm.testsupport.LockWaits;
import jakarta.servlet.http.Cookie;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * crm-accept-fix#1（整体验收 🟡2，安全）：已邀请、还没激活的员工也能禁用。禁用后邀请链接立刻失效：打开、设密码、绑 2FA 都回 404 INVITE_INVALID；
 * 记高危审计（改前状态 INVITED、作废了几条邀请）。禁用和"确认 2FA"同时发生时两边都先锁这一行员工，结果只有两种：
 * 禁用在先 → 确认被拒、仍是已禁用、邀请没用掉；确认在先 → 禁用看到的是在职，照在职禁用。绝不会"禁用成功了人却是在职"。
 * 并发用闸门（迁移账号另一条连接先锁住一行）+ {@link LockWaits#await} 等排上队，不靠睡。
 */
@org.junit.jupiter.api.extension.ExtendWith(app.crm.arch.TestRows.CleanupAfterClass.class)
class StaffInviteDisableTest extends ConcurrencySupport {
  @Autowired
  StaffService staffService;
  @Autowired
  InviteService invites;

  @AfterEach
  void tearDown() {
    pool.shutdownNow();
  }

  static AdminContext saCtx(Staff s) {
    return new AdminContext(s.id(), s.name(), s.email(), "sa", java.util.Set.of(), OFFICE_IP, "h", false);
  }

  /** 超管建一位员工（发邀请），返回 {员工号, 邀请令牌, 邮箱} */
  Object[] invite(Cookie by, String name, String roleCode) throws Exception {
    String email = name.toLowerCase() + System.nanoTime() + "@example.test";
    long id = body(postJson("/api/admin/staff", OFFICE_IP, req("email", email, "name", name, "roleId", roleId(roleCode)), by).andExpect(status().isOk()))
        .get("id").asLong();
    java.util.regex.Matcher m = java.util.regex.Pattern.compile("/invite#([A-Za-z0-9_-]{43})").matcher(decoded(mailsTo(email).getLast()));
    assertThat(m.find()).isTrue();
    return new Object[] {id, m.group(1), email};
  }

  /** 设密码，返回待绑定的 2FA 密钥 */
  byte[] setPassword(String token) {
    return Reset2faTest.base32(invites.setPassword(token, PASSWORD, OFFICE_IP).manualKey());
  }

  String stOf(long id) {
    return jdbc.queryForObject("SELECT status FROM staff WHERE id = ?", String.class, id);
  }

  @Test
  @DisplayName("主流程：已邀请（设了密码、没绑 2FA）的员工详情有\"禁用\"；禁用后 200、已禁用、邀请链接作废、记高危审计（改前 INVITED、作废 1 条邀请）；"
      + "之后打开链接、设密码、拿对的码绑 2FA 都 404 INVITE_INVALID，仍是已禁用、2FA 没绑上；密码登录被拒；不能恢复（从没激活过）")
  void disableInvited() throws Exception {
    Staff sa = staff("sa", "禁邀超管");
    Cookie saC = login(sa, OFFICE_IP);
    Object[] p = invite(saC, "DISINV", "fn");
    long id = (long) p[0];
    String token = (String) p[1];
    String email = (String) p[2];
    byte[] secret = setPassword(token);
    getAs("/api/admin/staff/" + id, OFFICE_IP, saC).andExpect(jsonPath("$.status").value("INVITED")).andExpect(jsonPath("$.canDisable").value(true))
        .andExpect(jsonPath("$.canRestore").value(false));

    postJson("/api/admin/staff/" + id + "/disable", OFFICE_IP, Map.of("reason", "发错人了", "confirm", true), saC).andExpect(status().isOk());
    assertThat(stOf(id)).isEqualTo("DISABLED");
    assertThat(count("SELECT COUNT(*) FROM staff_invite WHERE staff_id = ? AND revoked_at IS NULL AND used_at IS NULL", id)).as("没用掉的邀请都作废了").isZero();
    String where = " FROM audit_log WHERE object_type = 'staff' AND object_id = ? AND action = '禁用'";
    JsonNode before = JSON.readTree(jdbc.queryForObject("SELECT CAST(before_json AS CHAR)" + where, String.class, String.valueOf(id)));
    JsonNode after = JSON.readTree(jdbc.queryForObject("SELECT CAST(after_json AS CHAR)" + where, String.class, String.valueOf(id)));
    assertThat(before.get("status").asString()).isEqualTo("INVITED");
    assertThat(after.get("status").asString()).isEqualTo("DISABLED");
    assertThat(after.get("invitesRevoked").asInt()).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT reason" + where, String.class, String.valueOf(id))).isEqualTo("发错人了");
    assertThat(jdbc.queryForObject("SELECT high_risk" + where, Boolean.class, String.valueOf(id))).isTrue();

    postJson("/api/admin/auth/invite/check", OFFICE_IP, Map.of("token", token)).andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("INVITE_INVALID"));
    postJson("/api/admin/auth/invite/password", OFFICE_IP, Map.of("token", token, "password", "Another1pass")).andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("INVITE_INVALID"));
    postJson("/api/admin/auth/invite/confirm", OFFICE_IP, Map.of("token", token, "code", code(secret))).andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("INVITE_INVALID"));
    assertThat(stOf(id)).isEqualTo("DISABLED");
    assertThat(count("SELECT COUNT(*) FROM staff WHERE id = ? AND totp_secret_enc IS NULL", id)).as("2FA 没绑上").isOne();
    postJson("/api/admin/auth/login", OFFICE_IP, Map.of("email", email, "password", PASSWORD)).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("NOT_ACTIVE"));
    assertThat(count("SELECT COUNT(*) FROM admin_session WHERE staff_id = ?", id)).as("登录被拒：没有会话").isZero();
    assertThat(stOf(id)).isEqualTo("DISABLED");
    getAs("/api/admin/staff/" + id, OFFICE_IP, saC).andExpect(jsonPath("$.canDisable").value(false)).andExpect(jsonPath("$.canRestore").value(false))
        .andExpect(jsonPath("$.canResendInvite").value(false));
    long a0 = count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'staff' AND object_id = ?", String.valueOf(id));
    postJson("/api/admin/staff/" + id + "/restore", OFFICE_IP, Map.of("reason", "回来", "confirm", true), saC).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("NEVER_ACTIVATED"));
    assertThat(stOf(id)).as("恢复被拒：仍是已禁用").isEqualTo("DISABLED");
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'staff' AND object_id = ?", String.valueOf(id))).as("恢复被拒：不记审计").isEqualTo(a0);
    postJson("/api/admin/staff/" + id + "/disable", OFFICE_IP, Map.of("reason", "再禁", "confirm", true), saC).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("NOT_ACTIVE"));
    assertThat(stOf(id)).isEqualTo("DISABLED");
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'staff' AND object_id = ?", String.valueOf(id))).as("再禁用被拒：不记审计").isEqualTo(a0);
  }

  @Test
  @DisplayName("没设密码就禁用：链接打开、设密码都 404 INVITE_INVALID，密码仍是空的；已邀请的超管也能禁用，链接同样作废")
  void disableInvitedBeforePasswordAndInvitedSa() throws Exception {
    Staff sa = staff("sa", "禁邀超管乙");
    Cookie saC = login(sa, OFFICE_IP);
    Object[] p = invite(saC, "DISINV2", "op");
    long id = (long) p[0];
    String token = (String) p[1];
    postJson("/api/admin/staff/" + id + "/disable", OFFICE_IP, Map.of("reason", "不要了", "confirm", true), saC).andExpect(status().isOk());
    postJson("/api/admin/auth/invite/check", OFFICE_IP, Map.of("token", token)).andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("INVITE_INVALID"));
    postJson("/api/admin/auth/invite/password", OFFICE_IP, Map.of("token", token, "password", PASSWORD)).andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("INVITE_INVALID"));
    assertThat(count("SELECT COUNT(*) FROM staff WHERE id = ? AND password_hash IS NULL", id)).isOne();

    // 已邀请的超管也能禁用（只有超管能禁用超管，照旧）
    Object[] s2 = invite(saC, "DISINVSA", "sa");
    long sid = (long) s2[0];
    getAs("/api/admin/staff/" + sid, OFFICE_IP, saC).andExpect(jsonPath("$.canDisable").value(true));
    postJson("/api/admin/staff/" + sid + "/disable", OFFICE_IP, Map.of("reason", "发错了", "confirm", true), saC).andExpect(status().isOk());
    assertThat(stOf(sid)).isEqualTo("DISABLED");
    postJson("/api/admin/auth/invite/check", OFFICE_IP, Map.of("token", (String) s2[1])).andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("INVITE_INVALID"));
  }

  /** 闸门：迁移账号另开连接、开事务、锁住 sql 选中的行 */
  Connection gate(String sql, Object... args) throws Exception {
    Connection g = LockWaits.connect(env);
    g.setAutoCommit(false);
    try (PreparedStatement ps = g.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
      ps.executeQuery().close();
    }
    return g;
  }

  static Throwable cause(Future<?> f) throws InterruptedException {
    try {
      f.get();
      return null;
    } catch (java.util.concurrent.ExecutionException e) {
      return e.getCause();
    }
  }

  @Test
  @DisplayName("并发·禁用在先：禁用已锁住员工行、改成已禁用，停在作废邀请那一步（闸门锁着邀请行）；这时确认 2FA 排在员工行后面。"
      + "放开后禁用提交，确认锁上后看到已禁用 → 404 INVITE_INVALID；结果：已禁用、2FA 没绑上、邀请没用掉（作废了）")
  void disableFirstThenConfirmRefused() throws Exception {
    Staff sa = staff("sa", "禁邀并发超管");
    Object[] p = invite(login(sa, OFFICE_IP), "DISRACE", "fn");
    long id = (long) p[0];
    String token = (String) p[1];
    byte[] secret = setPassword(token);
    String code = code(secret);
    Future<?> dis;
    Future<?> conf;
    try (Connection g = gate("SELECT token_hash FROM staff_invite WHERE staff_id = ? FOR UPDATE", id)) {
      long t = LockWaits.threadId(g);
      dis = pool.submit(() -> {
        staffService.disable(saCtx(sa), id, "并发禁用", true);
        return null;
      });
      LockWaits.await(env, t, () -> LockWaits.waitingFor(env, t), 1, List.of(dis), "禁用（停在作废邀请）");
      conf = pool.submit(() -> {
        invites.confirm(token, code, OFFICE_IP);
        return null;
      });
      LockWaits.await(env, t, () -> LockWaits.waitingAny(env), 2, List.of(dis, conf), "确认 2FA（排在员工行后面）");
      assertThat(dis.isDone()).isFalse();
      assertThat(conf.isDone()).as("禁用拿着员工行，确认 2FA 应该还在排队").isFalse();
      g.rollback();
    }
    assertThat(cause(dis)).as("禁用成功").isNull();
    assertThat(cause(conf)).isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("INVITE_INVALID"));
    assertThat(stOf(id)).isEqualTo("DISABLED");
    assertThat(count("SELECT COUNT(*) FROM staff WHERE id = ? AND totp_secret_enc IS NULL", id)).as("2FA 没绑上").isOne();
    assertThat(count("SELECT COUNT(*) FROM staff_invite WHERE staff_id = ? AND used_at IS NOT NULL", id)).as("邀请没用掉").isZero();
    assertThat(count("SELECT COUNT(*) FROM staff_invite WHERE staff_id = ? AND revoked_at IS NOT NULL", id)).as("邀请作废了").isOne();
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'staff' AND object_id = ? AND action = '接受邀请'", String.valueOf(id))).isZero();
  }

  @Test
  @DisplayName("并发·确认在先：禁用排在角色行后面（闸门锁着他的角色行）时确认 2FA 做完、激活；放开后禁用锁上员工行看到的是在职，照在职禁用："
      + "结果已禁用、审计改前 ACTIVE、没有要作废的邀请；因为激活过，可以恢复")
  void confirmFirstThenDisableSeesActive() throws Exception {
    Staff sa = staff("sa", "禁邀并发超管乙");
    Cookie saC = login(sa, OFFICE_IP);
    Object[] p = invite(saC, "DISRACE2", "fn");
    long id = (long) p[0];
    String token = (String) p[1];
    byte[] secret = setPassword(token);
    Future<?> dis;
    try (Connection g = gate("SELECT id FROM role WHERE id = ? FOR UPDATE", roleId("fn"))) {
      long t = LockWaits.threadId(g);
      dis = pool.submit(() -> {
        staffService.disable(saCtx(sa), id, "并发禁用", true);
        return null;
      });
      LockWaits.await(env, t, () -> LockWaits.waitingFor(env, t), 1, List.of(dis), "禁用（排在角色行后面）");
      invites.confirm(token, code(secret), OFFICE_IP);
      assertThat(stOf(id)).isEqualTo("ACTIVE");
      assertThat(dis.isDone()).isFalse();
      g.rollback();
    }
    assertThat(cause(dis)).as("禁用成功").isNull();
    assertThat(stOf(id)).isEqualTo("DISABLED");
    JsonNode before = JSON.readTree(jdbc.queryForObject("SELECT CAST(before_json AS CHAR) FROM audit_log WHERE object_type = 'staff' AND object_id = ? AND action = '禁用'",
        String.class, String.valueOf(id)));
    assertThat(before.get("status").asString()).isEqualTo("ACTIVE");
    JsonNode after = JSON.readTree(jdbc.queryForObject("SELECT CAST(after_json AS CHAR) FROM audit_log WHERE object_type = 'staff' AND object_id = ? AND action = '禁用'",
        String.class, String.valueOf(id)));
    assertThat(after.get("invitesRevoked").asInt()).isZero();
    getAs("/api/admin/staff/" + id, OFFICE_IP, saC).andExpect(jsonPath("$.canRestore").value(true));
  }
}
