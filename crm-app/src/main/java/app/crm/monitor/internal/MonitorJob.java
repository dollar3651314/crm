package app.crm.monitor.internal;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 每分钟一轮的运行监控（第 6 批 B6-7，技术方案 13.7）。测试 profile 把首次延迟和间隔调到 1 小时（只为不和用例抢，不是关掉），用例直接调
 * {@link MonitorService} 的各项；{@code MonitorJobRegisteredTest} 核对它登记进了调度器（经验"定时扫描写了没接定时器"）。
 */
@Component
class MonitorJob {
  private final MonitorService service;
  private final RestorePendingCheck restore;
  private final SyncStaleCheck syncStale;
  private final RegisterLimitCheck registerLimit;
  private final JobStaleCheck jobStale;

  MonitorJob(MonitorService service, RestorePendingCheck restore, SyncStaleCheck syncStale, RegisterLimitCheck registerLimit, JobStaleCheck jobStale) {
    this.service = service;
    this.restore = restore;
    this.syncStale = syncStale;
    this.registerLimit = registerLimit;
    this.jobStale = jobStale;
  }

  @Scheduled(fixedDelayString = "${crm.monitor.poll-ms:60000}", initialDelayString = "${crm.monitor.initial-delay-ms:60000}")
  void run() {
    service.runOnce();
    restore.runOnce();
    syncStale.runOnce();
    registerLimit.runOnce();
    jobStale.runOnce();
  }
}
