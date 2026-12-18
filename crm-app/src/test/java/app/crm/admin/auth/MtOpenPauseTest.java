package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 暂停 / 恢复开户（XT-05 ★，第 2 轮 🔴H）：原因必填。没写原因、只写空白一律 400 REASON_REQUIRED，开关不动、不记"暂停开户 / 恢复开户"审计；
 * 写了原因才改开关，审计带原因、标高危。走真接口（登录、2FA、权限拦截器都在）。
 */
class MtOpenPauseTest extends AdminTestSupport {
  static final String KEY = "MT_OPEN_PAUSED";

  @org.springframework.beans.factory.annotation.Autowired
  app.crm.customer.api.Customers customers;

  @AfterEach
  void reopen() {
    jdbc.update("UPDATE sys_param SET param_value = '0' WHERE param_key = ?", KEY);
    jdbc.update("DELETE FROM sys_param WHERE param_key = 'REGISTER_PAUSED'");
  }

  String paused() {
    return jdbc.queryForObject("SELECT param_value FROM sys_param WHERE param_key = ?", String.class, KEY);
  }

  long audits(long staffId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'sys_param' AND object_id = ? AND actor_type = 'STAFF' AND actor_id = ? AND action IN ('暂停开户','恢复开户')",
        Long.class, KEY, staffId);
  }

  @Test
  @DisplayName("🔴H：暂停开户不写原因 / 只写空白 → 400 REASON_REQUIRED，开关和审计都不动；写了原因才暂停，审计带原因、高危")
  void pauseNeedsReason() throws Exception {
    Staff sa = staff("sa", "暂停开户SA");
    Cookie c = login(sa, OFFICE_IP);
    jdbc.update("UPDATE sys_param SET param_value = '0' WHERE param_key = ?", KEY);

    var noReason = body(postJson("/api/admin/mt/open/pause", OFFICE_IP, Map.of("paused", true, "confirm", true), c).andExpect(status().isBadRequest()));
    assertThat(noReason.get("code").asString()).isEqualTo("REASON_REQUIRED");
    var blank = body(postJson("/api/admin/mt/open/pause", OFFICE_IP, Map.of("paused", true, "reason", "   ", "confirm", true), c)
        .andExpect(status().isBadRequest()));
    assertThat(blank.get("code").asString()).isEqualTo("REASON_REQUIRED");
    assertThat(paused()).as("被拒：开关没动").isEqualTo("0");
    assertThat(audits(sa.id())).as("被拒：没记暂停审计").isZero();

    postJson("/api/admin/mt/open/pause", OFFICE_IP, Map.of("paused", true, "reason", "MT5 维护", "confirm", true), c).andExpect(status().isOk());
    assertThat(paused()).isEqualTo("1");
    var row = jdbc.queryForMap("SELECT reason, high_risk FROM audit_log WHERE object_type = 'sys_param' AND object_id = ? AND actor_type = 'STAFF' AND actor_id = ? AND action = '暂停开户'",
        KEY, sa.id());
    assertThat(row.get("reason")).isEqualTo("MT5 维护");
    assertThat(row.get("high_risk")).isIn(true, 1, 1L);
  }

  @Test
  @DisplayName("AC-01-06 应急开关\"注册\"（XT-05 ★）：关要写原因；关掉后门户 /config 带原因\"系统维护至 18:00\"、发验证码和提交注册都 403 REGISTER_PAUSED（message 是这句原因、不建验证码记录）；已有客户照常登录；打开后又能发码；开关两次都记高危审计；没有 XT-05 的 403")
  void registerSwitch() throws Exception {
    Staff sa = staff("sa", "应急开关SA");
    Staff op = staff("op", "应急开关运营");
    Cookie c = login(sa, OFFICE_IP);
    String swAudits = "SELECT COUNT(*) FROM audit_log WHERE object_type = 'sys_param' AND object_id = 'REGISTER_PAUSED'";
    long before = jdbc.queryForObject(swAudits, Long.class);
    Cookie opc = login(op, OFFICE_IP);
    getAs("/api/admin/register/switch", OFFICE_IP, opc).andExpect(status().isForbidden());
    assertThat(jdbc.queryForObject(swAudits, Long.class)).isEqualTo(before);
    postJson("/api/admin/register/switch", OFFICE_IP, Map.of("paused", true, "reason", "运营想关"), opc).andExpect(status().isForbidden());
    assertThat(jdbc.queryForObject(swAudits, Long.class)).as("没有 XT-05 关不了、不记开关审计").isEqualTo(before);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_param WHERE param_key = 'REGISTER_PAUSED' AND param_value <> ''", Long.class)).isZero();
    assertThat(body(getAs("/api/admin/register/switch", OFFICE_IP, c).andExpect(status().isOk())).get("paused").asBoolean()).isFalse();
    var noReason = body(postJson("/api/admin/register/switch", OFFICE_IP, Map.of("paused", true, "reason", "  "), c).andExpect(status().isBadRequest()));
    assertThat(noReason.get("code").asString()).isEqualTo("REASON_REQUIRED");

    String email = "regsw-" + System.nanoTime() + "@example.test";
    customers.create(new app.crm.customer.api.Customers.NewCustomer(email, email, new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder(4).encode("Passw0rd9"),
        "TH", "老客户", null, null, "NATURAL", null, "127.0.0.1", java.time.LocalDateTime.now()));

    postJson("/api/admin/register/switch", OFFICE_IP, Map.of("paused", true, "reason", "系统维护至 18:00"), c).andExpect(status().isOk());
    assertThat(body(getAs("/api/admin/register/switch", OFFICE_IP, c)).get("reason").asString()).isEqualTo("系统维护至 18:00");
    assertThat(body(getAs("/api/portal/auth/config", OFFICE_IP).andExpect(status().isOk())).get("registerPausedReason").asString()).isEqualTo("系统维护至 18:00");
    String visitor = "regsw-new-" + System.nanoTime() + "@example.test";
    var refused = body(postJson("/api/portal/auth/code", "203.0.113.77", Map.of("email", visitor, "purpose", "register", "country", "TH")).andExpect(status().isForbidden()));
    assertThat(refused.get("code").asString()).isEqualTo("REGISTER_PAUSED");
    assertThat(refused.get("message").asString()).isEqualTo("系统维护至 18:00");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_email_code WHERE email_lc = ?", Long.class, visitor)).as("发不了验证码").isZero();
    var reg = body(postJson("/api/portal/auth/register", "203.0.113.77",
        Map.of("email", visitor, "code", "123456", "password", "Passw0rd9", "country", "TH", "name", "新访客"), new Cookie[0]).andExpect(status().isForbidden()));
    assertThat(reg.get("code").asString()).isEqualTo("REGISTER_PAUSED");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE email_lc = ?", Long.class, visitor)).isZero();
    postJson("/api/portal/auth/login", "203.0.113.78", Map.of("email", email, "password", "Passw0rd9")).andExpect(status().isOk());

    postJson("/api/admin/register/switch", OFFICE_IP, Map.of("paused", false), c).andExpect(status().isOk());
    assertThat(body(getAs("/api/portal/auth/config", OFFICE_IP)).get("registerPausedReason").asString()).isEmpty();
    postJson("/api/portal/auth/code", "203.0.113.79", Map.of("email", visitor, "purpose", "register", "country", "TH")).andExpect(status().isOk());
    List<String> acts = jdbc.queryForList("SELECT action FROM audit_log WHERE object_type = 'sys_param' AND object_id = 'REGISTER_PAUSED' AND actor_type = 'STAFF' AND actor_id = ? AND high_risk = 1 ORDER BY id",
        String.class, sa.id());
    assertThat(acts).containsExactly("关闭注册", "打开注册");
  }
}
