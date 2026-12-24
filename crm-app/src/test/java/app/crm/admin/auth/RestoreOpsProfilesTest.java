package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/** 第 7 批 B7-6 #158 审查 🟡3：服务器命令问 crm-app 实际生效的 profile（只回 profile 名）；没令牌、令牌不对 → 404（和别的 /internal/ops 一样） */
class RestoreOpsProfilesTest extends AdminTestSupport {
  @Autowired OpsController ops;

  @Test
  @DisplayName("B7-6 /internal/ops/profiles：带令牌回实际生效的 profile（这套上下文是 test）；没令牌、令牌不对 → 404")
  void profiles() throws Exception {
    mvc.perform(MockMvcRequestBuilders.post("/internal/ops/profiles").header("X-Crm-Ops", ops.tokenForTests()).contentType("application/json").content("{}"))
        .andExpect(status().isOk()).andExpect(content().json("{\"profiles\":[\"test\"]}", org.springframework.test.json.JsonCompareMode.STRICT));
    long audits = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Long.class);
    mvc.perform(MockMvcRequestBuilders.post("/internal/ops/profiles").contentType("application/json").content("{}")).andExpect(status().isNotFound());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Long.class)).as("被拒不留东西（只读接口，核对审计条数没变）").isEqualTo(audits);
    mvc.perform(MockMvcRequestBuilders.post("/internal/ops/profiles").header("X-Crm-Ops", "x" + ops.tokenForTests()).contentType("application/json").content("{}"))
        .andExpect(status().isNotFound());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Long.class)).isEqualTo(audits);
    // crm-arch-hardening#2：来源地址只按 IP 字面量认（InetAddress.ofLiteral，不查 DNS）——"localhost" 不算本机，带对的令牌也 404
    mvc.perform(MockMvcRequestBuilders.post("/internal/ops/profiles").with(r -> {
      r.setRemoteAddr("localhost");
      return r;
    }).header("X-Crm-Ops", ops.tokenForTests()).contentType("application/json").content("{}")).andExpect(status().isNotFound());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Long.class)).isEqualTo(audits);
  }
}
