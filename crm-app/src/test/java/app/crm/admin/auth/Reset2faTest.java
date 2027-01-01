package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.notify.fake.FakeSmtp;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/** 重置 2FA（R-14-11、S-Q57、S-Q58、E-49）、重新绑定（验邮箱验证码、24 小时作废）、服务器命令的入口。 */
class Reset2faTest extends AdminTestSupport {

  /** 令牌从这套上下文的 bean 里拿，不读文件（PR #10 测试审查 🟡5） */
  @Autowired
  OpsController opsController;

  private JsonNode reset(Cookie by, long target, Map<String, ?> body) throws Exception {
    return body(postJson("/api/admin/staff/" + target + "/reset-2fa", OFFICE_IP, body, by));
  }

  /** 走完重新绑定：发码 → 验码 → 绑新 Authenticator，返回新密钥 */
  private byte[] rebind(Staff s, String ticket) throws Exception {
    postJson("/api/admin/auth/rebind/send-code", OFFICE_IP, Map.of("ticket", ticket)).andExpect(status().isOk());
    List<FakeSmtp.Message> codes = mailsTo(s.email()).stream().filter(m -> decoded(m).contains("验证码：")).toList();
    String code = codeIn(codes.getLast());
    JsonNode ns = body(postJson("/api/admin/auth/rebind/verify-code", OFFICE_IP, Map.of("ticket", ticket, "code", code)).andExpect(status().isOk()));
    assertThat(ns.get("otpauthUri").asString()).startsWith("otpauth://totp/").contains("secret=" + ns.get("manualKey").asString());
    byte[] secret = base32(ns.get("manualKey").asString());
    JsonNode next = body(postJson("/api/admin/auth/rebind/confirm", OFFICE_IP, Map.of("ticket", ticket, "code", code(secret))).andExpect(status().isOk()));
    assertThat(next.get("next").asString()).isEqualTo("TOTP");
    return secret;
  }

  static byte[] base32(String s) {
    String a = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    var out = new java.io.ByteArrayOutputStream();
    int buf = 0;
    int bits = 0;
    for (char c : s.toCharArray()) {
      buf = (buf << 5) | a.indexOf(c);
      bits += 5;
      if (bits >= 8) {
        out.write((buf >> (bits - 8)) & 0xff);
        bits -= 8;
      }
    }
    return out.toByteArray();
  }

