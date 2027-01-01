package app.crm.funds.transfer;

import app.crm.admin.api.AdminContext;
import app.crm.common.audit.Audit;
import app.crm.common.audit.AuditQuery;
import app.crm.common.error.BizException;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxStatus;
import app.crm.funds.api.FundTxType;
import app.crm.recon.api.ReconDiffs;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第 6 批 B6-6 划转"改判完成"（AC-06-07、AC-06-53）：差异"MT5 有、crm 没完成"（{@link ReconDiffs#CRM_NOT_DONE}）——标了失败的划转单 MT5 那边又出现了。
 * 一个事务：先锁客户行（#177 方向 B），<b>再锁划转单</b>（和日对账解冻、财务标失败同一把锁）→ 锁后重读：要是已失败；钱包 → MT5 的单还要已经解冻（还冻着的由日对账自己判，
 * 不在这里结算）→ 已失败 → 已完成（{@link FundTxService#rejudgeTransferDone}，唯一入口）→ 审计 → 最后一句差异条件更新成"已改判"。
 * 不动钱包：钱包 → MT5 之后从这条差异发起扣回调账（主钱包，扣到 0 记欠款），MT5 → 钱包之后发起补加调账（{@code ADD_BACK}），调账通过时差异自动已处理。
 */
@Service
public class TransferRejudgeService {
  private final ReconDiffs diffs;
  private final TransferService transfers;
  private final FundTxService funds;
  private final Audit audit;
  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final app.crm.customer.api.Customers customers;

  public TransferRejudgeService(ReconDiffs diffs, TransferService transfers, FundTxService funds, Audit audit, JdbcTemplate jdbc,
      PlatformTransactionManager txm, app.crm.customer.api.Customers customers) {
    this.customers = customers;
    this.diffs = diffs;
    this.transfers = transfers;
    this.funds = funds;
    this.audit = audit;
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(txm);
  }

  /** 这条差异归不归这里管（MT5 一方的"MT5 有、crm 没完成"） */
  public static boolean handles(ReconDiffs.Diff d) {
    return d != null && ReconDiffs.PARTY_MT5.equals(d.party()) && ReconDiffs.CRM_NOT_DONE.equals(d.type());
  }

  public Map<String, Object> rejudge(AdminContext ctx, long diffId, String reason) {
    // 先核数据范围（crm-batch-b#1，同出金改判）
    ReconDiffs.Diff d = diffs.findVisible(ctx, diffId, "POST /api/admin/recon/diffs/{id}/rejudge");
    if (!handles(d)) throw new BizException(409, "DIFF_METHOD", "只有\"MT5 有、crm 没完成\"的划转差异能改判完成");
    if (!ReconDiffs.PROCESSING.equals(d.status()) || d.claimedBy() == null || d.claimedBy() != ctx.staffId()) {
      throw new BizException(409, "DIFF_NOT_MINE", "先领取这条差异，且只能由领取人处理（别人领取的、已处理的都不行），请刷新");
    }
    String why = reason == null ? "" : reason.strip();
    if (why.isEmpty()) throw new BizException(400, "REASON_REQUIRED", "请填写改判原因（例如 MT5 成交号）");
    if (why.length() > 500) throw new BizException(400, "REASON_TOO_LONG", "原因最多 500 字");
    List<Map<String, Object>> ids = jdbc.queryForList("SELECT id, customer_id FROM fund_tx WHERE tx_no=? AND type IN ('WALLET_TO_MT5', 'MT5_TO_WALLET')", d.refNo());
    if (ids.isEmpty()) throw new BizException(404, FundTxService.FUND_TX_NOT_FOUND, "划转单不存在");
    long id = ((Number) ids.get(0).get("id")).longValue();
    long customerId = ((Number) ids.get(0).get("customer_id")).longValue();
    transfers.checkVisible(ctx, id, "POST /api/admin/recon/diffs/{id}/rejudge"); // 数据范围：看不到的单按不存在
    Audit.Actor actor = Audit.Actor.staff(ctx.staffId(), ctx.name());
    FundTx done = tx.execute(s -> {
      // 第一句：锁这位客户的客户行（#177 方向 B，Amos 12-23 定：写带客户外键的行（业绩事件）、改对账差异的事务第一步先锁客户行；
      // 和扣回监听器、导入加限制、回调、日对账同一把锁排队。客户号建单后不变，事务外读）
      customers.lockForUpdate(customerId);
      // 再锁划转单（"资金单"层，不带 JOIN / 子查询）
      FundTx f = transfers.lock(id);
      if (f == null) throw new BizException(404, FundTxService.FUND_TX_NOT_FOUND, "划转单不存在");
      if (f.status() != FundTxStatus.FAILED) {
        throw new BizException(409, "TRANSFER_STATE", "这张划转单不是已失败（现在是 " + f.status().name() + "），不能改判");
      }
      if (f.type() == FundTxType.WALLET_TO_MT5 && transfers.unfrozenAtLocked(id) == null) {
        throw new BizException(409, "TRANSFER_FROZEN", "这张钱包 → MT5 的单还冻着，日对账查到 MT5 有这笔会自己改判完成（结算冻结），不用扣回");
      }
      funds.rejudgeTransferDone(id, actor, "改判完成（对账差异 " + diffId + "）：" + why);
      Map<String, Object> after = new LinkedHashMap<>();
      after.put("status", FundTxStatus.DONE.name());
      after.put("diffId", diffId);
      after.put("amount", f.amount().setScale(2).toPlainString());
      after.put("next", f.type() == FundTxType.WALLET_TO_MT5 ? "CLAWBACK" : "ADD_BACK");
      audit.write(new Audit.Entry(actor, AuditQuery.FUNDS, "fund_tx", String.valueOf(id), "划转改判完成", Map.of("status", f.status().name()), after,
          Map.of("txNo", f.txNo()), ctx.ip(), why, true));
      // 最后一句：差异条件更新（本人领取、处理中、还没改判）
      if (!diffs.markRejudged(diffId, ctx.staffId())) {
        throw new BizException(409, "DIFF_NOT_MINE", "这条差异刚被放回、改判过或处理了，请刷新");
      }
      return f;
    });
    return Map.of("id", diffId, "status", ReconDiffs.PROCESSING, "handleMethod", ReconDiffs.METHOD_REJUDGE, "transferId", id, "transferStatus", "DONE",
        "next", done.type() == FundTxType.WALLET_TO_MT5 ? "clawback" : "addBack");
  }
}
