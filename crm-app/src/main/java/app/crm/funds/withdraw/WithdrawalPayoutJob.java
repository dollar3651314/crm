package app.crm.funds.withdraw;

import app.crm.common.monitor.JobRuns;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 第 4 批 B4-1：每 5 分钟按付款编号查一次未完成的出金（回调或查询都能完成，技术方案 5.5）。 */
@Component
public class WithdrawalPayoutJob {
  private static final Logger log = LoggerFactory.getLogger(WithdrawalPayoutJob.class);

  /** 运行监控"定时任务太久没跑成"里的名字（crm-batch-b#1） */
  static final String JOB_RETRY = "WITHDRAW_PAYOUT_RETRY";
  static final String JOB_REDISPATCH = "WITHDRAW_PAYOUT_REDISPATCH";
  static final String JOB_QUERY = "WITHDRAW_PAYOUT_QUERY";
  private final WithdrawalPayoutService service;
  private final JobRuns runs;

  public WithdrawalPayoutJob(WithdrawalPayoutService service, JobRuns runs,
      @Value("${crm.withdraw.payout-retry-ms:60000}") long retryMs, @Value("${crm.withdraw.payout-retry-initial-delay-ms:30000}") long retryFirstMs,
      @Value("${crm.withdraw.payout-redispatch-ms:60000}") long redispatchMs, @Value("${crm.withdraw.payout-redispatch-initial-delay-ms:45000}") long redispatchFirstMs,
      @Value("${crm.withdraw.payout-query-ms:300000}") long queryMs, @Value("${crm.withdraw.payout-query-initial-delay-ms:60000}") long queryFirstMs) {
    this.service = service;
    this.runs = runs;
    runs.register(JOB_RETRY, "出金待付款重发", "Resend waiting payouts", retryMs, retryFirstMs);
    runs.register(JOB_REDISPATCH, "出金付款中补发", "Re-dispatch stuck payouts", redispatchMs, redispatchFirstMs);
    runs.register(JOB_QUERY, "出金付款查询", "Query payout status", queryMs, queryFirstMs);
  }

  /** B4-5：每 1 分钟重发「待付款」单；TopUP 恢复后自动再发，同一 merchant_ref。 */
  @Scheduled(fixedDelayString = "${crm.withdraw.payout-retry-ms:60000}",
      initialDelayString = "${crm.withdraw.payout-retry-initial-delay-ms:30000}")
  public void retry() {
    runs.begin(JOB_RETRY);
    try {
      int n = service.retryWaiting();
      if (n > 0) log.info("出金待付款重发 {} 笔", n);
      runs.ok(JOB_RETRY);
    } catch (RuntimeException e) {
      log.warn("出金待付款重发失败，下一轮再试", e);
    }
  }

  /**
   * crm-async-dispatch#1：每 1 分钟补发"付款中、没有付款编号、2 分钟没人在发"的单（提交后交给发送线程后进程重启、队列满、发到一半挂了）。
   * TG-1 有没有上线都补（不靠按单号查）。
   */
  @Scheduled(fixedDelayString = "${crm.withdraw.payout-redispatch-ms:60000}",
      initialDelayString = "${crm.withdraw.payout-redispatch-initial-delay-ms:45000}")
  public void redispatch() {
    runs.begin(JOB_REDISPATCH);
    try {
      int n = service.redispatchRound();
      if (n > 0) log.info("出金付款中补发 {} 笔", n);
      runs.ok(JOB_REDISPATCH);
    } catch (RuntimeException e) {
      log.warn("出金付款中补发失败，下一轮再试", e);
    }
  }

  @Scheduled(fixedDelayString = "${crm.withdraw.payout-query-ms:300000}",
      initialDelayString = "${crm.withdraw.payout-query-initial-delay-ms:60000}")
  public void query() {
    runs.begin(JOB_QUERY);
    try {
      int n = service.queryRound();
      if (n > 0) log.info("出金付款查询推进 {} 笔", n);
      runs.ok(JOB_QUERY);
    } catch (RuntimeException e) {
      log.warn("出金付款查询失败，下一轮再试", e);
    }
  }
}
