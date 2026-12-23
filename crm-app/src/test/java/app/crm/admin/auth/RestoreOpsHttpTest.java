package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;

/**
 * 第 7 批 B7-4：{@code /internal/ops/restore/confirm-preview}、{@code /confirm} 的 HTTP 层（两道关、--operator 核对、拒绝不改东西）。
 * 清单、执行顺序、并发在 funds/contract/RestoreConfirmDbTest。
 */
class RestoreOpsHttpTest extends AdminTestSupport {
  static final String PREVIEW = "/internal/ops/restore/confirm-preview";
  static final String CONFIRM = "/internal/ops/restore/confirm";
  static final Map<String, String> IDN = Map.of("path", "ssh-key", "loginUser", "amos", "loginUid", "1000", "sshKeyFingerprint", "SHA256:r");

  @Autowired
  OpsController opsController;

  /** 清单是全表的：别的用例留下的待确认类单子先挪开（同 RestoreConfirmDbTest），结束改回 */
  final Map<Long, String[]> parked = new java.util.HashMap<>();

  @org.junit.jupiter.api.BeforeEach
  void park() {
    jdbc.query("SELECT id, status, restore_check FROM fund_tx WHERE status IN ('PENDING_FIN_CONFIRM','APPROVED_WAITING') OR restore_check='PENDING_CHECK'",
        rs -> {
          parked.put(rs.getLong(1), new String[] {rs.getString(2), rs.getString(3)});
        });
    for (Long id : parked.keySet()) jdbc.update("UPDATE fund_tx SET status='PARKED', restore_check='PARKED' WHERE id=?", id);
  }

  @AfterEach
  void clear() {
    jdbc.update("DELETE FROM restore_state");
    for (var e : parked.entrySet()) jdbc.update("UPDATE fund_tx SET status=?, restore_check=? WHERE id=?", e.getValue()[0], e.getValue()[1], e.getKey());
  }

  ResultActions ops(String path, String token, Map<String, ?> body) throws Exception {
    var b = MockMvcRequestBuilders.post(path).contentType("application/json").content(JSON.writeValueAsString(body));
    if (token != null) b.header("X-Crm-Ops", token);
    return mvc.perform(b);
  }

  static Map<String, Object> body(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
    return m;
  }

  long count(String sql) {
    return jdbc.queryForObject(sql, Long.class);
  }

  /** 除"拒绝·服务器命令"以外的审计条数（被拒的请求不许写别的审计，尤其"恢复数据确认"） */
  long otherAudits() {
    return count("SELECT COUNT(*) FROM audit_log WHERE action <> '拒绝·服务器命令'");
  }

  boolean pending() {
    return Boolean.TRUE.equals(jdbc.queryForObject("SELECT pending FROM restore_state WHERE id=1", Boolean.class));
  }

  void openGate() {
    jdbc.update("DELETE FROM restore_state");
    LocalDateTime now = LocalDateTime.now();
    jdbc.update("INSERT INTO restore_state (id, pending, restored_at_utc, restore_point_utc) VALUES (1, 1, ?, ?)", Timestamp.valueOf(now.minusHours(1)),
        Timestamp.valueOf(now.minusHours(2)));
  }

  static final String REFUSED = "SELECT COUNT(*) FROM audit_log WHERE action = '拒绝·服务器命令' AND extra_json LIKE '%restore-confirm%'";
  static final String LOGS = "SELECT COUNT(*) FROM restore_confirm_log";
  static final String CONFIRMED = "SELECT COUNT(*) FROM audit_log WHERE action = '恢复数据确认'";

