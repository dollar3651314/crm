package app.crm.restore.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.error.BizException;
import app.crm.restore.api.RestoreConfirmOps;
import app.crm.testsupport.TestClockConfig;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * 第 7 批 B7-4（#159 审查 🟡2）：演练模式（profile verify，{@code crm restore --verify-only} 起的 crm-app）里，预览和确认在 Java 侧也拒绝——
 * 不靠宿主机脚本看 {@code .verify-only} 那一道。拒绝时 pending 不变、不写"恢复数据确认"审计、只记一行 VERIFY_ONLY。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b74-verify-only")
@ActiveProfiles({"test", "verify"})
@Import(TestClockConfig.class)
class RestoreConfirmVerifyOnlyTest {
  static final Map<String, String> ID = Map.of("path", "ssh-key", "loginUser", "amos");

  @Autowired
  RestoreConfirmOps confirm;
  @Autowired
  JdbcTemplate jdbc;

  @AfterEach
  void clear() {
    jdbc.update("DELETE FROM restore_state");
  }

  long count(String sql) {
    return jdbc.queryForObject(sql, Long.class);
  }

  @Test
  @DisplayName("B7-4 演练模式：预览、确认都 409 RESTORE_VERIFY_ONLY；pending 仍为真、没有确认审计、执行任务拿不到租约")
  void refusedInVerifyMode() {
    jdbc.update("DELETE FROM restore_state");
    LocalDateTime now = LocalDateTime.now();
    jdbc.update("INSERT INTO restore_state (id, pending, restored_at_utc, restore_point_utc) VALUES (1, 1, ?, ?)", Timestamp.valueOf(now.minusHours(1)),
        Timestamp.valueOf(now.minusHours(2)));
    long audits = count("SELECT COUNT(*) FROM audit_log WHERE action='恢复数据确认'");
    long logs = count("SELECT COUNT(*) FROM restore_confirm_log WHERE result='VERIFY_ONLY'");
    assertThatThrownBy(() -> confirm.preview("Amos", "服务器命令·Amos", ID)).isInstanceOfSatisfying(BizException.class, e -> {
      assertThat(e.status()).isEqualTo(409);
      assertThat(e.code()).isEqualTo("RESTORE_VERIFY_ONLY");
    });
    assertThatThrownBy(() -> confirm.confirm("Amos", "服务器命令·Amos", ID, "0".repeat(64), 0)).isInstanceOfSatisfying(BizException.class,
        e -> assertThat(e.code()).isEqualTo("RESTORE_VERIFY_ONLY"));
    assertThat(jdbc.queryForObject("SELECT pending FROM restore_state WHERE id=1", Boolean.class)).isTrue();
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action='恢复数据确认'")).isEqualTo(audits);
    assertThat(count("SELECT COUNT(*) FROM restore_confirm_log WHERE result='VERIFY_ONLY'")).isEqualTo(logs + 2);
    assertThat(confirm.resumeRound()).isEmpty();
  }
}
