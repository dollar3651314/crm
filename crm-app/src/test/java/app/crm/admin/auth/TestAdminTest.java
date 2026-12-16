package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/** 测试管理员（开发计划 07 第 2 节，照 Trading）：只认令牌的 SHA-256；只能调允许列表里的接口；IP 白名单照样查。令牌是测试里现编的假值。 */
// 单独的服务器命令令牌文件：另一套 Spring 上下文，用同一个文件会把 Reset2faTest 的令牌覆盖掉
@SpringBootTest(properties = {"crm.e2e.admin-token-sha256=" + TestAdminTest.HASH, "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-test-admin"})
@ActiveProfiles("test")
class TestAdminTest {
  static final String TOKEN = "test-only-admin-token-not-a-secret";
  /** printf %s test-only-admin-token-not-a-secret | sha256sum */
  static final String HASH = "d05bf0406b4d05bb78c1e09585e03f25840a48d6eab25c42262e596733ca1cf0";

  @Autowired
  WebApplicationContext wac;
  @Autowired
  TestAdmin testAdmin;
  @Autowired
  JdbcTemplate jdbc;
  MockMvc mvc;

  @BeforeEach
  void setUp() {
    mvc = MockMvcBuilders.webAppContextSetup(wac).build();
  }

  @Test
  @DisplayName("令牌对 → 我是谁 = 测试管理员；令牌不对 → 401；允许列表以外（重置 2FA）→ 403")
  void 测试管理员() throws Exception {
    String token = TOKEN;
    mvc.perform(get("/api/admin/me").header(TestAdmin.HEADER, token)).andExpect(status().isOk()).andExpect(jsonPath("$.testAdmin").value(true))
        .andExpect(jsonPath("$.superAdmin").value(false)).andExpect(jsonPath("$.dataScope").value("OWN"));
    mvc.perform(get("/api/admin/me").header(TestAdmin.HEADER, "wrong")).andExpect(status().isUnauthorized());
    long audits = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action = '重置 2FA'", Long.class);
    long pending = jdbc.queryForObject("SELECT COUNT(*) FROM staff WHERE totp_reset_at IS NOT NULL", Long.class);
    mvc.perform(post("/api/admin/staff/1/reset-2fa").header(TestAdmin.HEADER, token).contentType("application/json").content("{\"reason\":\"x\",\"confirm\":true}"))
        .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("TEST_ADMIN_FORBIDDEN"));
    // 被拒：没重置任何人的 2FA、没记"重置 2FA"审计
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action = '重置 2FA'", Long.class)).isEqualTo(audits);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM staff WHERE totp_reset_at IS NOT NULL", Long.class)).isEqualTo(pending);
  }

  @Test
  @DisplayName("会话查询（PR #29 第 3 轮 🟡1，Nginx 在读后台请求体之前问）：测试管理员令牌对 → 204（随后的接口照样按允许列表 403）；不对 → 401 UNAUTHORIZED")
  void 会话查询() throws Exception {
    mvc.perform(get("/api/admin/auth/session").header(TestAdmin.HEADER, TOKEN)).andExpect(status().isNoContent());
    mvc.perform(get("/api/admin/auth/session").header(TestAdmin.HEADER, "wrong")).andExpect(status().isUnauthorized())
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("X-Crm-Code", "UNAUTHORIZED"));
  }

  @Test
  @DisplayName("没带非生产 profile（按生产对待）时就算配了哈希也不开（生产另由 ProductionGuard 拒绝启动）")
  void 生产不开() {
    var env = new org.springframework.mock.env.MockEnvironment();
    org.assertj.core.api.Assertions.assertThat(new TestAdmin(HASH, env).enabled()).isFalse();
    env.setActiveProfiles("staging");
    org.assertj.core.api.Assertions.assertThat(new TestAdmin(HASH, env).enabled()).isTrue();
    org.assertj.core.api.Assertions.assertThat(testAdmin.enabled()).isTrue();
  }
}
