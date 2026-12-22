package app.crm.funds.internal;

import app.crm.common.audit.Audit;
import app.crm.restore.api.RestoreConversion;
import java.util.LinkedHashMap;
import java.util.Map;
import java.time.LocalDateTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 恢复数据后第一次启动的资金单转换（第 7 批 B7-2；技术方案 8.7 续第 3、4 条；R-43-02）。在 restore 模块认领到的那个事务里跑，
 * 按"出金 → 调账 → 划转"的顺序，每类先列出 id、再一张张按主键带状态条件更新（见 {@link #each}）：
 * <ol>
 *   <li>待付款（含挂起中，挂起原因不动）、付款中、付款状态不明的出金 → {@code PENDING_FIN_CONFIRM}：钱可能已经付出去了，等财务核对；</li>
 *   <li>审批阶段的出金打 {@code restore_check = PENDING_CHECK}：审批通过也只到待财务确认（N17 ①）；</li>
 *   <li>待审批的调账单打 {@code restore_check}；</li>
 *   <li>未到终态的划转（两个方向）/ 互转子单打 {@code restore_check}。</li>
 * </ol>
 * 状态直接改、不经 {@code FundTxService.transition}：一次性批量、经办人"系统·恢复数据"，审计记一条汇总（各类笔数；B7-3 核对页按状态 / restore_check 列单）。
 * <p>划转口径（#150 审查 🟡④）：{@code FAILED_VOID}（MT5 拒了、钱包没退或要人工处理）还能自动走到 {@code DONE}，算没到终态、打标；
 * {@code FAILED} 是终态（钱已退回钱包），只能由财务"改判已完成"（只改账、不发 MT5，主会话 12-22 定不拦），不打标。
 * <p>锁：只有带状态条件的 UPDATE、没有加锁读，所以不进 {@code LockOrder.SITES}（规则 6：登记了却没有加锁读会报）；顺序是 restore_state（认领）→ fund_tx。
 */
@Component
class FundsRestoreConversion implements RestoreConversion {
  private static final Logger log = LoggerFactory.getLogger(FundsRestoreConversion.class);
  /** 划转 / 互转子单还没到终态的状态（终态：DONE、FAILED） */
  static final String TRANSFER_OPEN = "('PENDING','PROCESSING','UNKNOWN','MANUAL','FAILED_VOID')";

  private final JdbcTemplate jdbc;
  private final Audit audit;

  FundsRestoreConversion(JdbcTemplate jdbc, Audit audit) {
    this.jdbc = jdbc;
    this.audit = audit;
  }

  @Override
  public int order() {
    return 10;
  }

  @Override
  public int convert(LocalDateTime now) {
    int paying = each("type='WITHDRAW' AND status IN ('WAIT_PAYMENT','PAYING','PAYOUT_UNKNOWN')",
        "status='PENDING_FIN_CONFIRM', restore_check='PENDING_CHECK'", now);
    int approving = each("type='WITHDRAW' AND status='PENDING'", "restore_check='PENDING_CHECK'", now);
    int adjust = each("type='ADJUSTMENT' AND status='PENDING'", "restore_check='PENDING_CHECK'", now);
    int transfer = each("type IN ('WALLET_TO_MT5','MT5_TO_WALLET','TRANSFER_CHILD') AND status IN " + TRANSFER_OPEN, "restore_check='PENDING_CHECK'", now);
    log.warn("恢复数据转换：出金转待财务确认 {} 笔，审批中出金 {} 笔、调账 {} 笔、划转 / 互转子单 {} 笔标待核对", paying, approving, adjust, transfer);
    Map<String, Object> counts = new LinkedHashMap<>();
    counts.put("withdrawToFinConfirm", paying);
    counts.put("withdrawApprovingMarked", approving);
    counts.put("adjustmentMarked", adjust);
    counts.put("transferMarked", transfer);
    // 和 crm restore 写的两条同一个经办人、同一类别（#150 审查 🟡⑤）：同一事务，转换回滚审计也不留
    audit.write(new Audit.Entry(new Audit.Actor(Audit.ActorType.SYSTEM, null, "系统·恢复数据"), "系统", "fund_tx", "restore", "恢复后资金单转换",
        null, counts, null, null, null, true));
    return paying + approving + adjust + transfer;
  }

  /**
   * 一张一张按主键改（id 从小到大），条件在 UPDATE 里再判一次（改不到 = 状态已经变了，跳过）。
   * 不写成一条按 (type, status) 范围的 UPDATE：那样先锁二级索引 idx_fund_tx_type_status 的一段、再等主键行，
   * 而审批通过是先锁主键行（FOR UPDATE）、再改 status 要动二级索引——两边顺序相反，并发时死锁、审批被回滚（#150 ⑦ 并发用例实测）。
   * 按主键改和审批同一个顺序（主键行 → 二级索引），只会排队、不会死锁。先读的那句是普通读、不加锁：读完到改之间状态变了的，UPDATE 的条件挡住。
   */
  private int each(String where, String set, LocalDateTime now) {
    int n = 0;
    for (Long id : jdbc.queryForList("SELECT id FROM fund_tx WHERE " + where + " ORDER BY id", Long.class)) {
      n += jdbc.update("UPDATE fund_tx SET " + set + ", updated_at=? WHERE id=? AND " + where, now, id);
    }
    return n;
  }
}
