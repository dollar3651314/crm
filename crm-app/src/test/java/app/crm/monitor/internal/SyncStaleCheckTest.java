package app.crm.monitor.internal;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.mtsync.api.MtSync;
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
 * crm-sync-stale#1（测试经理 🟡19）：运行监控"MT5 账号同步太久没成功"连真库。可设定时钟，时间放在 2032 年（和别的用例的计数小时、同步记录错开）。
 * 测试 profile：同步 15 分钟一轮（3 轮 = 45 分钟）、首轮延迟 1 小时；都从 {@link SyncStaleCheck#limit()}、{@link SyncStaleCheck#firstRunDue()} 取，不写死。
 * 本类加的同步记录、提醒、发件箱、计数、提醒邮箱前后都清。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-sync-stale")
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class SyncStaleCheckTest {
  static final Instant T0 = Instant.parse("2032-05-06T07:10:00Z");
  static final String OPS = "sync-stale-ops@example.test";

  @Autowired MutableClock clock;
  @Autowired SyncStaleCheck check;
  @Autowired MtSync sync;
  @Autowired MonitorJob job;
  @Autowired JdbcTemplate jdbc;

  @BeforeEach
  void setUp() {
    clean();
    jdbc.update("INSERT INTO alert_recipient (category, email, created_at) VALUES ('MT5', ?, ?)", OPS, LocalDateTime.of(2032, 1, 1, 0, 0));
    clock.set(T0);
    check.startedAt(T0);
  }

  @AfterEach
  void clean() {
    jdbc.update("DELETE FROM mt_alert WHERE category = ?", SyncStaleCheck.T_SYNC_STALE);
    jdbc.update("DELETE FROM mail_outbox WHERE kind = 'MONITOR_ALERT' AND subject LIKE '%MT5 账号同步%'");
    jdbc.update("DELETE FROM monitor_count WHERE kind LIKE ?", "%" + SyncStaleCheck.T_SYNC_STALE + "%");
    jdbc.update("DELETE FROM alert_recipient WHERE email = ?", OPS);
    jdbc.update("DELETE FROM mt_sync_run WHERE started_at >= '2032-01-01'");
    clock.set(T0);
  }

  List<Map<String, Object>> alerts() {
    return jdbc.queryForList("SELECT level, status, ack_by, title_zh, body_zh FROM mt_alert WHERE category = ? ORDER BY id", SyncStaleCheck.T_SYNC_STALE);
  }

  long mails() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'MONITOR_ALERT' AND to_addr = ? AND subject LIKE '%MT5 账号同步%'", Long.class, OPS);
  }

  void at(Instant t) {
    clock.set(t);
    check.check(true);
  }

  /** 记一条同步记录（result 是 OK / FAILED / RUNNING），跑完时刻是 t */
  void run(String result, Instant t) {
    LocalDateTime u = LocalDateTime.ofInstant(t, ZoneOffset.UTC);
    jdbc.update("INSERT INTO mt_sync_run (trigger_kind, started_at, finished_at, result) VALUES ('SCHEDULE', ?, ?, ?)", u.minusSeconds(5), "RUNNING".equals(result) ? null : u, result);
  }

  @Test
  @DisplayName("测试 profile 的阈值：3 轮 × 15 分钟 = 45 分钟；首轮在启动 1 小时后")
  void thresholds() {
    assertThat(check.limit()).isEqualTo(Duration.ofMinutes(45));
    assertThat(check.firstRunDue()).isEqualTo(T0.plus(Duration.ofHours(1)));
  }

  @Test
  @DisplayName("刚启动、第一轮还没轮到：上次成功在 3 小时前也不报；第一轮该跑的时刻 + 45 分钟正好不报，再过 1 秒高级提醒发运营一封")
  void startupGrace() {
    run("OK", T0.minus(Duration.ofHours(3)));
    at(T0.plusSeconds(60));
    assertThat(alerts()).as("重启后 1 分钟：不能因为上次成功在 3 小时前就报（启动等待要算进去）").isEmpty();
    Instant due = check.firstRunDue().plus(check.limit());
    at(due);
    assertThat(alerts()).as("正好 45 分钟不算").isEmpty();
    at(due.plusSeconds(1));
    assertThat(alerts()).hasSize(1);
    assertThat(alerts().get(0)).containsEntry("level", "HIGH").containsEntry("status", "OPEN").containsEntry("title_zh", "MT5 账号同步超过 45 分钟没成功");
    assertThat((String) alerts().get(0).get("body_zh")).contains("每 15 分钟一轮").contains("最近一次成功：2032-05-06T04:10").contains("MT5 基础信息 › 同步记录");
    assertThat(mails()).as("运营提醒邮箱（MT5 类）一封").isEqualTo(1);
    at(due.plusSeconds(120));
    assertThat(alerts()).as("还没恢复：不多写").hasSize(1);
    assertThat(mails()).isEqualTo(1);
  }

  @Test
  @DisplayName("失败、跑到一半的记录不算成功：最近两条是 FAILED、RUNNING，照样报，正文里的'最近一次成功'不是它们")
  void failedRunsDoNotCount() {
    Instant due = check.firstRunDue().plus(check.limit());
    run("FAILED", due.minusSeconds(600));
    run("RUNNING", due.minusSeconds(60));
    assertThat(sync.lastOkAt().filter(t -> !t.isBefore(LocalDateTime.of(2032, 1, 1, 0, 0)))).as("lastOkAt 跳过 FAILED、RUNNING").isEmpty();
    at(due.plusSeconds(1));
    assertThat(alerts()).hasSize(1);
    assertThat((String) alerts().get(0).get("body_zh")).doesNotContain("最近一次成功：2032");
  }

  @Test
  @DisplayName("恢复：有了新的成功同步 → 提醒自动关（系统关，ack_by 空）；之后从这次成功起再算 45 分钟，到了再报")
  void recoverAndAgain() {
    Instant due = check.firstRunDue().plus(check.limit());
    at(due.plusSeconds(1));
    assertThat(alerts()).hasSize(1);
    Instant ok = due.plusSeconds(300);
    run("OK", ok);
    at(ok.plusSeconds(30));
    assertThat(alerts().get(0)).as("恢复就自动关").containsEntry("status", "ACK").containsEntry("ack_by", null);
    at(ok.plus(check.limit()));
    assertThat(alerts()).as("从上次成功算正好 45 分钟不报").hasSize(1);
    at(ok.plus(check.limit()).plusSeconds(1));
    assertThat(alerts()).as("又停了 → 新的一条").hasSize(2);
    assertThat(alerts().get(1)).containsEntry("status", "OPEN");
    assertThat(sync.lastOkAt()).as("lastOkAt 是最近一条 OK 的跑完时刻").contains(LocalDateTime.ofInstant(ok, ZoneOffset.UTC));
  }

  @Test
  @DisplayName("兜底（#277 审查 🟡1）：每 30 分钟重启一次、每次都失败，起算点永远到不了 45 分钟，也照报；刚重启、还没跑过一轮的不报；重启后还没跑出结果时已开的提醒不关")
  void frequentRestartsAlwaysFail() {
    assertThat(check.maxAge()).as("兜底默认 3 小时").isEqualTo(Duration.ofHours(3));
    Instant lastOk = T0.minus(Duration.ofHours(4));
    run("OK", lastOk);
    run("FAILED", T0.minusSeconds(600)); // 上一个进程的失败：不算这个进程的
    at(T0.plusSeconds(30));
    assertThat(alerts()).as("刚重启、这个进程还没跑过一轮：不报（上一个进程的失败不算）").isEmpty();
    run("FAILED", T0.plusSeconds(60));
    at(T0.plusSeconds(90));
    assertThat(alerts()).as("这个进程失败过一轮、上次成功在 4 小时前：直接报，不等 45 分钟").hasSize(1);
    assertThat((String) alerts().get(0).get("body_zh")).contains("已经 241 分钟没有成功").contains("上次成功已超过 3 小时").contains("最近一次成功：2032-05-06T03:10");
    assertThat(mails()).isEqualTo(1);
    for (int k = 1; k <= 4; k++) {
      Instant start = T0.plus(Duration.ofMinutes(30L * k));
      check.startedAt(start);
      at(start.plusSeconds(30));
      assertThat(alerts()).as("第 " + k + " 次重启后还没跑出结果：已开着的提醒留着，不关了再开").hasSize(1);
      assertThat(alerts().get(0)).containsEntry("status", "OPEN");
      run("FAILED", start.plusSeconds(60));
      at(start.plusSeconds(90));
      assertThat(alerts()).hasSize(1);
      assertThat(alerts().get(0)).containsEntry("status", "OPEN");
    }
    Instant ok = T0.plus(Duration.ofMinutes(150)).plusSeconds(200);
    run("OK", ok);
    at(ok.plusSeconds(30));
    assertThat(alerts().get(0)).as("真的成功一次才自动关").containsEntry("status", "ACK").containsEntry("ack_by", null);
  }

  @Test
  @DisplayName("兜底的两侧：这个进程失败过时，上次成功正好 3 小时前不报、3 小时 1 秒报（起算点那条还没到 45 分钟）")
  void backstopEdges() {
    Instant lastOk = T0.minus(Duration.ofHours(3)).plusSeconds(120);
    run("OK", lastOk);
    run("FAILED", T0.plusSeconds(60));
    at(lastOk.plus(Duration.ofHours(3)));
    assertThat(alerts()).as("正好 3 小时不报").isEmpty();
    at(lastOk.plus(Duration.ofHours(3)).plusSeconds(1));
    assertThat(alerts()).hasSize(1);
  }

  @Test
  @DisplayName("没配网关（本机、演示）：停多久都不报，已开着的也关掉；每分钟的监控任务（MonitorJob）接上了这一项")
  void notConfiguredAndWired() {
    Instant due = check.firstRunDue().plus(check.limit());
    at(due.plusSeconds(1));
    assertThat(alerts()).hasSize(1);
    clock.set(due.plus(Duration.ofHours(5)));
    check.check(false);
    assertThat(alerts().get(0)).containsEntry("status", "ACK");
    // 测试配置下网关客户端就是没配：经 MonitorJob 跑一轮，同样不报
    job.run();
    assertThat(alerts()).hasSize(1);
    // 接线：先开一条，再经 MonitorJob 跑一轮（测试配置没配网关 → 关）；没接上的话这条会一直开着
    at(due.plus(Duration.ofHours(5)).plusSeconds(1));
    assertThat(alerts()).hasSize(2);
    job.run();
    assertThat(alerts().get(1)).as("MonitorJob 这一轮调到了本项（没配网关 → 关）").containsEntry("status", "ACK");
  }
}
