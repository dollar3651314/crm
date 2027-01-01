package app.crm.funds.adjustment;

import app.crm.admin.api.AdminContext;
import app.crm.common.audit.Audit;
import app.crm.common.audit.AuditQuery;
import app.crm.common.error.BizException;
import app.crm.common.web.DataScope;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxStatus;
import app.crm.funds.api.FundTxType;
import app.crm.funds.transfer.TransferService;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 调账"执行失败·可用不足"的<b>已核</b>（#346 复审 crm-review#83 🟡1，主会话 01-01 定）：执行失败是终态，首页待办要有明确的"处理完"。
 * 不再按金额等字段模糊匹配"已补发"（撤回的、无关的同金额调账都会误消，误消比误报危险）；改成有调账权限（ZJ-07）的人在调账详情上点
 * "已核"、说明必填，写一条审计（动作 {@link #ACTION}）。待办只数"执行失败、还没有这条审计"的单。不加列、不加迁移；补发照旧另开调账，补完由人点已核。
 * <p>并发：同一事务第一句先锁这张资金单（{@link TransferService#lock}，已登记的加锁点），锁后再看有没有已核审计——两个人同时点，后到的等前一个提交后
 * 看到审计、回 409，只记一条。
 */
@Service
public class AdjustmentExecFailedAck {
  /** 审计动作原文（auditLabels.json 有中英文） */
  public static final String ACTION = "调账执行失败已核";
  static final String API = "POST /api/admin/funds/adjustments/{id}/ack-exec-failed";
  static final int NOTE_MAX = 500;
  private final JdbcTemplate jdbc;
  private final TransferService transfers;
  private final Audit audit;
  private final AuditQuery audits;
  private final TransactionTemplate tx;

  AdjustmentExecFailedAck(JdbcTemplate jdbc, TransferService transfers, Audit audit, AuditQuery audits, PlatformTransactionManager txm) {
    this.jdbc = jdbc;
    this.transfers = transfers;
    this.audit = audit;
    this.audits = audits;
    this.tx = new TransactionTemplate(txm);
  }

  /** 点"已核"：先核数据范围（范围外和不存在一样 404，存在的记越权访问），再校验说明，再在事务里锁单、判状态、判重复、写审计 */
  public void ack(long id, String note, AdminContext ctx) {
    checkVisible(ctx, id);
    String memo = note == null ? "" : note.strip();
    if (memo.isEmpty()) throw new BizException(400, "ADJ_ACK_NOTE_REQUIRED", "请写说明（核了什么：补发了哪张调账，或者为什么不补发）");
    if (memo.length() > NOTE_MAX) throw new BizException(400, "ADJ_ACK_NOTE_TOO_LONG", "说明最多 " + NOTE_MAX + " 字");
    tx.executeWithoutResult(s -> {
      FundTx f = transfers.lock(id);
      if (f == null || f.type() != FundTxType.ADJUSTMENT) throw new BizException(404, AdjustmentService.ADJUSTMENT_NOT_FOUND, "调账单不存在");
      if (f.status() != FundTxStatus.EXEC_FAILED) throw new BizException(409, "ADJ_NOT_EXEC_FAILED", "只有执行失败·可用不足的调账才需要标已核");
      if (audits.latest("fund_tx", String.valueOf(id), ACTION).isPresent()) throw new BizException(409, "ADJ_ALREADY_ACKED", "这张调账已经有人标过已核");
      Map<String, Object> after = new LinkedHashMap<>();
      after.put("status", f.status().name());
      after.put("txNo", f.txNo());
      audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), AuditQuery.FUNDS, "fund_tx", String.valueOf(id), ACTION, null, after, null,
          ctx.ip(), memo, false));
    });
  }

  /** 调账详情上显示：谁、什么时候、说明；没核过为空 */
  public Optional<Map<String, Object>> info(long id) {
    return audits.latest("fund_tx", String.valueOf(id), ACTION);
  }

  /** 首页待办用：给定的执行失败调账里还没核过的张数 */
  long notAcked(Collection<Long> execFailedIds) {
    if (execFailedIds.isEmpty()) return 0;
    List<String> ids = execFailedIds.stream().map(String::valueOf).toList();
    Set<String> acked = audits.objectIdsWithAction("fund_tx", ids, ACTION);
    return ids.stream().filter(i -> !acked.contains(i)).count();
  }

  private void checkVisible(AdminContext ctx, long id) {
    DataScope.Clause scope = ctx.scope("c.sales_id");
    List<Object> args = new ArrayList<>(scope.args());
    args.add(id);
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx f JOIN customer c ON c.id=f.customer_id WHERE " + scope.sql()
        + " AND f.id=? AND f.type='ADJUSTMENT'", Integer.class, args.toArray());
    if (n != null && n > 0) return;
    Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE id=? AND type='ADJUSTMENT'", Integer.class, id);
    if (exists != null && exists > 0) {
      audit.writeAlone(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "账号与权限", "fund_tx", String.valueOf(id), "越权访问", null, null,
          Map.of("api", API, "why", "不在数据范围"), ctx.ip(), null, false));
    }
    throw new BizException(404, AdjustmentService.ADJUSTMENT_NOT_FOUND, "调账单不存在");
  }
}
