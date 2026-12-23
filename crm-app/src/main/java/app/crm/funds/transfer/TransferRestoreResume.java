package app.crm.funds.transfer;

import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.restore.api.RestoreResume;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 恢复确认后发待发的划转（两个方向，第 7 批 B7-4；R-43-05 ③，order 30）：每张走 {@link TransferService#resumeAfterRestore}（发前按 CRM# 查 MT5）。
 * 互转（父单 + 两段子单）本版还不会在确认后自动发：有没到终态、标了待核对的互转子单就<b>挡确认</b>并列单号（宁可停，不能发两次；进待办）。
 */
@Component
class TransferRestoreResume implements RestoreResume {
  private final TransferService transfers;
  private final FundTxService funds;
  private final JdbcTemplate jdbc;

  TransferRestoreResume(TransferService transfers, FundTxService funds, JdbcTemplate jdbc) {
    this.transfers = transfers;
    this.funds = funds;
    this.jdbc = jdbc;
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
    return "待发的划转（钱包 ↔ MT5）";
  }

  @Override
  public List<Item> waiting() {
    List<Item> out = new ArrayList<>();
    for (Long id : transfers.restorePendingIds()) {
      FundTx f = funds.byId(id);
      if (f != null) out.add(new Item(id, f.txNo(), f.amount()));
    }
    return out;
  }

  @Override
  public Result run(long id) {
    return switch (transfers.resumeAfterRestore(id)) {
      case DONE_FOUND -> Result.DONE;
      case SENT -> Result.SENT;
      case MANUAL -> Result.FAILED;
      case RETRY -> Result.RETRY;
      case SKIPPED -> Result.SKIPPED;
    };
  }

  @Override
  public List<String> blockers() {
    return jdbc.queryForList("SELECT tx_no FROM fund_tx WHERE type='TRANSFER_CHILD' AND restore_check='PENDING_CHECK' AND status='PENDING'"
        + " ORDER BY id", String.class).stream().map(n -> "互转子单 " + n + "（确认后还不会自动发，先人工处理）").toList();
  }
}
