package app.crm.restore.internal;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.testsupport.TestClockConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** 第 7 批 B7-1：启动后的一次性转换骨架（B7-2 填内容）——只在 pending 为真且没做过时做一次，幂等；没恢复过、已确认都不做 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b71-restore-startup")
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class RestoreStartupTest {
  @Autowired RestoreStartup startup;
  @Autowired JdbcTemplate jdbc;

  @BeforeEach
  @AfterEach
  void clean() {
    jdbc.update("DELETE FROM restore_state");
  }

  @Test
  @DisplayName("pending 为真：第一次启动认领到、记转换时刻；再启动不再做")
  void onceOnly() {
    jdbc.update("INSERT INTO restore_state (id, pending, restored_at_utc) VALUES (1, 1, UTC_TIMESTAMP(3))");
    assertThat(startup.runOnce()).isTrue();
    assertThat(jdbc.queryForObject("SELECT converted_at_utc IS NOT NULL FROM restore_state", Boolean.class)).isTrue();
    assertThat(startup.runOnce()).isFalse();
  }

  @Test
  @DisplayName("没恢复过、已确认（pending = 0）：不做")
  void notPending() {
    assertThat(startup.runOnce()).isFalse();
    jdbc.update("INSERT INTO restore_state (id, pending, restored_at_utc) VALUES (1, 0, UTC_TIMESTAMP(3))");
    assertThat(startup.runOnce()).isFalse();
    assertThat(jdbc.queryForObject("SELECT converted_at_utc IS NULL FROM restore_state", Boolean.class)).isTrue();
  }
}
