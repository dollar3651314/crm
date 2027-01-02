package app.crm.common.monitor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * 定时任务"最近一次跑成"（crm-batch-b#1，遗留 B 档 MT5同步与网关第 2 条 / crm-sync-stale-1.md 第 1 条：算佣、日结、出金付款查询等停了没有告警）。
 * 和钱相关的定时任务在构造时 {@link #register} 自己（名字、中文名、间隔、首轮延迟，和 {@code @Scheduled} 用同一个占位符），每一轮跑成后调 {@link #ok}；
 * 运行监控的"定时任务太久没跑成"（{@code monitor.internal.JobStaleCheck}）按各自间隔 × 3 判。放在 common 里，是因为任务分在好几个模块。
 * <p>只在内存里：每个实例管自己的任务（多实例时哪个实例的任务停了就由哪个实例报）；重启后从"启动 + 首轮延迟"重新起算，和"同步太久没成功"一样刚重启不误报。
 * "跑成"指这一轮没抛异常走完（没活干、别的实例在跑、恢复待确认跳过都算跑成：这些情况各自另有提醒）；这一轮被挡住、什么都没做的（算佣遇时钟告警暂停，crm-ops#2）
 * 不算跑成，调 {@link #blocked} 记下挡住的原因，"太久没跑成"的提醒正文照它写；整轮出错（异常从任务的主调用里出来、被任务自己接住只记日志）的不算；
 * 一轮里个别单子失败、任务跳过它们接着处理别的（例如出金付款查询里 TopUP 回失败的单）仍算跑成——那些单各自有"状态不明 / 待人工"的处理和提醒。
 */
@Component
public class JobRuns {
  /** 最近一轮被挡住：什么时候、为什么（中英文，进提醒正文） */
  public record Blocked(Instant at, String zh, String en) {}

  /** 一个登记的定时任务 */
  public record Job(String name, String zh, String en, Duration interval, Duration initialDelay) {}

  private final Clock clock;
  private final Map<String, Job> jobs = new ConcurrentHashMap<>();
  private final Map<String, Instant> lastOk = new ConcurrentHashMap<>();
  private final Map<String, Instant> lastBegin = new ConcurrentHashMap<>();
  private final Map<String, Blocked> lastBlocked = new ConcurrentHashMap<>();
  private volatile Instant started;

  public JobRuns(Clock clock) {
    this.clock = clock;
    this.started = clock.instant();
  }

  /** 登记（构造时调）：间隔、首轮延迟用毫秒，和 {@code @Scheduled} 的占位符同值 */
  public void register(String name, String zh, String en, long intervalMs, long initialDelayMs) {
    jobs.put(name, new Job(name, zh, en, Duration.ofMillis(intervalMs), Duration.ofMillis(initialDelayMs)));
  }

  /**
   * 这一轮开始了（任务方法第一句调；crm-batch-b#1 调度器改多线程后，用来分"每一轮都出错"和"这一轮卡住没跑完"，见 {@code JobStaleCheck}）
   */
  public void begin(String name) {
    lastBegin.put(name, clock.instant());
  }

  public Optional<Instant> lastBegin(String name) {
    return Optional.ofNullable(lastBegin.get(name));
  }

  /** 这一轮跑成了 */
  public void ok(String name) {
    lastOk.put(name, clock.instant());
  }

  /** 这一轮被挡住、什么都没做（不算跑成，crm-ops#2）：记下原因 */
  public void blocked(String name, String zh, String en) {
    lastBlocked.put(name, new Blocked(clock.instant(), zh, en));
  }

  public Optional<Blocked> lastBlocked(String name) {
    return Optional.ofNullable(lastBlocked.get(name));
  }

  public List<Job> jobs() {
    return jobs.values().stream().sorted(java.util.Comparator.comparing(Job::name)).toList();
  }

  public Optional<Instant> lastOk(String name) {
    return Optional.ofNullable(lastOk.get(name));
  }

  /** 这个进程从什么时候开始算 */
  public Instant started() {
    return started;
  }

  /** 用例模拟"进程在这一刻启动"，并清掉记下的"跑成" */
  public void restartedAt(Instant at) {
    this.started = at;
    lastOk.clear();
    lastBegin.clear();
    lastBlocked.clear();
  }
}
