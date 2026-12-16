package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 后台会话查询 {@code GET /api/admin/auth/session}（PR #29 第 3 轮 🟡1）：Web 的 Nginx 对带请求体的后台请求在读请求体之前问这里。
 * 错误码和拦截器（{@code /api/admin/me}）逐个对得上；只读：不作废、不刷新活跃时间。
 */
class AdminSessionCheckTest extends AdminTestSupport {
  static final String URL = "/api/admin/auth/session";

  @Test
  @DisplayName("没 Cookie、乱填 → 401 UNAUTHORIZED（码在 X-Crm-Code 头，没有响应体）；登录后 204；退出后 401 SESSION_REVOKED，和 /me 一致")
  void 有效与无效() throws Exception {
    getAs(URL, OFFICE_IP).andExpect(status().isUnauthorized()).andExpect(header().string("X-Crm-Code", "UNAUTHORIZED"));
    var bad = getAs(URL, OFFICE_IP, new Cookie("crm_admin", "abc")).andExpect(status().isUnauthorized())
        .andExpect(header().string("X-Crm-Code", "UNAUTHORIZED")).andReturn();
    assertThat(bad.getResponse().getContentAsString()).isEmpty();
    Staff f9 = staff("fn", "F9");
    Cookie c = login(f9, OFFICE_IP);
    getAs(URL, OFFICE_IP, c).andExpect(status().isNoContent()).andExpect(header().doesNotExist("X-Crm-Code"));
    postJson("/api/admin/auth/logout", OFFICE_IP, Map.of(), c).andExpect(status().isOk());
    getAs(URL, OFFICE_IP, c).andExpect(status().isUnauthorized()).andExpect(header().string("X-Crm-Code", "SESSION_REVOKED"));
  }

  @Test
  @DisplayName("只读：查询不刷新活跃时间（29 分钟时查 204，再过 2 分钟查 SESSION_IDLE），也不作废（查到空闲后 /me 自己再判一次、同一个码）")
  void 不刷新不作废() throws Exception {
    Staff f9 = staff("fn", "F9");
    Cookie c = login(f9, OFFICE_IP);
    clock.advance(Duration.ofMinutes(29));
    getAs(URL, OFFICE_IP, c).andExpect(status().isNoContent());
    clock.advance(Duration.ofMinutes(2));
    getAs(URL, OFFICE_IP, c).andExpect(status().isUnauthorized()).andExpect(header().string("X-Crm-Code", "SESSION_IDLE"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM admin_session WHERE token_hash = ? AND revoked_at IS NULL", Integer.class, Tokens.sha256(c.getValue())))
        .as("查询没作废会话").isEqualTo(1);
    getAs("/api/admin/me", OFFICE_IP, c).andExpect(status().isUnauthorized()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("SESSION_IDLE"));
  }

  @Test
  @DisplayName("满 12 小时 SESSION_EXPIRED；员工被禁用 SESSION_REVOKED")
  void 过期和禁用() throws Exception {
    Staff f9 = staff("fn", "F9");
    Cookie c = login(f9, OFFICE_IP);
    jdbc.update("UPDATE staff SET status = 'DISABLED' WHERE id = ?", f9.id());
    getAs(URL, OFFICE_IP, c).andExpect(status().isUnauthorized()).andExpect(header().string("X-Crm-Code", "SESSION_REVOKED"));
    jdbc.update("UPDATE staff SET status = 'ACTIVE' WHERE id = ?", f9.id());
    getAs(URL, OFFICE_IP, c).andExpect(status().isNoContent());
    clock.set(T0.plus(Duration.ofHours(12)).plusSeconds(1));
    getAs(URL, OFFICE_IP, c).andExpect(status().isUnauthorized()).andExpect(header().string("X-Crm-Code", "SESSION_EXPIRED"));
  }

  @Test
  @DisplayName("白名单外的 IP：先查 IP → 403 IP_DENIED（会话有效也一样，和拦截器顺序一致）")
  void 白名单外() throws Exception {
    allowIp("203.0.113.0/24");
    Staff f9 = staff("fn", "F9");
    Cookie c = login(f9, OFFICE_IP);
    getAs(URL, "198.51.100.7", c).andExpect(status().isForbidden()).andExpect(header().string("X-Crm-Code", "IP_DENIED"));
    getAs(URL, "198.51.100.7").andExpect(status().isForbidden()).andExpect(header().string("X-Crm-Code", "IP_DENIED"));
    getAs(URL, OFFICE_IP, c).andExpect(status().isNoContent());
  }
}
