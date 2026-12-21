package app.crm.rebate.internal;

import app.crm.rebate.api.SettlementOps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 日结定时（任务书 -4 B5-3；技术方案 7.1）：每分钟一轮——预建今天、明天的日闸；服务器 00:20 起结前一天（更早没结完的随时补结）；
 * D 日还有待算（时钟告警暂停算佣等）就等下一分钟，恢复后自动接着结（7.1 第 3 步）。本批按时间触发，不接夜间任务链（第 6 批 7.2）。
 * 测试 profile 把首次延迟调到 1 小时，用例直接调 {@link SettlementOps}；{@code SettlementJobRegisteredTest} 核对它登记进了调度器。
 */
@Component
class SettlementJob {
  private static final Logger log = LoggerFactory.getLogger(SettlementJob.class);
  private final SettlementOps settlement;

  SettlementJob(SettlementOps settlement) {
    this.settlement = settlement;
  }

  @Scheduled(fixedDelayString = "${crm.rebate.settle-ms:60000}", initialDelayString = "${crm.rebate.settle-initial-delay-ms:60000}")
  void run() {
    try {
      for (SettlementOps.Run r : settlement.runDue()) {
        switch (r.outcome()) {
          case DONE -> {
            if (r.settled() > 0 || r.late() > 0) log.info("日结 {}：新出日结单 {} 张，迟到成交 {} 笔", r.serverDay(), r.settled(), r.late());
          }
          case WAITING_CALC -> log.warn("日结 {}：当天还有待算的成交，等算完再结", r.serverDay());
          case PAUSED_CLOCK -> log.warn("日结 {}：时钟告警暂停算佣，恢复后自动接着结", r.serverDay());
          case BUSY -> log.info("日结 {}：拉成交的任务在跑，下一分钟再来", r.serverDay());
          case UNSETTLED -> log.error("日结 {}：结完一遍还有待结算的明细，闸没关、已发高级提醒，下一分钟重试", r.serverDay());
          case NOT_DUE -> { }
        }
      }
    } catch (RuntimeException e) {
      log.error("日结这一轮失败（下一分钟重跑）：{}", e.toString(), e);
    }
  }
}
