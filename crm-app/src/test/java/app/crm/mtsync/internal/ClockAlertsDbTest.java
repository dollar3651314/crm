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
 * 邮件（说明书 32 的 E-40）：每写一条提醒同一事务立即给提醒邮箱"MT5 异常"那一类发一封（发件箱 kind = CLOCK_ALERT，只排进发件箱、不真发），红的标"高级"、旧标"普通"；
 * 不写提醒就不发信，记 mailed_at。
 * 前后都清 clock_sample、本类的三类提醒、本类加的提醒邮箱和发件箱里的 CLOCK_ALERT（B151：不给后面的用例留东西）。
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
  @Autowired
  KeyedAlerts keyed;

  static final String TO = "clock-alert-b147@example.test";
  static final String TO2 = "clock-alert-b147-2@example.test";

  @AfterEach
  void clean() {
    jdbc.update("DELETE FROM clock_sample");
    jdbc.update("DELETE FROM mt_alert WHERE category IN (?, ?, ?)", ClockAlerts.STALE, ClockAlerts.SKEW, ClockAlerts.JUMP);
    jdbc.update("DELETE FROM mail_outbox WHERE kind = 'CLOCK_ALERT'");
    jdbc.update("DELETE FROM mail_outbox WHERE kind = 'MONITOR_ALERT' AND to_addr IN (?, ?)", TO, TO2); // crm-proto-gap-2 新 15 再提醒的信
    jdbc.update("DELETE FROM alert_recipient WHERE email IN (?, ?)", TO, TO2);
    clock.set(T0);
  }

  @BeforeEach
  void setUp() {
    clean();
    jdbc.update("INSERT INTO alert_recipient (category, email, created_at) VALUES ('MT5', ?, ?), ('RECON', ?, ?)", TO, LocalDateTime.of(2026, 12, 9, 8, 0), TO2,
        LocalDateTime.of(2026, 12, 9, 8, 0));
  }

  /** 发件箱里发给 TO 的时钟告警的主题（按 id） */
  List<String> mails() {
    return jdbc.queryForList("SELECT subject FROM mail_outbox WHERE kind = 'CLOCK_ALERT' AND to_addr = ? ORDER BY id", String.class, TO);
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
    assertThat(mails()).isEmpty();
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
    assertThat(mails()).containsExactly("【普通提醒】MT5 时钟取样中断 / [Normal alert] MT5 clock sampling stopped");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'CLOCK_ALERT' AND to_addr = ?", Long.class, TO2)).as("只发 MT5 异常那一类").isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE category = ? AND mailed_at IS NOT NULL", Long.class, ClockAlerts.STALE)).isEqualTo(1);
    clock.set(T0.plusSeconds(60));
    alerts.check();
    assertThat(clockAlerts()).hasSize(1);
    assertThat(mails()).as("不重发：和站内提醒同一条规则").hasSize(1);
    jdbc.update("UPDATE mt_alert SET status = 'ACK' WHERE category = ?", ClockAlerts.STALE);
    clock.set(T0.plusSeconds(120));
    alerts.check();
    assertThat(clockAlerts()).hasSize(1);
    assertThat(mails()).hasSize(1);
    clock.set(T0.plus(Duration.ofMinutes(61)));
    alerts.check();
    assertThat(clockAlerts()).hasSize(2);
    assertThat(mails()).hasSize(2);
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
    assertThat(mails()).containsExactly("【高级提醒】MT5 时钟偏差超过 60 秒，算佣已暂停 / [High alert] MT5 clock skew over 60 s, commission paused");
    String body = jdbc.queryForObject("SELECT body FROM mail_outbox WHERE kind = 'CLOCK_ALERT' AND to_addr = ?", String.class, TO);
    assertThat(body).contains("-61000 毫秒").contains("-61000 ms");
    assertThat(body.indexOf("毫秒")).as("先中文后英文（S-Q49）").isLessThan(body.indexOf(" ms "));
    alerts.check();
    assertThat(mails()).as("还开着不重发").hasSize(1);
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
    assertThat(mails()).containsExactly("【高级提醒】MT5 时钟偏差突变超过 30 秒，算佣已暂停 / [High alert] MT5 clock skew jumped over 30 s, commission paused");
    sample(T0, 31_000);
    assertThat(alerts.check().calcPaused()).isFalse();
    assertThat(clockAlerts()).hasSize(1);
    assertThat(mails()).hasSize(1);
  }

  String body(String category) {
    return jdbc.queryForObject("SELECT body_zh FROM mt_alert WHERE category = ? ORDER BY id DESC LIMIT 1", String.class, category);
  }

  Map<String, Object> row(String category) {
    return jdbc.queryForMap("SELECT status, ack_by, ack_at FROM mt_alert WHERE category = ? ORDER BY id DESC LIMIT 1", category);
  }

  @Test
  @DisplayName("crm-ops#2 取样中断：正文按算佣实际停没停写（样本正常时写不暂停）；取到新样本后自动关（ACK、ack_by 空 = 系统关、ack_at = 现在），不再挂着旧的最近样本时刻")
  void 取样中断自动关() {
    sample(T0.minus(Duration.ofMinutes(11)), 2000);
    assertThat(alerts.check().stale()).isTrue();
    assertThat(body(ClockAlerts.STALE)).contains("最近一条样本取于 2026-12-09T07:49").contains("算佣不暂停").contains("取到新样本后这条提醒自动关闭")
        .doesNotContain("算佣现在是暂停的");
    clock.set(T0.plusSeconds(60));
    alerts.check();
    assertThat(row(ClockAlerts.STALE)).as("还旧：不关").containsEntry("status", "OPEN");
    sample(T0.plusSeconds(90), 2100);
    clock.set(T0.plusSeconds(100));
    assertThat(alerts.check().stale()).isFalse();
    Map<String, Object> r = row(ClockAlerts.STALE);
    assertThat(r).containsEntry("status", "ACK");
    assertThat(r.get("ack_by")).as("系统自动关，不记人").isNull();
    assertThat(r.get("ack_at")).isEqualTo(LocalDateTime.ofInstant(T0.plusSeconds(100), ZoneOffset.UTC));
    assertThat(clockAlerts()).hasSize(1);
    assertThat(mails()).as("自动关不发信").hasSize(1);
    // 人处理过的不动：再判一次（样本正常）不改别人确认的那条
    jdbc.update("UPDATE mt_alert SET ack_by = 7, ack_at = ? WHERE category = ?", LocalDateTime.of(2026, 12, 9, 8, 1), ClockAlerts.STALE);
    clock.set(T0.plusSeconds(130));
    alerts.check();
    assertThat(row(ClockAlerts.STALE)).containsEntry("status", "ACK").containsEntry("ack_at", LocalDateTime.of(2026, 12, 9, 8, 1));
    assertThat(((Number) row(ClockAlerts.STALE).get("ack_by")).longValue()).isEqualTo(7L);
  }

  @Test
  @DisplayName("#361 审查 🟡1：取样中断自动关之后再次中断 → 照报（新提醒、新邮件），不被上一条的 60 分钟挡住；人处理过的仍按 60 分钟不重发")
  void 自动关后再次中断会报() {
    sample(T0.minus(Duration.ofMinutes(11)), 2000);
    alerts.check();
    sample(T0.plusSeconds(60), 2000);
    clock.set(T0.plusSeconds(60));
    alerts.check();
    assertThat(row(ClockAlerts.STALE)).containsEntry("status", "ACK");
    // 10:01 的样本之后又断：10:11 正好 10 分钟不算旧，再过 1 毫秒旧了 → 报
    clock.set(T0.plus(Duration.ofMinutes(11)));
    alerts.check();
    assertThat(clockAlerts()).hasSize(1);
    clock.set(T0.plus(Duration.ofMinutes(11)).plusMillis(1));
    assertThat(alerts.check().stale()).isTrue();
    assertThat(clockAlerts()).extracting(m -> m.get("status")).containsExactly("ACK", "OPEN");
    assertThat(mails()).hasSize(2);
    assertThat(body(ClockAlerts.STALE)).contains("最近一条样本取于 2026-12-09T08:01");
    // 这一条被人处理（ack_by 是员工号）后仍旧：60 分钟内不重发（原来的规则不变）
    jdbc.update("UPDATE mt_alert SET status = 'ACK', ack_by = 7, ack_at = ? WHERE category = ? AND status = 'OPEN'", LocalDateTime.of(2026, 12, 9, 8, 12),
        ClockAlerts.STALE);
    clock.set(T0.plus(Duration.ofMinutes(30)));
    alerts.check();
    assertThat(clockAlerts()).hasSize(2);
    assertThat(mails()).hasSize(2);
  }

  @Test
  @DisplayName("#361 审查 🟡1 防抖：偏差在 61 秒和 59 秒之间每分钟来回跳 → 自动关后 10 分钟内再出现不新发（正好 10 分钟也不发），过了 10 分钟条件还在才再发一条")
  void 抖动不刷屏() {
    long[] skews = {-61_000, -59_000, -61_000, -59_000, -61_000, -61_000, -61_000, -61_000, -61_000, -61_000, -61_000};
    for (int m = 0; m < skews.length; m++) {
      clock.set(T0.plus(Duration.ofMinutes(m)));
      sample(clock.instant(), skews[m]);
      alerts.check();
    }
    // 08:00 报、08:01 自动关、08:02 又超（防抖中）、08:03 又回来（没有待处理的，不用关）、08:04～08:10 一直超
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE category = ?", Long.class, ClockAlerts.SKEW)).isEqualTo(1);
    assertThat(row(ClockAlerts.SKEW)).containsEntry("status", "ACK").containsEntry("ack_at", LocalDateTime.of(2026, 12, 9, 8, 1));
    clock.set(T0.plus(Duration.ofMinutes(11)));
    sample(clock.instant(), -61_000);
    alerts.check();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE category = ?", Long.class, ClockAlerts.SKEW)).as("08:11 正好是自动关后 10 分钟：还在防抖").isEqualTo(1);
    clock.set(T0.plus(Duration.ofMinutes(11)).plusMillis(1));
    alerts.check();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE category = ?", Long.class, ClockAlerts.SKEW)).isEqualTo(2);
    assertThat(row(ClockAlerts.SKEW)).containsEntry("status", "OPEN");
    assertThat(mails()).as("一共两封偏差信").filteredOn(t -> t.contains("偏差超过 60 秒")).hasSize(2);
  }

  @Test
  @DisplayName("crm-ops#2 取样中断时最后两条样本跳变（算佣停着）：正文写算佣现在是暂停的和原因，不写\"算佣不暂停\"；偏差太大同理")
  void 取样中断且算佣停着() {
    sample(T0.minus(Duration.ofMinutes(13)), 1_000);
    sample(T0.minus(Duration.ofMinutes(12)), 40_000);
    ClockHealth.Status s = alerts.check();
    assertThat(s.stale() && s.calcPaused()).isTrue();
    assertThat(body(ClockAlerts.STALE)).contains("算佣现在是暂停的：最后两条样本相差 39000 毫秒（超过 30 秒）").doesNotContain("算佣不暂停");
    assertThat(jdbc.queryForObject("SELECT body_en FROM mt_alert WHERE category = ?", String.class, ClockAlerts.STALE))
        .contains("commission calculation is paused: the last two samples differ by 39000 ms").doesNotContain("continues");
    clean();
    setUp();
    sample(T0.minus(Duration.ofMinutes(12)), -61_000);
    alerts.check();
    assertThat(body(ClockAlerts.STALE)).contains("最后两条样本偏差 -61000 毫秒（超过 60 秒）").doesNotContain("算佣不暂停");
  }

  @Test
  @DisplayName("crm-ops#2 偏差太大、跳变的红提醒：条件消失（算佣已恢复）就自动关，不再挂着\"算佣已暂停\"；条件还在不关")
  void 红提醒自动关() {
    sample(T0.minusSeconds(120), -61_000);
    alerts.check();
    sample(T0.minusSeconds(60), 0);
    assertThat(alerts.check().jumped()).as("-61 秒 → 0：偏差回到 60 秒内，但跳变了 61 秒").isTrue();
    assertThat(row(ClockAlerts.SKEW)).containsEntry("status", "ACK");
    assertThat(row(ClockAlerts.JUMP)).as("跳变还在：不关").containsEntry("status", "OPEN");
    sample(T0, 500);
    assertThat(alerts.check().calcPaused()).isFalse();
    assertThat(row(ClockAlerts.JUMP)).containsEntry("status", "ACK");
    assertThat(row(ClockAlerts.JUMP).get("ack_by")).isNull();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE category IN (?, ?, ?) AND status = 'OPEN'", Long.class, ClockAlerts.STALE, ClockAlerts.SKEW,
        ClockAlerts.JUMP)).isZero();
  }

  @Test
  @DisplayName("crm-proto-gap-2 新 15：时钟告警记下发给\"MT5 异常\"那一类；一直没处理，满 24 小时再发一封\"已经 1 天没确认\"给这一类（不发对账类）")
  void remindClockAlert() {
    assertThat(alerts.raise("MEDIUM", ClockAlerts.STALE, "MT5 时钟取样中断", "MT5 clock sampling stopped", "详情", "detail")).isTrue();
    assertThat(jdbc.queryForObject("SELECT mail_route FROM mt_alert WHERE category = ?", String.class, ClockAlerts.STALE)).isEqualTo("MT5");
    clock.set(T0.plus(Duration.ofHours(24)));
    keyed.remindUnacked();
    assertThat(jdbc.queryForList("SELECT subject FROM mail_outbox WHERE kind = 'MONITOR_ALERT' AND to_addr = ?", String.class, TO))
        .containsExactly("【普通提醒】已经 1 天没确认：MT5 时钟取样中断 / [Normal alert] Unacknowledged for 1 day(s): MT5 clock sampling stopped");
    assertThat(jdbc.queryForList("SELECT subject FROM mail_outbox WHERE kind = 'MONITOR_ALERT' AND to_addr = ?", String.class, TO2)).isEmpty();
  }
}
