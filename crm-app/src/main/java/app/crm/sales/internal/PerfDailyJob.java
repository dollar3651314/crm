package app.crm.sales.internal;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 每 10 分钟一轮重算晚到事件涉及的业绩日快照行（第 5 批 B5-9；第 6 批 B6-1 起前一天整天的快照改由夜间任务链第 ④ 步生成（H6），
 * 这里只留"晚到事件只重算受影响的行"，见 {@link PerfDailyService#runLate}）。测试 profile 把首次延迟和间隔调到 1 小时，用例直接调 {@link PerfDailyService}；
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
      int n = daily.runLate();
      if (n > 0) log.info("业绩日快照：这一轮更新 {} 行", n);
    } catch (RuntimeException e) {
      log.error("业绩日快照这一轮失败（下一轮重算）：{}", e.toString(), e);
    }
  }
}
