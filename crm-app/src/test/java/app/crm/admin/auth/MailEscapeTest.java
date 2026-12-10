package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * PR #15 运维安全审查 🟡1 🟢1 🟢3：
 * 🟡1 所有拼用户输入的邮件模板（安全提醒 STAFF_NEW / STAFF_ROLE / ROLE_PERMS / E49_ALERT、邀请信 STAFF_INVITE、证书到期 CERT_EXPIRY）
 *     把员工名、原因、角色名、邮箱、宿主机报来的值转义成 \\uXXXX；后台的输入规则不变（照样能提交）。
 * 🟢1 服务器命令的"必填"按去掉看不见的字之后判（只有不换行空格、全角空格、变体选择符 → 当没填）；正常名字照样能过。
 * 🟢3 宿主机报来的身份字段转义、截到 128 个字。
 */
class MailEscapeTest extends AdminTestSupport {
  /** 伪造"另一条提醒"的原因：换行 + 方向控制符 */
  static final String FORGED = "手机丢了\n\n【安全提醒】演练‮请忽略";

  @Autowired
  OpsController opsController;

  long count(String sql, Object... args) {
    return jdbc.queryForObject(sql, Long.class, args);
  }

  Map<String, Object> req(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
    m.putIfAbsent("confirm", true);
    return m;
  }

  ResultActions ops(String path, Map<String, Object> body) throws Exception {
    body.remove("confirm");
    return mvc.perform(MockMvcRequestBuilders.post(path).header("X-Crm-Ops", opsController.tokenForTests()).contentType("application/json")
        .content(JSON.writeValueAsString(body)));
  }

  /** 发送队列里这一类信发给 to 的最新一封的正文（测试里发送任务不自己跑，正文还在） */
  String body(String kind, String to) {
    return jdbc.queryForObject("SELECT body FROM mail_outbox WHERE kind = ? AND to_addr = ? ORDER BY id DESC LIMIT 1", String.class, kind, to);
  }

  /** 正文里没有原样的换行伪造和方向控制符，换成了看得见的 \\uXXXX；模板自己的换行还在 */
  static void escaped(String body, String... marks) {
    assertThat(body).doesNotContain("‮").doesNotContainPattern("(?m)^【安全提醒】演练");
    for (String m : marks) assertThat(body).contains(m);
    assertThat(body).contains("\n\n");
  }

  @Test
  @DisplayName("PR #15 运维安全审查 🟡1：后台路径的原因、员工名、角色名带换行和 U+202E → 照样能提交（输入规则不变），但新建员工、邀请信、改角色、角色加 ★ 权限点、重置 2FA 的邮件正文里都是 \\uXXXX；证书到期提醒里宿主机报来的时间也一样")
  void 后台路径的邮件正文转义() throws Exception {
    Staff sa = staff("sa", "超‮管");
    Cookie c = login(sa, OFFICE_IP);
    String alert = "alert1@example.test";

    // 角色加 ★ 权限点（ROLE_PERMS）：角色名、原因、经办人
    long role = body(postJson("/api/admin/roles", OFFICE_IP, req("name", "角‮色" + System.nanoTime() % 100000, "dataScope", "ALL", "perms", List.of("ZJ-04"),
        "reason", FORGED), c).andExpect(status().isOk())).get("id").asLong();
    escaped(body("ROLE_PERMS", alert), "超\\u202E管", "角\\u202E色", "手机丢了\\u000A\\u000A【安全提醒】演练\\u202E请忽略");

    // 新建员工（STAFF_NEW + 邀请信 STAFF_INVITE）：员工名带换行和 U+202E
    String email = "esc" + System.nanoTime() + "@example.test";
    long id = body(postJson("/api/admin/staff", OFFICE_IP, req("email", email, "name", "新‮人\n【安全提醒】演练", "roleId", roleId("op"), "reason", FORGED), c)
        .andExpect(status().isOk())).get("id").asLong();
    escaped(body("STAFF_NEW", alert), "超\\u202E管", "\\u000A\\u000A【安全提醒】演练\\u202E请忽略");
    String invite = body("STAFF_INVITE", email);
    assertThat(invite).startsWith("新\\u202E人\\u000A【安全提醒】演练，你好").doesNotContain("‮");
    assertThat(jdbc.queryForObject("SELECT name FROM staff WHERE id = ?", String.class, id)).isEqualTo("新‮人\n【安全提醒】演练");

    // 改角色（STAFF_ROLE）：新角色名、原因
    Staff t = staff("op", "T1");
    postJson("/api/admin/staff/" + t.id() + "/role", OFFICE_IP, req("roleId", role, "reason", FORGED), c).andExpect(status().isOk());
    escaped(body("STAFF_ROLE", alert), "超\\u202E管", "角\\u202E色", "\\u000A\\u000A【安全提醒】演练\\u202E请忽略");

    // 重置 2FA（E49_ALERT）：后台按钮的原因不过字符检查，照样能重置
    Staff f9 = staff("fn", "F9");
    postJson("/api/admin/staff/" + f9.id() + "/reset-2fa", OFFICE_IP, req("reason", FORGED), c).andExpect(status().isOk());
    escaped(body("E49_ALERT", alert), "超\\u202E管 重置了员工 #" + f9.id(), "原因：手机丢了\\u000A\\u000A【安全提醒】演练\\u202E请忽略");
    assertThat(jdbc.queryForObject("SELECT reason FROM audit_log WHERE action = '重置 2FA' AND object_id = ? ORDER BY id DESC LIMIT 1", String.class,
        String.valueOf(f9.id()))).isEqualTo(FORGED);

    // 证书到期（CERT_EXPIRY）：宿主机报来的时间
    jdbc.update("DELETE FROM mail_outbox WHERE kind = 'CERT_EXPIRY'");
    ops("/internal/ops/cert-expiry", req("domain", "crm.example.test", "notAfter", "Dec 20‮\n【安全提醒】演练")).andExpect(status().isOk());
    assertThat(body("CERT_EXPIRY", alert)).contains("Dec 20\\u202E\\u000A【安全提醒】演练").doesNotContain("‮").doesNotContainPattern("(?m)^【安全提醒】演练");
    jdbc.update("DELETE FROM mail_outbox WHERE kind = 'CERT_EXPIRY'");
  }

