package app.crm.mtsync.internal;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 中级"未配返佣"类提醒的汇总信（第 5 批 B5-5；R-08-05"同一类每小时最多一封，汇总这一小时的新提醒"）：每 5 分钟一轮调 {@link KeyedAlerts#mailDigests()}。
 * 测试 profile 把首次延迟调到 1 小时，用例直接调；{@code RebateAlertMailJobRegisteredTest} 核对它登记进了调度器。
 */
@Component
class RebateAlertMailJob {
  private static final Logger log = LoggerFactory.getLogger(RebateAlertMailJob.class);
  private final KeyedAlerts alerts;

  RebateAlertMailJob(KeyedAlerts alerts) {
    this.alerts = alerts;
  }

  @Scheduled(fixedDelayString = "${crm.mt.alert-digest-ms:300000}", initialDelayString = "${crm.mt.alert-digest-initial-delay-ms:300000}")
  void run() {
    try {
      int n = alerts.mailDigests();
      if (n > 0) log.info("提醒汇总信：发了 {} 封", n);
    } catch (RuntimeException e) {
      log.error("提醒汇总信这一轮失败（5 分钟后重跑）：{}", e.toString(), e);
    }
  }
}
