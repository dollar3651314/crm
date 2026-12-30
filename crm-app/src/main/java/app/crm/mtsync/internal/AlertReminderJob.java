package app.crm.mtsync.internal;

import app.crm.mtsync.api.MtAlerts;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * crm-proto-gap-2 新 15（验收清单 N3.12）：一直没确认的提醒每天再发一封"已经 N 天没确认"——每小时一轮调 {@link MtAlerts#remindUnacked()}
 * （每条满 24 小时才到期，所以一条一天最多一封；一小时一轮只决定到期后最多晚多久发出）。
 * 测试 profile 把间隔和首轮都调到 1 小时（用例直接调），{@code AlertReminderJobRegisteredTest} 核对它登记进了调度器。
 */
@Component
class AlertReminderJob {
  private static final Logger log = LoggerFactory.getLogger(AlertReminderJob.class);
  private final MtAlerts alerts;

  AlertReminderJob(MtAlerts alerts) {
    this.alerts = alerts;
  }

  @Scheduled(fixedDelayString = "${crm.mt.alert-remind-ms:3600000}", initialDelayString = "${crm.mt.alert-remind-initial-delay-ms:600000}")
  void run() {
    try {
      int n = alerts.remindUnacked();
      if (n > 0) log.info("没确认的提醒再提醒：发了 {} 封", n);
    } catch (RuntimeException e) {
      log.error("没确认的提醒再提醒这一轮失败（1 小时后重跑）：{}", e.toString(), e);
    }
  }
}
