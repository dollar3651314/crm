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
    // crm-batch-b#1：一轮都没开始过 → 说"没接上调度器或调度器停了"，不说"每一轮都出错"
    assertThat(t.bodyZh()).contains("这段时间一轮都没开始：多半没接上调度器或调度器停了").doesNotContain("每一轮都出错").doesNotContain("卡住");
    assertThat(t.bodyEn()).contains("No run has started in this period");
  }

  @Test
  @DisplayName("crm-batch-b#1 调度器多线程后能报\"卡住\"：这一轮开始超过 2 个间隔还没跑成 → 正文写这一轮几点开始、卡住或很慢；每轮都在开始（最近一轮开始不久）→ 多半每一轮都出错")
  void stuckVersusFailing() {
    Instant ok = T0.plus(Duration.ofMinutes(2));
    clock.set(ok);
    runs.ok("WITHDRAW_PAYOUT_QUERY");
    // 卡住：07:13 开始这一轮，之后再没开始、没跑成
    clock.set(T0.plus(Duration.ofMinutes(3)));
    runs.begin("WITHDRAW_PAYOUT_QUERY");
    assertThat(at(ok.plus(Duration.ofMinutes(15)).plusSeconds(1))).containsExactly("on MON_JOB_STALE WITHDRAW_PAYOUT_QUERY");
    assertThat(texts.get(0).bodyZh()).contains("这一轮从 2032-05-06T07:13 UTC 开始，到现在还没跑完：卡住或很慢").doesNotContain("每一轮都出错");
    assertThat(texts.get(0).bodyEn()).contains("The current run started at 2032-05-06T07:13 UTC and has not finished: stuck or very slow");
    // 每轮出错：一直在按间隔开始，只是没跑成（最近一轮 4 分钟前开始，不到 2 个间隔）
    texts.clear();
    clock.set(ok.plus(Duration.ofMinutes(13)));
    runs.begin("WITHDRAW_PAYOUT_QUERY");
    assertThat(at(ok.plus(Duration.ofMinutes(17)))).containsExactly("on MON_JOB_STALE WITHDRAW_PAYOUT_QUERY");
    assertThat(texts.get(0).bodyZh()).contains("多半是每一轮都出错").doesNotContain("卡住");
    // 边界：正好 2 个间隔（10 分钟）还算"每轮出错"，再过 1 秒算卡住
    texts.clear();
    assertThat(at(ok.plus(Duration.ofMinutes(23)))).containsExactly("on MON_JOB_STALE WITHDRAW_PAYOUT_QUERY");
    assertThat(texts.get(0).bodyZh()).contains("多半是每一轮都出错");
    texts.clear();
    at(ok.plus(Duration.ofMinutes(23)).plusSeconds(1));
    assertThat(texts.get(0).bodyZh()).contains("这一轮从 2032-05-06T07:25 UTC 开始");
    // 起算点之前的"开始"不算（上次跑成之前开始的那一轮已经跑完了）
    texts.clear();
    clock.set(ok.plus(Duration.ofMinutes(30)));
    runs.ok("WITHDRAW_PAYOUT_QUERY");
    at(ok.plus(Duration.ofMinutes(46)));
    assertThat(texts.get(0).bodyZh()).contains("这段时间一轮都没开始");
  }

  @Test
  @DisplayName("crm-ops#2 被挡住（例如算佣遇时钟告警暂停）不算跑成：15 分钟后报，正文照挡住的原因写；挡住早于最近一轮开始（那一轮出错）按每轮出错写；跑成一轮就关")
  void blocked() {
    Instant ok = T0.plus(Duration.ofMinutes(2));
    clock.set(ok);
    runs.ok("WITHDRAW_PAYOUT_QUERY");
    for (int m = 5; m <= 15; m += 5) {
      clock.set(ok.plus(Duration.ofMinutes(m)));
      runs.begin("WITHDRAW_PAYOUT_QUERY");
      runs.blocked("WITHDRAW_PAYOUT_QUERY", "时钟告警挡住了", "blocked by the clock");
    }
    assertThat(at(ok.plus(Duration.ofMinutes(15)))).as("正好 15 分钟不报").containsExactly("off MON_JOB_STALE WITHDRAW_PAYOUT_QUERY");
    assertThat(at(ok.plus(Duration.ofMinutes(15)).plusSeconds(1))).containsExactly("on MON_JOB_STALE WITHDRAW_PAYOUT_QUERY");
    assertThat(texts.get(0).bodyZh()).contains("每一轮都被挡住、什么都没做：时钟告警挡住了").doesNotContain("每一轮都出错").doesNotContain("卡住");
    assertThat(texts.get(0).bodyEn()).contains("Every run is blocked and does nothing: blocked by the clock");
    // 下一轮开始了、没被挡住而是出错（blocked 早于这次开始）→ 不再说被挡住
    texts.clear();
    clock.set(ok.plus(Duration.ofMinutes(20)));
    runs.begin("WITHDRAW_PAYOUT_QUERY");
    at(ok.plus(Duration.ofMinutes(21)));
    assertThat(texts.get(0).bodyZh()).contains("多半是每一轮都出错").doesNotContain("被挡住");
    // 跑成一轮就关
    clock.set(ok.plus(Duration.ofMinutes(25)));
    runs.ok("WITHDRAW_PAYOUT_QUERY");
    assertThat(at(ok.plus(Duration.ofMinutes(26)))).containsExactly("off MON_JOB_STALE WITHDRAW_PAYOUT_QUERY");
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
