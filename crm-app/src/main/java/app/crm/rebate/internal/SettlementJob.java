package app.crm.rebate.internal;

import app.crm.common.monitor.JobRuns;
import app.crm.rebate.api.SettlementOps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 日闸预建（任务书 -4 B5-3；技术方案 7.1 第 4 步）：每分钟一轮预建今天、明天的日闸，算佣写明细时总有行可锁。
 * 第 6 批 B6-1 起结前一天（和更早没结完的天）改由夜间任务链第 ①、② 步调 {@link SettlementOps#refill}、{@link SettlementOps#closeAndSettle}（7.2"按依赖触发"），这里不再结。
 * 测试 profile 把首次延迟调到 1 小时，用例直接调 {@link SettlementOps}；{@code SettlementJobRegisteredTest} 核对它登记进了调度器。
 */
@Component
class SettlementJob {
  private static final Logger log = LoggerFactory.getLogger(SettlementJob.class);
  /** 运行监控"定时任务太久没跑成"里的名字（crm-batch-b#1） */
  static final String JOB = "SETTLEMENT_GATES";
  private final SettlementOps settlement;
  private final JobRuns runs;

  SettlementJob(SettlementOps settlement, JobRuns runs, @Value("${crm.rebate.settle-ms:60000}") long everyMs,
      @Value("${crm.rebate.settle-initial-delay-ms:60000}") long firstMs) {
    this.settlement = settlement;
    this.runs = runs;
    runs.register(JOB, "预建日闸（算佣、日结前提）", "Prepare daily settlement gates", everyMs, firstMs);
  }

  @Scheduled(fixedDelayString = "${crm.rebate.settle-ms:60000}", initialDelayString = "${crm.rebate.settle-initial-delay-ms:60000}")
  void run() {
    runs.begin(JOB);
    try {
      settlement.prepareGates();
      runs.ok(JOB);
    } catch (RuntimeException e) {
      log.error("预建日闸这一轮失败（下一分钟重来）：{}", e.toString(), e);
    }
  }
}
