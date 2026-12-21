package app.crm.mtsync.internal;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.common.time.ClockHealth;
import app.crm.testsupport.MutableClock;
import app.crm.testsupport.TestClockConfig;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * B147 时钟告警连真库（技术方案 10.5 末段，N4 默认）：按 clock_sample 最近两条（按 id）判，写 mt_alert（后台 MT5 › 提醒）；
 * 旧 → 黄提醒、不暂停；偏差 &gt; 60 秒 / 相邻变化 &gt; 30 秒 → 红提醒 + 暂停算佣；同类没处理或 60 分钟内发过不重发。
 * 前后都清 clock_sample 和本类的三类提醒（B151：不给后面的用例留样本）。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-clock-alerts")
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class ClockAlertsDbTest {
  static final Instant T0 = Instant.parse("2026-12-09T08:00:00Z");

  @Autowired
  MutableClock clock;
  @Autowired
  ClockAlerts alerts;
  @Autowired
  ClockHealth health;
  @Autowired
  JdbcTemplate jdbc;

  @BeforeEach
  @AfterEach
  void clean() {
    jdbc.update("DELETE FROM clock_sample");
    jdbc.update("DELETE FROM mt_alert WHERE category IN (?, ?, ?)", ClockAlerts.STALE, ClockAlerts.SKEW, ClockAlerts.JUMP);
    clock.set(T0);
  }

  void sample(Instant at, long skewMs) {
    jdbc.update("INSERT INTO clock_sample (sampled_at_utc, mt5_server_time, mt5_tz_minutes, rtt_ms, skew_ms) VALUES (?, ?, 120, 10, ?)",
        LocalDateTime.ofInstant(at, ZoneOffset.UTC), LocalDateTime.ofInstant(at.plusSeconds(7200), ZoneOffset.UTC).withNano(0), skewMs);
  }

  List<Map<String, Object>> clockAlerts() {
    return jdbc.queryForList("SELECT level, category, status, title_zh FROM mt_alert WHERE category IN (?, ?, ?) ORDER BY id", ClockAlerts.STALE, ClockAlerts.SKEW,
        ClockAlerts.JUMP);
  }

  @Test
  @DisplayName("正常：最近一条 1 分钟前、偏差 2 秒、和上一条差 0.5 秒 → 不提醒、不暂停")
  void 正常() {
    sample(T0.minusSeconds(120), 1500);
    sample(T0.minusSeconds(60), 2000);
    ClockHealth.Status s = alerts.check();
    assertThat(s.stale() || s.calcPaused()).isFalse();
    assertThat(clockAlerts()).isEmpty();
  }

  @Test
  @DisplayName("超过 10 分钟没新样本 → 黄提醒（MEDIUM），不暂停算佣；一直旧也只发一条；处理后 60 分钟内不重发，过了 60 分钟还旧再发")
  void 旧() {
    sample(T0.minus(Duration.ofMinutes(10)), 2000);
    assertThat(alerts.check().stale()).isFalse(); // 正好 10 分钟不算
    clock.set(T0.plusMillis(1));
    ClockHealth.Status s = alerts.check();
    assertThat(s.stale()).isTrue();
    assertThat(s.calcPaused()).isFalse();
    assertThat(clockAlerts()).hasSize(1);
    assertThat(clockAlerts().get(0)).containsEntry("level", "MEDIUM").containsEntry("category", ClockAlerts.STALE).containsEntry("status", "OPEN");
    clock.set(T0.plusSeconds(60));
    alerts.check();
    assertThat(clockAlerts()).hasSize(1);
    jdbc.update("UPDATE mt_alert SET status = 'ACK' WHERE category = ?", ClockAlerts.STALE);
    clock.set(T0.plusSeconds(120));
    alerts.check();
    assertThat(clockAlerts()).hasSize(1);
    clock.set(T0.plus(Duration.ofMinutes(61)));
    alerts.check();
    assertThat(clockAlerts()).hasSize(2);
  }

  @Test
  @DisplayName("一条样本都没有 → 黄提醒（取样从没成功过）")
  void 没样本() {
    assertThat(alerts.check().stale()).isTrue();
    assertThat(clockAlerts()).extracting(m -> m.get("category")).containsExactly(ClockAlerts.STALE);
  }

  @Test
  @DisplayName("偏差绝对值超过 60 秒 → 红提醒（HIGH）+ 暂停算佣；回到 60 秒内且和上一条差不到 30 秒 → 恢复（不存状态）")
  void 偏差太大() {
    sample(T0.minusSeconds(120), -60_500);
    sample(T0.minusSeconds(60), -61_000);
    ClockHealth.Status s = alerts.check();
    assertThat(s.skewTooLarge()).isTrue();
    assertThat(s.calcPaused()).isTrue();
    assertThat(health.check().calcPaused()).isTrue();
    assertThat(clockAlerts()).hasSize(1);
    assertThat(clockAlerts().get(0)).containsEntry("level", "HIGH").containsEntry("category", ClockAlerts.SKEW);
    sample(T0, -59_000);
    assertThat(health.check().calcPaused()).isFalse();
  }

  @Test
  @DisplayName("相邻两次样本偏差变化超过 30 秒 → 红提醒 + 暂停算佣；再来一条和新值一致的 → 恢复；按 id 取最近两条，不按取样时刻（B149：crm 时钟回拨）")
  void 跳变() {
    sample(T0.minusSeconds(60), 1_000);
    sample(T0.minusSeconds(120), 31_500); // 后写的取样时刻反而早（crm 时钟回拨）：仍按写入先后算"最近"
    ClockHealth.Status s = alerts.check();
    assertThat(s.jumped()).isTrue();
    assertThat(s.jumpMs()).isEqualTo(30_500);
    assertThat(s.calcPaused()).isTrue();
    assertThat(clockAlerts()).extracting(m -> m.get("category")).containsExactly(ClockAlerts.JUMP);
    assertThat(clockAlerts().get(0)).containsEntry("level", "HIGH");
    sample(T0, 31_000);
    assertThat(alerts.check().calcPaused()).isFalse();
    assertThat(clockAlerts()).hasSize(1);
  }
}
