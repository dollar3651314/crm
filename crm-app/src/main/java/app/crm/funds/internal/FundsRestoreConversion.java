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
 *   <li>未到终态的划转（两个方向）/ 互转子单打 {@code restore_check}；钱包 → MT5 的 {@code FAILED}（钱还冻着、等日对账）也打。</li>
 * </ol>
 * 状态直接改、不经 {@code FundTxService.transition}：一次性批量、经办人"系统·恢复数据"，审计记一条汇总（各类笔数；B7-3 核对页按状态 / restore_check 列单）。
 * <p>划转口径（#150 审查 🟡④；复审 🟡2 主会话 12-22 定）和 {@code FundsHealth.FROZEN} 对齐：
 * <ul>
 *   <li>钱包 → MT5 {@code FAILED} = 财务标失败、<b>钱还冻着</b>，等日对账（{@code TransferReconService}）在 MT5 查到就改判完成、查不到就解冻（记 {@code unfrozen_at_utc}）
 *       → 钱没落定，打标，B7-3 核对页要列出来；已解冻的（{@code unfrozen_at_utc} 有值）不打；</li>
 *   <li>钱包 → MT5 {@code FAILED_VOID} = MT5 明确拒绝、钱已解冻退回、单号作废，但还能改判完成（R-06-08）→ 照旧打标；</li>
 *   <li>MT5 → 钱包、互转子单的 {@code FAILED} 是终态（没冻钱），只能由财务"改判已完成"（只改账、不发 MT5，主会话 12-22 定不拦）→ 不打。</li>
 * </ul>
 * <p>锁：只有带状态条件的 UPDATE、没有加锁读，所以不进 {@code LockOrder.SITES}（规则 6：登记了却没有加锁读会报）；顺序是 restore_state（认领）→ fund_tx。
 */
@Component
class FundsRestoreConversion implements RestoreConversion {
  private static final Logger log = LoggerFactory.getLogger(FundsRestoreConversion.class);
  /** 划转 / 互转子单还没到终态的状态（终态：DONE、FAILED） */
  static final String TRANSFER_OPEN = "('PENDING','PROCESSING','UNKNOWN','MANUAL','FAILED_VOID')";
  /** 要打待核对的划转 / 互转子单：没到终态的，加上钱包 → MT5 已标失败、钱还冻着等日对账的（同 FundsHealth.FROZEN） */
  static final String TRANSFER_MARK = "((type IN ('WALLET_TO_MT5','MT5_TO_WALLET','TRANSFER_CHILD') AND status IN " + TRANSFER_OPEN + ")"
      + " OR (type='WALLET_TO_MT5' AND status='FAILED' AND unfrozen_at_utc IS NULL))";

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
        // B7-3：先记下原来的状态（MySQL 的 SET 从左到右算，restore_prev_status 取到的是改之前的 status），核对页"恢复前"一列用
        "restore_prev_status=status, status='PENDING_FIN_CONFIRM', restore_check='PENDING_CHECK'", now);
    int approving = each("type='WITHDRAW' AND status='PENDING'", "restore_check='PENDING_CHECK'", now);
    int adjust = each("type='ADJUSTMENT' AND status='PENDING'", "restore_check='PENDING_CHECK'", now);
    int transfer = each(TRANSFER_MARK, "restore_check='PENDING_CHECK'", now);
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
