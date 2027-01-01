package app.crm.funds.transfer;

import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxType;
import app.crm.restore.api.RestoreResume;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * 恢复确认后发待发的划转（两个方向，第 7 批 B7-4；R-43-05 ③，order 30）：每张走 {@link TransferService#resumeAfterRestore}（发前按 CRM# 查 MT5）。
 * 互转子单（crm-batch-b#6，遗留 B7-4 ①）同一组、同一套：走 {@link AccountTransferService#resumeAfterRestore}。以前有待发、标了待核对的互转子单就挡确认，
 * 又没有页面能处理（只能改库）；现在不挡，确认后查 MT5 再决定认领结算 / 发 / 转待人工（转了待人工就能在资金单上"标完成 / 标失败"）。
 * 划转和子单按资金单 id 先后排在一起。
 */
@Component
class TransferRestoreResume implements RestoreResume {
  private final TransferService transfers;
  private final AccountTransferService accountTransfers;
  private final FundTxService funds;

  TransferRestoreResume(TransferService transfers, AccountTransferService accountTransfers, FundTxService funds) {
    this.transfers = transfers;
    this.accountTransfers = accountTransfers;
    this.funds = funds;
  }

  @Override
  public int order() {
    return 30;
  }

  @Override
  public String group() {
    return TRANSFER;
  }

  @Override
  public String label() {
    return "待发的划转（钱包 ↔ MT5、账号互转）";
  }

  @Override
  public List<Item> waiting() {
    List<Item> out = new ArrayList<>();
    List<Long> ids = new ArrayList<>(transfers.restorePendingIds());
    ids.addAll(accountTransfers.restorePendingIds());
    ids.sort(null);
    for (Long id : ids) {
      FundTx f = funds.byId(id);
      if (f != null) out.add(new Item(id, f.txNo(), f.amount()));
    }
    return out;
  }

  @Override
  public Result run(long id) {
    FundTx f = funds.byId(id);
    TransferService.Resumed r = f != null && f.type() == FundTxType.TRANSFER_CHILD ? accountTransfers.resumeAfterRestore(id) : transfers.resumeAfterRestore(id);
    return switch (r) {
      case DONE_FOUND -> Result.DONE;
      case SENT -> Result.SENT;
      case MANUAL -> Result.FAILED;
      case RETRY -> Result.RETRY;
      case SKIPPED -> Result.SKIPPED;
    };
  }
}
