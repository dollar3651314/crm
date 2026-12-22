package app.crm.funds.internal;

import app.crm.restore.api.RestoreConversion;
import java.time.LocalDateTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 恢复数据后第一次启动的资金单转换（第 7 批 B7-2；技术方案 8.7 续第 3、4 条；R-43-02）。在 restore 模块认领到的那个事务里跑，
 * 按"出金 → 调账 → 划转"表顺序各一条条件更新（{@code WHERE status IN (…)}），不先读：
 * <ol>
 *   <li>待付款（含挂起中，挂起原因不动）、付款中、付款状态不明的出金 → {@code PENDING_FIN_CONFIRM}：钱可能已经付出去了，等财务核对；</li>
 *   <li>审批阶段的出金打 {@code restore_check = PENDING_CHECK}：审批通过也只到待财务确认（N17 ①）；</li>
 *   <li>待审批的调账单打 {@code restore_check}；</li>
 *   <li>未到终态的划转（两个方向）/ 互转子单打 {@code restore_check}。</li>
 * </ol>
 * 状态直接改、不经 {@code FundTxService.transition}：一次性批量、经办人"系统·恢复数据"，审计记一条汇总（B7-3 核对页按状态 / restore_check 列单）。
 */
@Component
class FundsRestoreConversion implements RestoreConversion {
  private static final Logger log = LoggerFactory.getLogger(FundsRestoreConversion.class);
  /** 划转 / 互转子单还没到终态的状态（终态：DONE、FAILED） */
  static final String TRANSFER_OPEN = "('PENDING','PROCESSING','UNKNOWN','MANUAL','FAILED_VOID')";

  private final JdbcTemplate jdbc;

  FundsRestoreConversion(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public int order() {
    return 10;
  }

  @Override
  public int convert(LocalDateTime now) {
    int paying = jdbc.update("UPDATE fund_tx SET status='PENDING_FIN_CONFIRM', restore_check='PENDING_CHECK', updated_at=?"
        + " WHERE type='WITHDRAW' AND status IN ('WAIT_PAYMENT','PAYING','PAYOUT_UNKNOWN')", now);
    int approving = jdbc.update("UPDATE fund_tx SET restore_check='PENDING_CHECK', updated_at=? WHERE type='WITHDRAW' AND status='PENDING'", now);
    int adjust = jdbc.update("UPDATE fund_tx SET restore_check='PENDING_CHECK', updated_at=? WHERE type='ADJUSTMENT' AND status='PENDING'", now);
    int transfer = jdbc.update("UPDATE fund_tx SET restore_check='PENDING_CHECK', updated_at=?"
        + " WHERE type IN ('WALLET_TO_MT5','MT5_TO_WALLET','TRANSFER_CHILD') AND status IN " + TRANSFER_OPEN, now);
    log.warn("恢复数据转换：出金转待财务确认 {} 笔，审批中出金 {} 笔、调账 {} 笔、划转 / 互转子单 {} 笔标待核对", paying, approving, adjust, transfer);
    return paying + approving + adjust + transfer;
  }
}