  @Test
  @DisplayName("AC-14-63 超管重置 F9 的 2FA：不写原因被拦；写了后 F9 会话失效、用密码登录只能进重新绑定；高危审计（原因、2FA 只写已改）；安全提醒邮箱和 F9 收到 E-49；绑好后 F9 再收到\"已重新绑定\"")
  void AC_14_63_重置2FA() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Staff f9 = staff("fn", "F9");
    Cookie saC = login(sa1, OFFICE_IP);
    Cookie f9C = login(f9, OFFICE_IP);
    assertThat(reset(saC, f9.id(), Map.of("reason", " ", "confirm", true)).get("code").asString()).isEqualTo("REASON_REQUIRED");
    assertThat(reset(saC, f9.id(), Map.of("reason", "手机丢了", "confirm", false)).get("code").asString()).isEqualTo("CONFIRM_REQUIRED");
    assertThat(jdbc.queryForObject("SELECT totp_reset_at IS NULL FROM staff WHERE id = ?", Boolean.class, f9.id())).isTrue();
    assertThat(reset(saC, f9.id(), Map.of("reason", "手机丢了", "confirm", true)).get("ok").asBoolean()).isTrue();
    // F9 下一次请求就要重新登录
    getAs("/api/admin/me", OFFICE_IP, f9C).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.message").value("请重新登录"));
    // 审计：一条高危"重置 2FA"，原因、2FA 只写"已改"
    var a = jdbc.queryForMap("SELECT actor_name, action, reason, high_risk, before_json, after_json FROM audit_log WHERE object_id = ? AND action = '重置 2FA'",
        String.valueOf(f9.id()));
    assertThat(a.get("actor_name")).isEqualTo("SA1");
    assertThat(a.get("reason")).isEqualTo("手机丢了");
    assertThat(a.get("high_risk")).isEqualTo(true);
    assertThat(String.valueOf(a.get("after_json"))).contains("已改");
    // 邮件：本人一封、安全提醒邮箱（SECURITY_ALERT_EMAILS，测试里两个地址）各一封
    assertThat(mailsTo(f9.email())).singleElement().satisfies(m -> assertThat(decoded(m)).contains("你的 2FA 已被重置"));
    assertThat(mailsTo("alert1@example.test")).singleElement().satisfies(m -> assertThat(decoded(m)).contains("SA1 重置了").contains("手机丢了"));
    assertThat(mailsTo("alert2@example.test")).hasSize(1);
    // 用密码登录：只能进重新绑定，不能直接输旧的 2FA
    JsonNode st = passwordStep(f9, OFFICE_IP);
    assertThat(st.get("next").asString()).isEqualTo("REBIND");
    postJson("/api/admin/auth/totp", OFFICE_IP, Map.of("ticket", st.get("ticket").asString(), "code", code(f9))).andExpect(status().isUnauthorized());
    // 没验邮箱验证码不能绑
    postJson("/api/admin/auth/rebind/confirm", OFFICE_IP, Map.of("ticket", st.get("ticket").asString(), "code", "123456"))
        .andExpect(jsonPath("$.code").value("EMAIL_CODE_REQUIRED"));
    byte[] secret = rebind(f9, st.get("ticket").asString());
    assertThat(mailsTo(f9.email())).anySatisfy(m -> assertThat(decoded(m)).contains("你的 2FA 已重新绑定"));
    // 绑好后用新的 2FA 登录（下一档的码，刚用过的那一档不能再用）
    clock.advance(Duration.ofSeconds(30));
    Cookie again = login(new Staff(f9.id(), f9.email(), secret, f9.name()), OFFICE_IP);
    getAs("/api/admin/me", OFFICE_IP, again).andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT totp_reset_at IS NULL FROM staff WHERE id = ?", Boolean.class, f9.id())).isTrue();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_id = ? AND action = '重新绑定 2FA'", Integer.class, String.valueOf(f9.id())))
        .isEqualTo(1);
    // 邮件里有验证码，发出后库里的正文清空
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE to_addr = ? AND body IS NOT NULL", Integer.class, f9.email())).isZero();
  }

  long count(String sql) {
    return jdbc.queryForObject(sql, Long.class);
  }

  @Test
  @DisplayName("AC-14-64（接口）超管不能重置自己的 2FA；没有 XT-09 的运营 H1 调重置接口被拒，审计记\"越权访问\"；员工页按钮和\"人事\"角色见 StaffPageTest")
  void AC_14_64_不能重置自己_越权() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Staff h1 = staff("op", "H1");
    Staff f9 = staff("fn", "F9");
    Cookie saC = login(sa1, OFFICE_IP);
    Cookie hC = login(h1, OFFICE_IP);
    long audits = count("SELECT COUNT(*) FROM audit_log");
    postJson("/api/admin/staff/" + sa1.id() + "/reset-2fa", OFFICE_IP, Map.of("reason", "x", "confirm", true), saC).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("CANNOT_RESET_SELF"));
    assertThat(count("SELECT COUNT(*) FROM audit_log")).as("不能重置自己：不记审计").isEqualTo(audits);
    assertThat(jdbc.queryForObject("SELECT totp_reset_at IS NULL FROM staff WHERE id = ?", Boolean.class, sa1.id())).isTrue();
    postJson("/api/admin/staff/" + f9.id() + "/reset-2fa", OFFICE_IP, Map.of("reason", "x", "confirm", true), hC).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    assertThat(jdbc.queryForList("SELECT action FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND object_id = ?", String.class, h1.id(), String.valueOf(f9.id())))
        .containsExactly("越权访问");
    assertThat(count("SELECT COUNT(*) FROM audit_log")).as("越权只多记一条\"越权访问\"").isEqualTo(audits + 1);
    assertThat(jdbc.queryForObject("SELECT totp_reset_at IS NULL FROM staff WHERE id = ?", Boolean.class, f9.id())).isTrue();
    getAs("/api/admin/me", OFFICE_IP, saC).andExpect(jsonPath("$.superAdmin").value(true));
    getAs("/api/admin/me", OFFICE_IP, hC).andExpect(jsonPath("$.superAdmin").value(false));
  }

  @Test
  @DisplayName("AC-14-66 重置后满 24 小时没绑：23:59:59 还能进重新绑定，24:00:00 起作废（提示\"2FA 重置已过期，请联系超管\"）；再重置一次后，先输错邮箱验证码不让绑、输对才能绑；绑好收到邮件；审计两条\"重置 2FA\"")
  void AC_14_66_24小时作废() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Staff f9 = staff("fn", "F9");
    Cookie saC = login(sa1, OFFICE_IP);
    reset(saC, f9.id(), Map.of("reason", "手机丢了", "confirm", true)); // 08:00:00
    clock.set(T0.plus(Duration.ofHours(24)).minusSeconds(1));
    JsonNode rb = passwordStep(f9, OFFICE_IP);
    assertThat(rb.get("next").asString()).isEqualTo("REBIND");
    // 重新绑定页要写明验证码发到哪（打码）、哪个时刻前要绑好（服务器时间；12 月是 GMT+2，08:00 UTC 重置 → 次日 10:00）（PR #8 产品审查 🟡2）
    assertThat(rb.get("maskedEmail").asString()).isEqualTo(f9.email().charAt(0) + "***@example.test");
    assertThat(rb.get("rebindDeadline").asString()).isEqualTo("2026-12-10 10:00");
    clock.set(T0.plus(Duration.ofHours(24)));
    postJson("/api/admin/auth/login", OFFICE_IP, Map.of("email", f9.email(), "password", PASSWORD)).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("RESET_EXPIRED")).andExpect(jsonPath("$.message").value("2FA 重置已过期，请联系超管"));
    clock.set(T0.plus(Duration.ofHours(24)).plusSeconds(1));
    postJson("/api/admin/auth/login", OFFICE_IP, Map.of("email", f9.email(), "password", PASSWORD)).andExpect(jsonPath("$.code").value("RESET_EXPIRED"));
    assertThat(loginResults(f9)).contains("RESET_EXPIRED");
    // SA1 再重置一次（他自己的会话已经超过 12 小时，重新登录）
    saC = login(sa1, OFFICE_IP);
    reset(saC, f9.id(), Map.of("reason", "第一次没来得及绑", "confirm", true));
    JsonNode st = passwordStep(f9, OFFICE_IP);
    String ticket = st.get("ticket").asString();
    postJson("/api/admin/auth/rebind/send-code", OFFICE_IP, Map.of("ticket", ticket)).andExpect(status().isOk());
    String right = codeIn(mailsTo(f9.email()).stream().filter(m -> decoded(m).contains("验证码：")).toList().getLast());
    String wrong = right.equals("000000") ? "111111" : "000000";
    postJson("/api/admin/auth/rebind/verify-code", OFFICE_IP, Map.of("ticket", ticket, "code", wrong)).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value("邮箱验证码不对，请重新输入"));
    postJson("/api/admin/auth/rebind/confirm", OFFICE_IP, Map.of("ticket", ticket, "code", "123456")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("EMAIL_CODE_REQUIRED"));
    // 被拒：没绑上、没发"已重新绑定"的信、没建会话
    assertThat(jdbc.queryForObject("SELECT totp_reset_at IS NOT NULL FROM staff WHERE id = ?", Boolean.class, f9.id())).as("还在待重新绑定").isTrue();
    assertThat(mailsTo(f9.email())).noneSatisfy(m -> assertThat(decoded(m)).contains("你的 2FA 已重新绑定"));
    assertThat(liveSessions(f9.id())).isZero();
    JsonNode ns = body(postJson("/api/admin/auth/rebind/verify-code", OFFICE_IP, Map.of("ticket", ticket, "code", right)).andExpect(status().isOk()));
    byte[] secret = base32(ns.get("manualKey").asString());
    postJson("/api/admin/auth/rebind/confirm", OFFICE_IP, Map.of("ticket", ticket, "code", code(secret))).andExpect(status().isOk());
    assertThat(mailsTo(f9.email())).anySatisfy(m -> assertThat(decoded(m)).contains("你的 2FA 已重新绑定"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_id = ? AND action = '重置 2FA'", Integer.class, String.valueOf(f9.id())))
        .isEqualTo(2);
  }

  @Test
  @DisplayName("重新绑定的邮箱验证码：同一员工 60 秒 1 次、每整点小时 10 封；验证码 5 分钟过期、错 5 次作废")
  void 员工验证码限次() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Staff f9 = staff("fn", "F9");
    reset(login(sa1, OFFICE_IP), f9.id(), Map.of("reason", "手机丢了", "confirm", true));
    clock.set(java.time.Instant.parse("2026-12-09T09:00:00Z"));
    String ticket = passwordStep(f9, OFFICE_IP).get("ticket").asString();
    postJson("/api/admin/auth/rebind/send-code", OFFICE_IP, Map.of("ticket", ticket)).andExpect(status().isOk());
    int sent = mailsTo(f9.email()).size();
    postJson("/api/admin/auth/rebind/send-code", OFFICE_IP, Map.of("ticket", ticket)).andExpect(status().isTooManyRequests())
        .andExpect(jsonPath("$.message").value("60 秒内只能发一次，请稍后再试"));
    assertThat(mailsTo(f9.email())).as("被限次不发信").hasSize(sent);
    for (int i = 1; i < 10; i++) {
      redis.delete("vc:staff60:" + f9.id());
      clock.advance(Duration.ofMinutes(5));
      ticket = passwordStep(f9, OFFICE_IP).get("ticket").asString();
      postJson("/api/admin/auth/rebind/send-code", OFFICE_IP, Map.of("ticket", ticket)).andExpect(status().isOk());
    }
    redis.delete("vc:staff60:" + f9.id());
    clock.set(java.time.Instant.parse("2026-12-09T09:59:59Z"));
    ticket = passwordStep(f9, OFFICE_IP).get("ticket").asString();
    int sent10 = mailsTo(f9.email()).size();
    postJson("/api/admin/auth/rebind/send-code", OFFICE_IP, Map.of("ticket", ticket)).andExpect(status().isTooManyRequests());
    assertThat(mailsTo(f9.email())).as("一小时满 10 封后不发信").hasSize(sent10);
    redis.delete("vc:staff60:" + f9.id());
    clock.set(java.time.Instant.parse("2026-12-09T10:00:00Z"));
    ticket = passwordStep(f9, OFFICE_IP).get("ticket").asString();
    postJson("/api/admin/auth/rebind/send-code", OFFICE_IP, Map.of("ticket", ticket)).andExpect(status().isOk());
    // 5 分钟后过期
    clock.advance(Duration.ofMinutes(5));
    String code = codeIn(mailsTo(f9.email()).getLast());
    postJson("/api/admin/auth/rebind/verify-code", OFFICE_IP, Map.of("ticket", ticket, "code", code)).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("EMAIL_CODE_EXPIRED"));
    assertThat(jdbc.queryForObject("SELECT totp_reset_at IS NOT NULL FROM staff WHERE id = ?", Boolean.class, f9.id())).as("还在待重新绑定").isTrue();
    // 错 5 次作废
    redis.delete("vc:staff60:" + f9.id());
    ticket = passwordStep(f9, OFFICE_IP).get("ticket").asString();
    postJson("/api/admin/auth/rebind/send-code", OFFICE_IP, Map.of("ticket", ticket)).andExpect(status().isOk());
    String right = codeIn(mailsTo(f9.email()).getLast());
    String wrong = right.equals("000000") ? "111111" : "000000";
    for (int i = 0; i < 5; i++) postJson("/api/admin/auth/rebind/verify-code", OFFICE_IP, Map.of("ticket", ticket, "code", wrong)).andExpect(status().isBadRequest());
    postJson("/api/admin/auth/rebind/verify-code", OFFICE_IP, Map.of("ticket", ticket, "code", right)).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("EMAIL_CODE_EXPIRED"));
    assertThat(jdbc.queryForObject("SELECT totp_reset_at IS NOT NULL FROM staff WHERE id = ?", Boolean.class, f9.id())).as("还在待重新绑定").isTrue();
    assertThat(liveSessions(f9.id())).isZero();
  }

  @Test
  @DisplayName("重置只对在职员工；重置后他没用完的登录凭据（密码已验过、还没输 2FA）也作废")
  void 重置作废凭据() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Staff f9 = staff("fn", "F9");
    Staff dis = staff("fn", "Dis", "DISABLED");
    Cookie saC = login(sa1, OFFICE_IP);
    String pending = passwordStep(f9, OFFICE_IP).get("ticket").asString();
    reset(saC, f9.id(), Map.of("reason", "手机丢了", "confirm", true));
    postJson("/api/admin/auth/totp", OFFICE_IP, Map.of("ticket", pending, "code", code(f9))).andExpect(jsonPath("$.code").value("TICKET_INVALID"));
    assertThat(reset(saC, dis.id(), Map.of("reason", "x", "confirm", true)).get("code").asString()).isEqualTo("NOT_ACTIVE");
  }

  private String opsToken() {
    return opsController.tokenForTests();
  }

  @Test
  @DisplayName("AC-14-65 服务器命令 crm reset-2fa 进容器的入口：不写经办人、不写原因都拒绝执行；写全后重置、会话失效，审计经办人\"服务器命令·Amos\"、服务器登录用户名 amos、原因；E-49 发出（宿主机脚本的身份核对见 deploy/crm.test.mjs）")
  void AC_14_65_服务器命令() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Cookie saC = login(sa1, OFFICE_IP);
    Map<String, String> id = Map.of("path", "login", "loginUser", "amos", "loginUid", "1000", "sudoUser", "amos", "tty", "pts/0", "sshKeyFingerprint", "SHA256:abc");
    var ops = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/internal/ops/reset-2fa").header("X-Crm-Ops", opsToken())
        .contentType("application/json");
    mvc.perform(ops.content(JSON.writeValueAsString(Map.of("staff", sa1.email(), "reason", "手机丢了", "identity", id))))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("OPERATOR_REQUIRED"));
    mvc.perform(ops.content(JSON.writeValueAsString(Map.of("staff", sa1.email(), "operator", "Amos", "identity", id))))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("REASON_REQUIRED"));
    getAs("/api/admin/me", OFFICE_IP, saC).andExpect(status().isOk());
    mvc.perform(ops.content(JSON.writeValueAsString(Map.of("staff", sa1.email(), "operator", "Amos", "reason", "手机丢了", "identity", id))))
        .andExpect(status().isOk());
    getAs("/api/admin/me", OFFICE_IP, saC).andExpect(status().isUnauthorized());
    var a = jdbc.queryForMap("SELECT actor_type, actor_name, reason, high_risk, extra_json FROM audit_log WHERE object_id = ? AND action = '重置 2FA'",
        String.valueOf(sa1.id()));
    assertThat(a.get("actor_type")).isEqualTo("SERVER_CMD");
    assertThat(a.get("actor_name")).isEqualTo("服务器命令·Amos");
    assertThat(a.get("reason")).isEqualTo("手机丢了");
    assertThat(String.valueOf(a.get("extra_json"))).contains("\"loginUser\": \"amos\"").contains("SHA256:abc");
    assertThat(mailsTo(sa1.email())).singleElement().satisfies(m -> assertThat(decoded(m)).contains("你的 2FA 已被重置"));
    assertThat(mailsTo("alert1@example.test")).singleElement().satisfies(m -> assertThat(decoded(m)).contains("服务器命令·Amos"));
  }

  @Test
  @DisplayName("服务器命令的入口：令牌不对、不是从容器本机发来的 → 404（不暴露有这个接口）；宿主机核对不通过的也记一条高危审计\"拒绝·服务器命令\"")
  void 服务器命令入口的两道关() throws Exception {
    Staff f9 = staff("fn", "F9");
    String body = JSON.writeValueAsString(Map.of("staff", f9.email(), "operator", "Amos", "reason", "x"));
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/internal/ops/reset-2fa").header("X-Crm-Ops", "wrong")
        .contentType("application/json").content(body)).andExpect(status().isNotFound());
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/internal/ops/reset-2fa").with(r -> {
      r.setRemoteAddr("172.18.0.5");
      return r;
    }).header("X-Crm-Ops", opsToken()).contentType("application/json").content(body)).andExpect(status().isNotFound());
    assertThat(jdbc.queryForObject("SELECT totp_reset_at IS NULL FROM staff WHERE id = ?", Boolean.class, f9.id())).isTrue();
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/internal/ops/refused").header("X-Crm-Ops", opsToken())
        .contentType("application/json").content(JSON.writeValueAsString(Map.of("command", "reset-2fa", "operator", "Bob", "why", "登录名 bob 不在允许名单",
            "identity", Map.of("loginUser", "bob")))))
        .andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action = '拒绝·服务器命令' AND actor_name = '服务器命令·Bob' AND high_risk = 1",
        Integer.class)).isGreaterThanOrEqualTo(1);
  }

  @Test
  @DisplayName("AC-14-65 控制台 root 紧急路径（宿主机按 loginuid = 0 + 真控制台终端认出来，不过允许名单）：经办人记\"服务器命令·控制台 root·姓名\"，安全提醒里写明；loginuid 没锁定时写明\"未锁定，仅记录\"；应急加名单的入口已撤掉（404）")
  void AC_14_65_控制台root() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    var ops = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/internal/ops/reset-2fa").header("X-Crm-Ops", opsToken())
        .contentType("application/json");
    mvc.perform(ops.content(JSON.writeValueAsString(Map.of("staff", String.valueOf(sa1.id()), "operator", "Amos", "reason", "SSH 账号坏了",
        "identity", Map.of("path", "console-root", "loginUser", "root", "loginUid", "0", "tty", "tty1", "sshKeyFingerprint", "无", "loginuidLocked", "yes")))))
        .andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT actor_name FROM audit_log WHERE object_id = ? AND action = '重置 2FA' AND high_risk = 1", String.class,
        String.valueOf(sa1.id()))).isEqualTo("服务器命令·控制台 root·Amos");
    assertThat(mailsTo("alert1@example.test")).anySatisfy(m -> assertThat(decoded(m)).contains("服务器命令·控制台 root·Amos").contains("#" + sa1.id()));
    // loginuid 没锁定（默认不开加固，PR #10 运维安全审查 🔴1）：照样放行，但经办人、审计、安全提醒都写明"未锁定，仅记录"；没报锁定状态的也按没锁定算
    Staff sa2 = staff("sa", "SA2");
    sender.flush();
    SMTP.reset();
    mvc.perform(ops.content(JSON.writeValueAsString(Map.of("staff", String.valueOf(sa2.id()), "operator", "Amos", "reason", "SSH 账号坏了",
        "identity", Map.of("path", "console-root", "loginUser", "root", "loginUid", "0", "tty", "tty1", "sshKeyFingerprint", "无", "loginuidLocked", "no")))))
        .andExpect(status().isOk());
    var a = jdbc.queryForMap("SELECT actor_name, extra_json FROM audit_log WHERE object_id = ? AND action = '重置 2FA' AND high_risk = 1", String.valueOf(sa2.id()));
    assertThat(a.get("actor_name")).isEqualTo("服务器命令·控制台 root（未锁定，仅记录）·Amos");
    assertThat(String.valueOf(a.get("extra_json"))).contains("loginuidLocked").contains("no");
    assertThat(mailsTo("alert1@example.test")).anySatisfy(m -> assertThat(decoded(m)).contains("未锁定，仅记录").contains("#" + sa2.id()));
    assertThat(Reset2faService.serverActorName(Map.of("path", "console-root"), "Amos")).isEqualTo("服务器命令·控制台 root（未锁定，仅记录）·Amos");
    assertThat(Reset2faService.serverActorName(Map.of("path", "ssh-key", "loginuidLocked", "no"), "Amos")).isEqualTo("服务器命令·Amos");
    long audits = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Long.class);
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/internal/ops/event").header("X-Crm-Ops", opsToken())
        .contentType("application/json").content("{\"command\":\"operators add-temp root\"}")).andExpect(status().isNotFound());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Long.class)).as("撤掉的入口不记任何审计").isEqualTo(audits);
  }
}
