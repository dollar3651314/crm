package app.crm.funds.transfer;

import app.crm.restore.api.RestoreGate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * B3-5 划转的两条定时任务（技术方案 5.4）：
 * <ul>
 *   <li>处理中超过 30 秒没有结果 → 状态不明（每分钟）；</li>
 *   <li>状态不明只按单号查、不重发；满 30 分钟查不到 → 待人工（每 5 分钟）。</li>
 * </ul>
 * 频率从配置读，首轮都在 1 分钟内，测试从调度器注册表里证明真的接上了。
 */
@Component
public class TransferJobs {
  private static final Logger log = LoggerFactory.getLogger(TransferJobs.class);
  private final TransferService transfers;
  private final AccountTransferService accountTransfers;
  private final RestoreGate restore;

  public TransferJobs(TransferService transfers, AccountTransferService accountTransfers, RestoreGate restore) {
    this.restore = restore;
    this.transfers = transfers;
    this.accountTransfers = accountTransfers;
  }

  @Scheduled(fixedDelayString = "${crm.transfer.stale-scan-ms:60000}",
      initialDelayString = "${crm.transfer.stale-scan-initial-delay-ms:60000}")
  public void markStale() {
    if (restore.pending()) return; // B7-2：恢复数据待确认，本轮跳过（在途划转由核对页处理）
    try {
      int n = transfers.markStaleUnknown() + accountTransfers.markStaleUnknown();
      if (n > 0) log.info("划转：{} 张处理中超 30 秒改成状态不明", n);
    } catch (RuntimeException e) {
      log.warn("划转：处理中扫描失败：{}", e.getClass().getSimpleName());
    }
  }

  @Scheduled(fixedDelayString = "${crm.transfer.unknown-query-ms:300000}",
      initialDelayString = "${crm.transfer.unknown-query-initial-delay-ms:60000}")
  public void queryUnknown() {
    if (restore.pending()) return; // B7-2：本轮跳过（查到结果会入账 / 发互转第二腿）
    try {
      int n = transfers.resolveUnknown() + accountTransfers.resolveRound();
      if (n > 0) log.info("划转：状态不明处理了 {} 张", n);
    } catch (RuntimeException e) {
      log.warn("划转：状态不明查询失败：{}", e.getClass().getSimpleName());
    }
  }
}
