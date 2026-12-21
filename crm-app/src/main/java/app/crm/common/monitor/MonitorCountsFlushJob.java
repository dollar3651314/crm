package app.crm.common.monitor;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 每分钟把请求线程上攒在内存里的监控计数写进库（#113 审查 🟡4：限流 429 的三次计数以前在请求线程上同步 upsert）。
 * 测试 profile 把间隔和首轮调到 1 小时（只为不和用例抢，用例直接调 {@link MonitorCounts#flush}）；{@code MonitorCountsFlushJobRegisteredTest} 核对登记进了调度器。
 */
@Component
class MonitorCountsFlushJob {
  private final MonitorCounts counts;

  MonitorCountsFlushJob(MonitorCounts counts) {
    this.counts = counts;
  }

  @Scheduled(fixedDelayString = "${crm.monitor.flush-ms:60000}", initialDelayString = "${crm.monitor.flush-initial-delay-ms:60000}")
  void run() {
    counts.flush();
  }
}
