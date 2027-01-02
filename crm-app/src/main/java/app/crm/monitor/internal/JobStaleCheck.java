package app.crm.monitor.internal;

import app.crm.common.monitor.JobRuns;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 监控项"定时任务太久没跑成"（crm-batch-b#1，遗留 B 档 MT5同步与网关第 2 条）：{@link JobRuns} 里登记的任务，超过 {@link #CYCLES} 个各自的间隔没跑成一轮 → 高级提醒
 * 发运营 + Amos（同"夜间任务链没做完"，{@link MonitorRules#OPS_AMOS}）；跑成一轮就自动关。起算点取"最近一次跑成"和"这个进程第一轮该跑的时刻（启动 + 首轮延迟）"里晚的那个。
 * <p>由 {@link MonitorJob} 每分钟调一次。调度器有 4 个线程（crm-batch-b#1，crm-sync-stale-1 第 6 条）：某个任务<b>卡住</b>时运行监控照跑，这一项报得出来。
 * 正文按任务最近一次"开始"（{@link JobRuns#begin}）分三种说法：这一轮开始超过 {@link #STUCK_CYCLES} 个间隔还没跑完 → "卡住或很慢"；
 * 最近一轮开始得不久且被挡住（{@link JobRuns#blocked}，例如算佣遇时钟告警暂停，crm-ops#2）→ 照挡住的原因写；最近一轮开始得不久 → "多半每一轮都出错"；这次启动后一轮都没开始 → "没接上调度器或调度器停了"。4 个线程全被卡住时这一项也报不出，靠外部心跳兜底。
 * 一轮里只有个别单子失败的不报（见 {@link JobRuns} 的"跑成"）。
 */
@Component
class JobStaleCheck {
  private static final Logger log = LoggerFactory.getLogger(JobStaleCheck.class);
  static final String T_JOB_STALE = "MON_JOB_STALE";
  /** 连着这么多个间隔没跑成 → 提醒 */
  static final int CYCLES = 3;
  /** 最近一轮开始超过这么多个间隔还没跑成 → 按"卡住"说（fixedDelay：每一轮都出错的任务，最近一轮开始离现在不超过一个间隔 + 一轮的时长） */
  static final int STUCK_CYCLES = 2;

  private final JobRuns runs;
  private final MonitorRules rules;
  private final Clock clock;
  /** 测试 profile 关掉（用例的可设定时钟一跳好几年，每个经 MonitorJob 跑一轮的用例都会多出这一类提醒和邮件）；JobStaleCheckTest 自己 new 一个开着的 */
  private final boolean enabled;

  JobStaleCheck(JobRuns runs, MonitorRules rules, Clock clock, @Value("${crm.monitor.job-stale-enabled:true}") boolean enabled) {
    this.runs = runs;
    this.rules = rules;
    this.clock = clock;
    this.enabled = enabled;
  }

  void runOnce() {
    try {
      check();
    } catch (RuntimeException e) {
      log.error("运行监控：定时任务太久没跑成这一项这一轮出错（下一轮再判）：{}", e.toString(), e);
    }
  }

  void check() {
    if (!enabled) return;
    Instant now = clock.instant();
    for (JobRuns.Job j : runs.jobs()) {
      try {
        checkOne(j, now);
      } catch (RuntimeException e) {
        log.error("运行监控：定时任务 {} 这一轮判不了：{}", j.name(), e.toString(), e);
      }
    }
  }

  private void checkOne(JobRuns.Job j, Instant now) {
    Duration limit = j.interval().multipliedBy(CYCLES);
    Instant firstDue = runs.started().plus(j.initialDelay());
    java.util.Optional<Instant> ok = runs.lastOk(j.name());
    Instant from = ok.filter(t -> t.isAfter(firstDue)).orElse(firstDue);
    if (Duration.between(from, now).compareTo(limit) <= 0) {
      rules.off(T_JOB_STALE, j.name());
      return;
    }
    long every = j.interval().toSeconds();
    String everyZh = every % 60 == 0 ? (every / 60) + " 分钟" : every + " 秒";
    String everyEn = every % 60 == 0 ? (every / 60) + " minute(s)" : every + " second(s)";
    long limitMin = Math.max(1, limit.toMinutes());
    String lastZh = ok.map(t -> "最近一次跑成：" + LocalDateTime.ofInstant(t, ZoneOffset.UTC).withNano(0) + " UTC").orElse("这次启动后还没跑成过一轮");
    String lastEn = ok.map(t -> "last successful run: " + LocalDateTime.ofInstant(t, ZoneOffset.UTC).withNano(0) + " UTC").orElse("no successful run since this start");
    // 最近一次开始（这次起算点之后的才算）：分卡住 / 每轮出错 / 没开始
    java.util.Optional<Instant> begin = runs.lastBegin(j.name()).filter(t -> !t.isBefore(from));
    String whyZh;
    String whyEn;
    if (begin.isEmpty()) {
      whyZh = "这段时间一轮都没开始：多半没接上调度器或调度器停了。请查 crm-app 日志和调度线程（crm-job-）";
      whyEn = "No run has started in this period: the job is probably not scheduled or the scheduler has stopped. Check the crm-app log and the crm-job- threads";
    } else if (Duration.between(begin.get(), now).compareTo(j.interval().multipliedBy(STUCK_CYCLES)) > 0) {
      String at = LocalDateTime.ofInstant(begin.get(), ZoneOffset.UTC).withNano(0) + " UTC";
      whyZh = "这一轮从 " + at + " 开始，到现在还没跑完：卡住或很慢（多半在等 MT5、TopUP 等外部回话或数据库锁）。请查 crm-app 日志和线程（crm-job-）";
      whyEn = "The current run started at " + at + " and has not finished: stuck or very slow (most likely waiting on MT5, TopUP or a database lock). Check the crm-app log and the crm-job- threads";
    } else if (runs.lastBlocked(j.name()).filter(b -> !b.at().isBefore(begin.get())).isPresent()) {
      JobRuns.Blocked b = runs.lastBlocked(j.name()).get();
      whyZh = "每一轮都被挡住、什么都没做：" + b.zh();
      whyEn = "Every run is blocked and does nothing: " + b.en();
    } else {
      whyZh = "多半是每一轮都出错。请查 crm-app 日志里这个任务的报错";
      whyEn = "It is most likely failing every run. Check the crm-app log for this job";
    }
    rules.on(T_JOB_STALE, j.name(), MonitorRules.OPS_AMOS, new MonitorRules.Text(
        "定时任务超过 " + limitMin + " 分钟没跑成：" + j.zh(), "Scheduled job has not completed for over " + limitMin + " minutes: " + j.en(),
        "定时任务“" + j.zh() + "”（" + j.name() + "，每 " + everyZh + "一轮）已经超过 " + CYCLES + " 轮（" + limitMin + " 分钟）没有跑成，" + lastZh
            + "。" + whyZh + "；跑成一轮后这条提醒自动关闭。",
        "Scheduled job \"" + j.en() + "\" (" + j.name() + ", every " + everyEn + ") has not completed for over " + CYCLES + " runs (" + limitMin + " minutes); " + lastEn
            + ". " + whyEn + ". This alert closes itself after a successful run."));
  }
}
