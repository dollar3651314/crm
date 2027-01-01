package app.crm.monitor.internal;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.testsupport.MutableClock;
import app.crm.testsupport.TestClockConfig;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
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
 * 第 7 批 B7-1（Q8 默认 A）：restore.pending 为真时每个 UTC 小时一条高级提醒发 SECURITY_ALERT_EMAILS（测试配置的 alert1、alert2），同一小时不重复；
 * 下一个小时再来一条、上一条自动关；确认后（pending = 0）全部自动关。时间放在 2032 年，和 MonitorDbTest（2031）的计数小时错开。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b71-restore-monitor")
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class RestorePendingCheckTest {
  static final Instant T0 = Instant.parse("2032-05-06T07:10:00Z");
  static final Set<String> SECURITY = Set.of("alert1@example.test", "alert2@example.test");

  @Autowired MutableClock clock;
  @Autowired RestorePendingCheck check;
  @Autowired MonitorJob job;
  @Autowired JdbcTemplate jdbc;

  @BeforeEach
  @AfterEach
  void clean() {
    jdbc.update("DELETE FROM mt_alert WHERE category = ?", RestorePendingCheck.T_RESTORE);
    jdbc.update("DELETE FROM mail_outbox WHERE kind = 'RESTORE_PENDING' AND " + MINE); // 只删本项的信，不动别的类留下的
    jdbc.update("DELETE FROM monitor_count WHERE kind LIKE 'GATE:MON\\_RESTORE%'");
    jdbc.update("DELETE FROM restore_state");
    clock.set(T0);
  }

  void pending(boolean on) {
    jdbc.update("INSERT INTO restore_state (id, pending, restored_at_utc, restore_point_utc) VALUES (1, ?, '2032-05-06 06:00:00', '2032-05-06 03:00:00') AS v"
        + " ON DUPLICATE KEY UPDATE pending = v.pending", on ? 1 : 0);
  }

  List<String> open() {
    return jdbc.queryForList("SELECT open_key FROM mt_alert WHERE category = ? AND status = 'OPEN' ORDER BY id", String.class, RestorePendingCheck.T_RESTORE);
  }

  long rows() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE category = ?", Long.class, RestorePendingCheck.T_RESTORE);
  }

  /** 只数本项的信：MonitorJob.run() 同一轮还跑别的监控项，CI 全量时库里有别的类留下的发件箱记录（会触发"发信连续失败"等提醒） */
  static final String MINE = "body LIKE '%crm restore-confirm%'";

  long mails() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'RESTORE_PENDING' AND " + MINE, Long.class);
  }

  @Test
  @DisplayName("没恢复过 / 不待确认：不提醒")
  void notPending() {
    check.check();
    pending(false);
    check.check();
    assertThat(rows()).isZero();
    assertThat(mails()).isZero();
  }

  @Test
  @DisplayName("restore.pending 为真：每小时一条高级提醒发安全类收件人，同一小时不重复；下一小时再来一条、上一条自动关；确认后全关")
  void hourly() {
    pending(true);
    job.run(); // 经每分钟的监控任务调到（MonitorJob 接上了这一项）
    assertThat(open()).containsExactly("MON:MON_RESTORE:PENDING:2032-05-06T07:00");
    assertThat(jdbc.queryForObject("SELECT level FROM mt_alert WHERE category = ?", String.class, RestorePendingCheck.T_RESTORE)).isEqualTo("HIGH");
    assertThat(new TreeSet<>(jdbc.queryForList("SELECT to_addr FROM mail_outbox WHERE kind = 'RESTORE_PENDING' AND " + MINE, String.class))).isEqualTo(new TreeSet<>(SECURITY));
    assertThat(jdbc.queryForObject("SELECT body FROM mail_outbox WHERE kind = 'RESTORE_PENDING' AND " + MINE + " LIMIT 1", String.class)).contains("crm restore-confirm").contains("2032-05-06T03:00").doesNotContain("Amos");
    // crm-batch-b#1（Amos 01-01 定）：单独的模板键，标题"数据已恢复，等待确认"；不再借用运行监控的通用模板
    assertThat(jdbc.queryForObject("SELECT subject FROM mail_outbox WHERE kind = 'RESTORE_PENDING' AND " + MINE + " LIMIT 1", String.class)).isEqualTo("【高级提醒】数据已恢复，等待确认 / [High alert] Data restored, awaiting confirmation");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'MONITOR_ALERT' AND " + MINE, Long.class)).as("不再发通用模板").isZero();
    // 正文最后一行（主会话 01-01 定，#333 审查 🟡3）
    assertThat(jdbc.queryForObject("SELECT body FROM mail_outbox WHERE kind = 'RESTORE_PENDING' AND " + MINE + " LIMIT 1", String.class))
        .contains("负责人在服务器上执行 crm restore-confirm 确认后，这封提醒自动停止。请到后台 MT5 › 提醒查看。")
        .contains("This reminder stops automatically once the person in charge runs crm restore-confirm on the server. See the admin console under MT5 › Alerts.");
    long m1 = mails();
    // 同一小时再判几次：不加行、不加信
    clock.set(T0.plus(Duration.ofMinutes(30)));
    check.check();
    check.check();
    assertThat(rows()).isEqualTo(1);
    assertThat(mails()).isEqualTo(m1);
    // 下一个小时：新的一条、再发一次；上一条自动关
    clock.set(T0.plus(Duration.ofMinutes(55)));
    check.check();
    assertThat(open()).containsExactly("MON:MON_RESTORE:PENDING:2032-05-06T08:00");
    assertThat(rows()).isEqualTo(2);
    assertThat(mails()).isEqualTo(m1 * 2);
    // 确认后：全部自动关，不再发
    pending(false);
    check.check();
    assertThat(open()).isEmpty();
    clock.set(T0.plus(Duration.ofHours(3)));
    check.check();
    assertThat(rows()).isEqualTo(2);
    assertThat(mails()).isEqualTo(m1 * 2);
  }
}
