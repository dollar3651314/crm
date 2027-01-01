package app.crm.monitor.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import app.crm.common.monitor.JobRuns;
import app.crm.testsupport.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * crm-batch-b#1（遗留 B 档 MT5同步与网关第 2 条，crm-sync-stale-1.md 第 1 条）：算佣、出金付款查询等定时任务停了（每一轮都出错 / 没接上调度器）要告警。
 * 不连库：MonitorRules 只记下开 / 关了什么（真写提醒行、发信的那一层 SyncStaleCheckTest 等已覆盖）。
 */
class JobStaleCheckTest {
  static final Instant T0 = Instant.parse("2032-05-06T07:10:00Z");

  final List<String> log = new ArrayList<>();
  final List<MonitorRules.Text> texts = new ArrayList<>();
  final MonitorRules rules = new MonitorRules(null, null) {
    @Override
    boolean on(String type, String object, Route route, Text text) {
      assertThat(route).isEqualTo(MonitorRules.OPS_AMOS);
      log.add("on " + type + " " + object);
      texts.add(text);
      return true;
    }

    @Override
    boolean off(String type, String object) {
      log.add("off " + type + " " + object);
      return false;
    }
  };
  final MutableClock clock = new MutableClock(T0);
  final JobRuns runs = new JobRuns(clock);
  final JobStaleCheck check = new JobStaleCheck(runs, rules, clock, true);

  JobStaleCheckTest() {
    runs.register("WITHDRAW_PAYOUT_QUERY", "出金付款查询", "Query payout status", 300_000L, 60_000L);
  }

  List<String> at(Instant t) {
    log.clear();
    clock.set(t);
    check.check();
    return List.copyOf(log);
  }

  @Test
  @DisplayName("刚启动：首轮（1 分钟）+ 3 轮 × 5 分钟 = 16 分钟内不报；正好 16 分钟不报，再过 1 秒报，正文写任务名、间隔、没跑成过")
  void neverRanSinceStart() {
    assertThat(at(T0.plus(Duration.ofMinutes(16)))).containsExactly("off MON_JOB_STALE WITHDRAW_PAYOUT_QUERY");
    assertThat(at(T0.plus(Duration.ofMinutes(16)).plusSeconds(1))).containsExactly("on MON_JOB_STALE WITHDRAW_PAYOUT_QUERY");
    MonitorRules.Text t = texts.get(0);
    assertThat(t.titleZh()).isEqualTo("定时任务超过 15 分钟没跑成：出金付款查询");
    assertThat(t.bodyZh()).contains("WITHDRAW_PAYOUT_QUERY").contains("每 5 分钟一轮").contains("超过 3 轮（15 分钟）").contains("这次启动后还没跑成过一轮");
    assertThat(t.bodyEn()).contains("Query payout status").contains("every 5 minute(s)");
  }

  @Test
  @DisplayName("跑成过：从最近一次跑成算 15 分钟；跑成一轮就关；之后又 15 分钟没跑成再报，正文写最近一次跑成的时刻")
  void fromLastOk() {
    Instant ok = T0.plus(Duration.ofMinutes(2));
    clock.set(ok);
    runs.ok("WITHDRAW_PAYOUT_QUERY");
    assertThat(at(ok.plus(Duration.ofMinutes(15)))).containsExactly("off MON_JOB_STALE WITHDRAW_PAYOUT_QUERY");
    assertThat(at(ok.plus(Duration.ofMinutes(15)).plusSeconds(1))).containsExactly("on MON_JOB_STALE WITHDRAW_PAYOUT_QUERY");
    assertThat(texts.get(0).bodyZh()).contains("最近一次跑成：2032-05-06T07:12 UTC");
    Instant ok2 = ok.plus(Duration.ofMinutes(20));
    clock.set(ok2);
    runs.ok("WITHDRAW_PAYOUT_QUERY");
    assertThat(at(ok2.plusSeconds(5))).as("跑成一轮 → 关").containsExactly("off MON_JOB_STALE WITHDRAW_PAYOUT_QUERY");
  }

  @Test
  @DisplayName("重启：上个进程的“跑成”不带过来，从新的启动时刻 + 首轮延迟重新起算（刚重启不误报）")
  void restart() {
    runs.restartedAt(T0.plus(Duration.ofHours(5)));
    assertThat(at(T0.plus(Duration.ofHours(5)).plus(Duration.ofMinutes(10)))).containsExactly("off MON_JOB_STALE WITHDRAW_PAYOUT_QUERY");
  }

  @Test
  @DisplayName("关掉（测试 profile）时什么都不判；不足 1 分钟的间隔按秒写")
  void disabledAndSeconds() {
    JobStaleCheck off = new JobStaleCheck(runs, rules, clock, false);
    clock.set(T0.plus(Duration.ofDays(3)));
    off.check();
    assertThat(log).isEmpty();
    MutableClock c2 = new MutableClock(T0);
    JobRuns r2 = new JobRuns(c2);
    r2.register("X", "某任务", "Some job", 30_000L, 1_000L);
    c2.set(T0.plus(Duration.ofMinutes(5)));
    new JobStaleCheck(r2, rules, c2, true).check();
    assertThat(log).containsExactly("on MON_JOB_STALE X");
    assertThat(texts.get(0).bodyZh()).contains("每 30 秒一轮").contains("超过 3 轮（1 分钟）");
  }

  @Test
  @DisplayName("接线：每分钟的运行监控（MonitorJob）调到这一项")
  void wiredIntoMonitorJob() {
    JobStaleCheck jc = mock(JobStaleCheck.class);
    new MonitorJob(mock(MonitorService.class), mock(RestorePendingCheck.class), mock(SyncStaleCheck.class), mock(RegisterLimitCheck.class), jc).run();
    verify(jc).runOnce();
  }
}
