package app.crm.funds.withdraw;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 第 4 批 B4-1：每 5 分钟按付款编号查一次未完成的出金（回调或查询都能完成，技术方案 5.5）。 */
@Component
public class WithdrawalPayoutJob {
  private static final Logger log = LoggerFactory.getLogger(WithdrawalPayoutJob.class);

  private final WithdrawalPayoutService service;

  public WithdrawalPayoutJob(WithdrawalPayoutService service) {
    this.service = service;
  }

  @Scheduled(fixedDelayString = "${crm.withdraw.payout-query-ms:300000}",
      initialDelayString = "${crm.withdraw.payout-query-initial-delay-ms:60000}")
  public void query() {
    try {
      int n = service.queryRound();
      if (n > 0) log.info("出金付款查询推进 {} 笔", n);
    } catch (RuntimeException e) {
      log.warn("出金付款查询失败，下一轮再试", e);
    }
  }
}
