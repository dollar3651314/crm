package app.crm.portal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.time.LocalDateTime;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 门户 我的 › 安全 › 改登录密码（crm-proto-gap#1 第 1 项，原型 me 页"安全"卡）。前端复用找回密码的两个接口：
 * 已登录的客户把验证码发到自己的邮箱（{@code POST /api/portal/auth/code} purpose=reset）→ 验证码 + 新密码（{@code POST /api/portal/auth/reset-password}）。
 * 主流程：两台设备都登录着 → 在其中一台改密码 → 两个会话都失效（包括改密码的这一个）→ 旧密码登录不了、新密码能登录 → 审计一条，密码只写"已改"（AC-36-04 密码那一半）。
 * 意外：验证码错 / 新密码太弱 → 400，会话都还在、密码没变、审计不加；没登录也能走（就是找回密码），不另开口子。
 */
class PortalChangePasswordTest extends PortalTestSupport {
  static app.crm.arch.LeftoverRowsGuard.Marks marks;
  static final String NEW_PASSWORD = "Changed-pass-42";

  @org.junit.jupiter.api.BeforeAll
  static void markRows() {
    marks = app.crm.arch.TestRows.mark();
  }

  @org.junit.jupiter.api.AfterAll
  static void deleteRows() {
    app.crm.arch.TestRows.deleteSince(marks);
  }

  private Cookie login(String email, String password) throws Exception {
    return postJson("/api/portal/auth/login", Map.of("email", email, "password", password)).andExpect(status().isOk()).andReturn().getResponse()
        .getCookie("crm_portal");
  }

  private long audits(long customerId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'CUSTOMER' AND actor_id = ? AND action = '改登录密码'", Long.class, customerId);
  }

  private String hash(long customerId) {
    return jdbc.queryForObject("SELECT password_hash FROM customer WHERE id = ?", String.class, customerId);
  }

  @Test
  @DisplayName("AC-36-04 改登录密码主流程：两台设备都登录着，在一台上发码（发到本人邮箱）、改密码 → 两个会话都失效（含当前这个）→ 旧密码登录不了、新密码能登录；"
      + "审计一条（客户本人、客户资料、改登录密码），改后只写\"已改\"，整条审计里没有新旧密码")
  void 主流程() throws Exception {
    String email = uniqueEmail("chpwd");
    long id = seedVerifiedCustomer(email, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    Cookie here = login(email, PASSWORD);
    Cookie other = login(email, PASSWORD);
    getAs("/api/portal/auth/me", here).andExpect(status().isOk());
    getAs("/api/portal/auth/me", other).andExpect(status().isOk());

    postJson("/api/portal/auth/code", Map.of("email", email, "purpose", "reset"), here).andExpect(status().isOk());
    String code = codeSentTo(email);
    postJson("/api/portal/auth/reset-password", Map.of("email", email, "code", code, "password", NEW_PASSWORD), here).andExpect(status().isOk());

    getAs("/api/portal/auth/me", here).andExpect(status().isUnauthorized());
    getAs("/api/portal/auth/me", other).andExpect(status().isUnauthorized());
    postJson("/api/portal/auth/login", Map.of("email", email, "password", PASSWORD)).andExpect(status().isUnauthorized());
    assertThat(login(email, NEW_PASSWORD)).isNotNull();

    assertThat(audits(id)).isEqualTo(1);
    Map<String, Object> a = jdbc.queryForMap("SELECT actor_name, category, object_type, object_id, CAST(before_json AS CHAR) b, CAST(after_json AS CHAR) af,"
        + " CAST(extra_json AS CHAR) x, high_risk FROM audit_log WHERE actor_type = 'CUSTOMER' AND actor_id = ? AND action = '改登录密码'", id);
    assertThat(a.get("category")).isEqualTo("客户资料");
    assertThat(a.get("object_type")).isEqualTo("customer");
    assertThat(a.get("object_id")).isEqualTo(jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, id));
    assertThat((String) a.get("af")).contains("已改");
    assertThat(a.toString()).doesNotContain(NEW_PASSWORD).doesNotContain(PASSWORD).doesNotContain(code);
  }

  @Test
  @DisplayName("改登录密码的意外：验证码错、新密码太弱都 400，当前会话和另一台设备的会话都还在、密码没变、审计不加；用过的验证码不能再用")
  void 意外() throws Exception {
    String email = uniqueEmail("chpwdbad");
    long id = seedVerifiedCustomer(email, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    Cookie here = login(email, PASSWORD);
    Cookie other = login(email, PASSWORD);
    String before = hash(id);
    postJson("/api/portal/auth/code", Map.of("email", email, "purpose", "reset"), here).andExpect(status().isOk());
    String code = codeSentTo(email);
    String wrong = code.equals("000000") ? "111111" : "000000";

    postJson("/api/portal/auth/reset-password", Map.of("email", email, "code", wrong, "password", NEW_PASSWORD), here).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("CODE_INVALID"));
    assertThat(hash(id)).as("验证码错：密码没变").isEqualTo(before);
    assertThat(audits(id)).isZero();
    getAs("/api/portal/auth/me", here).andExpect(status().isOk());
    getAs("/api/portal/auth/me", other).andExpect(status().isOk());

    postJson("/api/portal/auth/reset-password", Map.of("email", email, "code", code, "password", "abc"), here).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("PASSWORD_WEAK"));
    assertThat(hash(id)).as("密码太弱：密码没变").isEqualTo(before);
    assertThat(audits(id)).isZero();
    getAs("/api/portal/auth/me", other).andExpect(status().isOk());

    postJson("/api/portal/auth/reset-password", Map.of("email", email, "code", code, "password", NEW_PASSWORD), here).andExpect(status().isOk());
    assertThat(audits(id)).isEqualTo(1);
    postJson("/api/portal/auth/reset-password", Map.of("email", email, "code", code, "password", "Again-pass-77"), login(email, NEW_PASSWORD))
        .andExpect(status().isBadRequest());
    assertThat(audits(id)).as("用过的验证码不能再用，审计不加").isEqualTo(1);
    assertThat(login(email, NEW_PASSWORD)).as("密码还是第一次改的").isNotNull();
  }
}
