package app.crm.recon.internal;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 对账差异的两个定时任务（第 6 批 B6-3）：每分钟放回领取满 30 分钟的（{@link ReconDiffService#releaseExpired}）；
 * 每小时一轮给等调账超过 3 天的发当天的提醒（{@link ReconDiffService#remindWaiting}，同一天不重复）。
 * 测试 profile 把首次延迟和间隔调到 1 小时，用例直接调服务；{@code ReconDiffJobsRegisteredTest} 核对两个都登记进了调度器。
 */
@Component
class ReconDiffJobs {
  private static final Logger log = LoggerFactory.getLogger(ReconDiffJobs.class);
  private final ReconDiffService service;

  ReconDiffJobs(ReconDiffService service) {
    this.service = service;
  }

  @Scheduled(fixedDelayString = "${crm.recon.release-ms:60000}", initialDelayString = "${crm.recon.release-initial-delay-ms:60000}")
  void release() {
    try {
      int n = service.releaseExpired();
      if (n > 0) log.info("对账差异：放回领取满 30 分钟的 {} 条", n);
    } catch (RuntimeException e) {
      log.warn("对账差异定时放回这一轮出错：{}", e.toString());
    }
  }

  @Scheduled(fixedDelayString = "${crm.recon.remind-ms:3600000}", initialDelayString = "${crm.recon.remind-initial-delay-ms:300000}")
  void remind() {
    try {
      int n = service.remindWaiting();
      if (n > 0) log.info("对账差异：等调账超过 3 天提醒 {} 条", n);
    } catch (RuntimeException e) {
      log.warn("对账差异等调账提醒这一轮出错：{}", e.toString());
    }
  }
}
