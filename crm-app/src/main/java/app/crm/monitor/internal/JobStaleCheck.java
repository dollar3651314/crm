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
 * <p>由 {@link MonitorJob} 每分钟调一次。<b>拦不住的</b>：Spring 的调度器默认只有一条线程，某个定时任务<b>卡住</b>时调度器上的别的任务（包括运行监控自己）一起停，
 * 这一项也跟着停、报不出来；那种情况现在只靠外部心跳（夜间任务链第 ④ 步报到，N14，一天一次）兜底。要当场报出"卡住"得给这一项单独一条线程，
 * 但机器检查 {@code ScheduledQuietInTestsTest} 不许自己建定时线程池（要登记例外），或者把调度器改成多线程——两种都待主会话定，这次没做。
 * 这一项能报的：任务每一轮整轮都出错（主调用抛异常、被任务自己接住只记日志的那种）、任务被挪走 / 没接上调度器；
 * 一轮里只有个别单子失败的不报（见 {@link JobRuns} 的"跑成"）。
 */
@Component
class JobStaleCheck {
  private static final Logger log = LoggerFactory.getLogger(JobStaleCheck.class);
  static final String T_JOB_STALE = "MON_JOB_STALE";
  /** 连着这么多个间隔没跑成 → 提醒 */
  static final int CYCLES = 3;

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
    rules.on(T_JOB_STALE, j.name(), MonitorRules.OPS_AMOS, new MonitorRules.Text(
        "定时任务超过 " + limitMin + " 分钟没跑成：" + j.zh(), "Scheduled job has not completed for over " + limitMin + " minutes: " + j.en(),
        "定时任务“" + j.zh() + "”（" + j.name() + "，每 " + everyZh + "一轮）已经超过 " + CYCLES + " 轮（" + limitMin + " 分钟）没有跑成，" + lastZh
            + "。多半是每一轮都出错。请查 crm-app 日志里这个任务的报错；"
            + "跑成一轮后这条提醒自动关闭。",
        "Scheduled job \"" + j.en() + "\" (" + j.name() + ", every " + everyEn + ") has not completed for over " + CYCLES + " runs (" + limitMin + " minutes); " + lastEn
            + ". It is most likely failing every run. Check the crm-app log for this job. This alert closes itself after a successful run."));
  }
}
