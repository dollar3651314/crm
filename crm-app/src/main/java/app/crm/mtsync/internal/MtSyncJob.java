package app.crm.mtsync.internal;

import app.crm.mtsync.api.MtSync;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 定时同步（B2-2）：默认 15 分钟一轮（需求 R-08、技术方案 4.5 / 4.6；crm-mt5-sync-guard#1 从 10 分钟改回），测试里初始延迟拉长到 1 小时，用例手动同步。 */
@Component
class MtSyncJob {
  private static final Logger log = LoggerFactory.getLogger(MtSyncJob.class);
  private final MtSync sync;

  MtSyncJob(MtSync sync) {
    this.sync = sync;
  }

  @Scheduled(fixedDelayString = "${crm.mt.sync-poll-ms:900000}", initialDelayString = "${crm.mt.sync-initial-delay-ms:3600000}")
  void run() {
    MtSync.Run r = sync.sync("SCHEDULE");
    if ("FAILED".equals(r.result())) log.warn("MT5 定时同步失败：{}", r.error());
    if ("SKIPPED".equals(r.result())) log.info("MT5 定时同步跳过：{}", r.error());
  }
}
