package app.crm.sales.internal;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 每 10 分钟一轮生成到期的业绩日快照（第 5 批 B5-9；前一天的从服务器 01:00 起，晚到事件只重算受影响的行，见 {@link PerfDailyService}）。
 * 第 6 批接进夜间任务链（H6）后去掉。测试 profile 把首次延迟和间隔调到 1 小时，用例直接调 {@link PerfDailyService}；
 * {@code PerfDailyJobRegisteredTest} 核对它登记进了调度器。
 */
@Component
class PerfDailyJob {
  private static final Logger log = LoggerFactory.getLogger(PerfDailyJob.class);
  private final PerfDailyService daily;

  PerfDailyJob(PerfDailyService daily) {
    this.daily = daily;
  }

  @Scheduled(fixedDelayString = "${crm.sales.perf-daily-ms:600000}", initialDelayString = "${crm.sales.perf-daily-initial-delay-ms:120000}")
  void run() {
    try {
      int n = daily.runDue();
      if (n > 0) log.info("业绩日快照：这一轮更新 {} 行", n);
    } catch (RuntimeException e) {
      log.error("业绩日快照这一轮失败（下一轮重算）：{}", e.toString(), e);
    }
  }
}
