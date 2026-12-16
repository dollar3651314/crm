package app.crm.tradeacct.internal;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 改杠杆单恢复扫描（B2-4，R-15-07；🔴G 接上定时器）：每分钟一轮 {@link MtLeverageService#scanStale}——
 * 已通过但超过 60 秒还没发出去的（提交后发送那一步没跑成：进程重启、发送前出错）重新发；发出 30 秒还没结果的转不明；
 * 不明的每 5 分钟按账号查一次，发出 30 分钟还不明转待人工。启动 30 秒后跑第一轮；测试配置把初始延迟设成 1 小时，用例手动调。
 */
@Component
class MtLeverageJob {
  private final MtLeverageService leverage;

  MtLeverageJob(MtLeverageService leverage) {
    this.leverage = leverage;
  }

  @Scheduled(fixedDelayString = "${crm.mt.leverage-scan-ms:60000}", initialDelayString = "${crm.mt.leverage-scan-initial-delay-ms:30000}")
  void run() {
    leverage.scanStale();
  }
}