  @Test
  @DisplayName("B7-4 HTTP：没令牌 / 错令牌 → 404，什么都不记；没填 --operator → 400、记拒绝，不改 pending；不在待确认 → 409")
  void refusedAtTheDoor() throws Exception {
    openGate();
    String token = opsController.tokenForTests();
    long r0 = count(REFUSED), l0 = count(LOGS), c0 = count(CONFIRMED), o0 = otherAudits();
    ops(PREVIEW, null, body("operator", "Amos", "identity", IDN)).andExpect(status().isNotFound());
    assertThat(otherAudits()).isEqualTo(o0);
    ops(CONFIRM, "wrong", body("operator", "Amos", "identity", IDN, "digest", "x", "inputCount", 0)).andExpect(status().isNotFound());
    assertThat(otherAudits()).isEqualTo(o0);
    assertThat(count(REFUSED)).as("令牌不对不记拒绝（和别的服务器命令一样）").isEqualTo(r0);
    assertThat(count(LOGS)).isEqualTo(l0);
    assertThat(pending()).isTrue();

    ops(CONFIRM, token, body("identity", IDN, "digest", "x", "inputCount", 0)).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("OPERATOR_REQUIRED"));
    assertThat(otherAudits()).isEqualTo(o0);
    assertThat(count(REFUSED)).as("没填执行人记一条拒绝").isEqualTo(r0 + 1);
    assertThat(count(LOGS)).isEqualTo(l0);
    assertThat(count(CONFIRMED)).isEqualTo(c0);
    assertThat(pending()).isTrue();

    jdbc.update("UPDATE restore_state SET pending=0 WHERE id=1");
    ops(PREVIEW, token, body("operator", "Amos", "identity", IDN)).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RESTORE_NOT_PENDING"));
    assertThat(otherAudits()).isEqualTo(o0);
    assertThat(count(LOGS)).as("不在待确认也记一行").isEqualTo(l0 + 1);
    assertThat(count(CONFIRMED)).isEqualTo(c0);
  }

  @Test
  @DisplayName("B7-4 HTTP：预览 → 输错笔数 409（pending 不变、不记确认审计）→ 摘要不对 409 → 输对 200（pending 清、高危审计记服务器登录身份）")
  void previewThenConfirm() throws Exception {
    openGate();
    String token = opsController.tokenForTests();
    MvcResult pre = ops(PREVIEW, token, body("operator", "Amos", "identity", IDN)).andExpect(status().isOk()).andReturn();
    JsonNode p = JSON.readTree(pre.getResponse().getContentAsString());
    int total = p.get("totalCount").asInt();
    String digest = p.get("digest").asString();
    long c0 = count(CONFIRMED), o0 = otherAudits();
    ops(CONFIRM, token, body("operator", "Amos", "identity", IDN, "digest", digest, "inputCount", total + 1)).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("RESTORE_COUNT_MISMATCH"));
    assertThat(otherAudits()).isEqualTo(o0);
    assertThat(pending()).isTrue();
    assertThat(count(CONFIRMED)).isEqualTo(c0);
    ops(CONFIRM, token, body("operator", "Amos", "identity", IDN, "digest", "0".repeat(64), "inputCount", total)).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("RESTORE_LIST_CHANGED"));
    assertThat(otherAudits()).isEqualTo(o0);
    assertThat(pending()).isTrue();
    assertThat(count(CONFIRMED)).isEqualTo(c0);
    ops(CONFIRM, token, body("operator", "Amos", "identity", IDN, "digest", digest, "inputCount", total)).andExpect(status().isOk());
    assertThat(pending()).isFalse();
    assertThat(count(CONFIRMED)).as("确认成功记一条高危审计").isEqualTo(c0 + 1);
    var a = jdbc.queryForMap("SELECT actor_type, actor_name, high_risk, extra_json FROM audit_log WHERE action = '恢复数据确认' ORDER BY id DESC LIMIT 1");
    assertThat(a.get("actor_type")).isEqualTo("SERVER_CMD");
    assertThat(a.get("actor_name")).isEqualTo("服务器命令·Amos");
    assertThat(String.valueOf(a.get("extra_json"))).contains("SHA256:r");
  }
}
