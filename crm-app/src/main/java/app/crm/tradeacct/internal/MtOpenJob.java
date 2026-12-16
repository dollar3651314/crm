package app.crm.tradeacct.internal;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 开户单恢复扫描（B2-3，R-03-09）：每分钟一轮——发出 30 秒还没结果的转不明；不明的每 5 分钟按登录号查一次，查到就算开户成功，
 * 发出 30 分钟还查不到转待人工。启动 30 秒后跑第一轮（服务重启后马上接上停在半路的单）；测试配置把初始延迟设成 1 小时，用例手动调。
 */
@Component
class MtOpenJob {
  private final MtOpenService open;

  MtOpenJob(MtOpenService open) {
    this.open = open;
  }

  @Scheduled(fixedDelayString = "${crm.mt.open-scan-ms:60000}", initialDelayString = "${crm.mt.open-scan-initial-delay-ms:30000}")
  void run() {
    open.markStale();
    open.recheckUnknown();
  }
}