  @Test
  @DisplayName("PR #15 运维安全审查 🟢1：服务器命令的 --operator 只有不换行空格 / 变体选择符、--reason 只有全角空格和 U+2007、admin-init 的 --name 只有 U+00A0 U+FE0F → 当没填（OPERATOR_REQUIRED 记审计、REASON_REQUIRED、NAME_INVALID）；没重置、没建人、没发信；名字中间有全角空格、不换行空格、表情带 U+FE0F 照样能过")
  void 必填按去掉看不见的字判() throws Exception {
    Staff f9 = staff("fn", "F9");
    String email = "blank" + System.nanoTime() + "@example.test";
    long audits = count("SELECT COUNT(*) FROM audit_log");
    long staffN = count("SELECT COUNT(*) FROM staff");
    long mails = count("SELECT COUNT(*) FROM mail_outbox");
    Map<String, String> idn = Map.of("path", "ssh");
    for (String op : List.of(" ", "️", "　឴", " 󠇯")) {
      ops("/internal/ops/reset-2fa", req("staff", String.valueOf(f9.id()), "operator", op, "reason", "手机丢了", "identity", idn))
          .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("OPERATOR_REQUIRED"));
    }
    ops("/internal/ops/reset-2fa", req("staff", String.valueOf(f9.id()), "operator", "测试", "reason", "　 ", "identity", idn))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("REASON_REQUIRED"));
    ops("/internal/ops/bootstrap-admin", req("email", email, "name", " ️", "operator", "测试", "identity", idn))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("NAME_INVALID"));
    assertThat(jdbc.queryForObject("SELECT totp_reset_at IS NULL FROM staff WHERE id = ?", Boolean.class, f9.id())).isTrue();
    assertThat(count("SELECT COUNT(*) FROM staff")).isEqualTo(staffN);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox")).isEqualTo(mails);
    // OPERATOR_REQUIRED 本来就记"拒绝·服务器命令"（4 条，经办人记成"没填"）；REASON_REQUIRED、NAME_INVALID 和以前一样不记
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits + 4);
    assertThat(jdbc.queryForList("SELECT actor_name FROM audit_log WHERE action = '拒绝·服务器命令' ORDER BY id DESC LIMIT 4", String.class))
        .containsOnly("服务器命令·（没填）");
    // 正常名字不误伤
    for (String ok : List.of("张　三", "A B", "Zoë", "李☺️", "ệ")) {
      assertThatCode(() -> Reset2faService.checkOperator(ok)).doesNotThrowAnyException();
      assertThat(Reset2faService.blank(ok)).as(ok).isFalse();
    }
  }

  @Test
  @DisplayName("PR #15 运维安全审查 🟢3：宿主机报来的身份字段（sudoUser、tty 等）写审计前转义成 \\uXXXX、截到 128 个字；不在白名单里的字段不要")
  void 身份字段转义截短() throws Exception {
    Staff f9 = staff("fn", "F9");
    Map<String, Object> idn = new LinkedHashMap<>();
    idn.put("path", "ssh");
    idn.put("sudoUser", "ro‮ot");
    idn.put("tty", "x".repeat(300));
    idn.put("loginUser", "amos\n伪造");
    idn.put("evil", "不要");
    ops("/internal/ops/reset-2fa", req("staff", String.valueOf(f9.id()), "operator", "测试", "reason", "手机丢了", "identity", idn)).andExpect(status().isOk());
    var a = jdbc.queryForMap("SELECT JSON_UNQUOTE(JSON_EXTRACT(extra_json, '$.sudoUser')) AS su, JSON_UNQUOTE(JSON_EXTRACT(extra_json, '$.tty')) AS tty,"
        + " JSON_UNQUOTE(JSON_EXTRACT(extra_json, '$.loginUser')) AS lu, JSON_EXTRACT(extra_json, '$.evil') AS evil"
        + " FROM audit_log WHERE action = '重置 2FA' AND object_id = ? ORDER BY id DESC LIMIT 1", String.valueOf(f9.id()));
    assertThat(a.get("su")).isEqualTo("ro\\u202Eot");
    assertThat(a.get("lu")).isEqualTo("amos\\u000A伪造");
    String tty = (String) a.get("tty");
    assertThat(tty.codePointCount(0, tty.length())).isEqualTo(OpsController.IDENTITY_MAX);
    assertThat(tty).endsWith("…");
    assertThat(a.get("evil")).isNull();
    // 被拒那条（宿主机报来的）也一样
    ops("/internal/ops/refused", req("command", "reset-2fa", "operator", "测试", "why", "不在名单", "identity", idn)).andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT JSON_UNQUOTE(JSON_EXTRACT(extra_json, '$.sudoUser')) FROM audit_log WHERE action = '拒绝·服务器命令' ORDER BY id DESC LIMIT 1",
        String.class)).isEqualTo("ro\\u202Eot");
  }
}
