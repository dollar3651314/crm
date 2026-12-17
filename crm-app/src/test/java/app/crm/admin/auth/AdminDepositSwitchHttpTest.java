package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

/**
 * 入金开关（XT-05 ★）走真 HTTP：空原因 400 REASON_REQUIRED、超过 200 字 400 REASON_TOO_LONG、没有 XT-05 403、
 * 有 XT-05 200 并写库（顺带断言高危审计带原因）。登录、2FA、权限拦截器都在这条路上。
 */
class AdminDepositSwitchHttpTest extends AdminTestSupport {

  @AfterEach
  void clearSwitch() {
    jdbc.update("DELETE FROM sys_param WHERE param_key IN ('DEPOSIT_ENABLED','DEPOSIT_PAUSE_REASON')");
  }

  private ResultActions putJson(String url, String ip, Map<String, ?> body, Cookie cookie) throws Exception {
    return mvc.perform(put(url).with(r -> {
      r.setRemoteAddr(ip);
      return r;
    }).cookie(cookie).contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(body)));
  }

  @Test
  @DisplayName("AC-04-03 入金开关 HTTP：空原因 400 REASON_REQUIRED、超 200 字 400 REASON_TOO_LONG、没有 XT-05 403、有 XT-05 200 并写库 + 高危审计")
  void depositSwitchOverHttp() throws Exception {
    Staff sa = staff("sa", "入金开关SA");
    Staff op = staff("op", "入金开关运营");
    Cookie c = login(sa, OFFICE_IP);
    Cookie opc = login(op, OFFICE_IP);

    var noReason = body(putJson("/api/admin/settings/deposit", OFFICE_IP, Map.of("enabled", false, "reason", "  "), c)
        .andExpect(status().isBadRequest()));
    assertThat(noReason.get("code").asString()).isEqualTo("REASON_REQUIRED");
    var tooLong = body(putJson("/api/admin/settings/deposit", OFFICE_IP, Map.of("enabled", false, "reason", "长".repeat(201)), c)
        .andExpect(status().isBadRequest()));
    assertThat(tooLong.get("code").asString()).isEqualTo("REASON_TOO_LONG");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_param WHERE param_key = 'DEPOSIT_ENABLED' AND param_value = '0'", Long.class))
        .as("被拒：开关没关").isZero();

    putJson("/api/admin/settings/deposit", OFFICE_IP, Map.of("enabled", false, "reason", "运营想关"), opc).andExpect(status().isForbidden());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_param WHERE param_key = 'DEPOSIT_ENABLED' AND param_value = '0'", Long.class))
        .as("没有 XT-05 关不了").isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'sys_param' AND object_id = 'DEPOSIT_ENABLED' AND actor_type = 'STAFF' AND actor_id = ? AND actor_name = ?",
        Long.class, op.id(), op.name())).as("没有 XT-05：不记开关审计").isZero();

    var ok = body(putJson("/api/admin/settings/deposit", OFFICE_IP, Map.of("enabled", false, "reason", "TopUP 维护"), c)
        .andExpect(status().isOk()));
    assertThat(ok.get("enabled").asBoolean()).isFalse();
    assertThat(ok.get("reason").asString()).isEqualTo("TopUP 维护");
    assertThat(jdbc.queryForObject("SELECT param_value FROM sys_param WHERE param_key = 'DEPOSIT_ENABLED'", String.class)).isEqualTo("0");
    assertThat(jdbc.queryForObject("SELECT param_value FROM sys_param WHERE param_key = 'DEPOSIT_PAUSE_REASON'", String.class))
        .isEqualTo("TopUP 维护");
    var row = jdbc.queryForMap("SELECT reason, high_risk FROM audit_log WHERE object_type = 'sys_param' AND object_id = 'DEPOSIT_ENABLED'"
        + " AND action = '关入金' AND actor_type = 'STAFF' AND actor_id = ? AND actor_name = ?", sa.id(), sa.name());
    assertThat(row.get("reason")).isEqualTo("TopUP 维护");
    assertThat(row.get("high_risk")).isIn(true, 1, 1L);

    var on = body(putJson("/api/admin/settings/deposit", OFFICE_IP, Map.of("enabled", true, "reason", ""), c).andExpect(status().isOk()));
    assertThat(on.get("enabled").asBoolean()).isTrue();
    assertThat(jdbc.queryForObject("SELECT param_value FROM sys_param WHERE param_key = 'DEPOSIT_ENABLED'", String.class)).isEqualTo("1");
  }
}
