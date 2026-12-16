package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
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

  @AfterEach
  void reopen() {
    jdbc.update("UPDATE sys_param SET param_value = '0' WHERE param_key = ?", KEY);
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
}
