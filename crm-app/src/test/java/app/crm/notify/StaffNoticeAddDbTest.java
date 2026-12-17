package app.crm.notify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.notify.api.Notices;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** 第 3 批 B3-3 我方登记：notify 的 api 发员工站内信（别的模块不再直接写 staff_notice）。 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-staff-notice-add")
@ActiveProfiles("test")
class StaffNoticeAddDbTest {
  @Autowired
  Notices notices;
  @Autowired
  JdbcTemplate jdbc;

  private long staff(String status) {
    String email = "notice-" + System.nanoTime() + "@example.test";
    long role = jdbc.queryForObject("SELECT id FROM role ORDER BY id LIMIT 1", Long.class);
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at) VALUES (?,?,?,?,?,'x',?)",
        email, email, "站内信员工", role, status, LocalDateTime.now());
    return jdbc.queryForObject("SELECT id FROM staff WHERE email = ?", Long.class, email);
  }

  private List<Map<String, Object>> rows(long staffId) {
    return jdbc.queryForList("SELECT type, event_code, params_json, object_type, object_id, source_key FROM staff_notice WHERE recipient_staff_id = ?",
        staffId);
  }

  @Test
  @DisplayName("写一条：类型、事件号、参数 JSON、跳转对象、sourceKey 都照传；同一 sourceKey 再写返回 false、不多一行")
  void addThenDuplicate() {
    long s = staff("ACTIVE");
    String key = "E-11_FTD:sales:" + s + ":DEP-" + System.nanoTime();
    Map<String, Object> p = Map.of("customerNo", "C123", "amount", "100.00", "fundTxNo", "DEP-261217-000001");
    assertThat(notices.add(s, "FUNDS", "E-11", p, "fund_tx", "42", key)).isTrue();
    assertThat(notices.add(s, "FUNDS", "E-11", p, "fund_tx", "42", key)).isFalse();
    List<Map<String, Object>> r = rows(s);
    assertThat(r).hasSize(1);
    assertThat(r.get(0)).containsEntry("type", "FUNDS").containsEntry("event_code", "E-11").containsEntry("object_type", "fund_tx")
        .containsEntry("object_id", "42").containsEntry("source_key", key);
    assertThat(String.valueOf(r.get(0).get("params_json"))).contains("\"customerNo\"").contains("C123").contains("DEP-261217-000001");
  }

  @Test
  @DisplayName("不在职的员工不写（TZ-7），返回 false")
  void inactiveSkipped() {
    long s = staff("DISABLED");
    assertThat(notices.add(s, "FUNDS", "E-11", Map.of("amount", "1.00"), "fund_tx", "1", "E-11:test:" + System.nanoTime())).isFalse();
    assertThat(rows(s)).isEmpty();
  }

  @Test
  @DisplayName("类型不在 7 类里、事件号或 sourceKey 为空 / 超长：抛错、不写")
  void badInput() {
    long s = staff("ACTIVE");
    assertThatThrownBy(() -> notices.add(s, "DEPOSIT", "E-11", Map.of(), null, null, "k1-" + s)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> notices.add(s, "FUNDS", "", Map.of(), null, null, "k2-" + s)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> notices.add(s, "FUNDS", "E-11", Map.of(), null, null, "x".repeat(97))).isInstanceOf(IllegalArgumentException.class);
    assertThat(rows(s)).isEmpty();
  }
}
