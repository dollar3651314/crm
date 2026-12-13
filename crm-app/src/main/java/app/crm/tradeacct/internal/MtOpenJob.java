package app.crm.tradeacct.internal;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 开户单扫描（B2-3）：发出去 60 秒还没结果的转不明，等人工核对；测试里初始延迟 1 小时，用例手动调。 */
@Component
class MtOpenJob {
  private final MtOpenService open;

  MtOpenJob(MtOpenService open) {
    this.open = open;
  }

  @Scheduled(fixedDelayString = "${crm.mt.open-scan-ms:60000}", initialDelayString = "${crm.mt.open-scan-initial-delay-ms:3600000}")
  void run() {
    open.markStale();
  }
}
