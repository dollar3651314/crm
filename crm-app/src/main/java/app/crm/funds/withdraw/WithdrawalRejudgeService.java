package app.crm.funds.withdraw;

import app.crm.admin.api.AdminContext;
import app.crm.common.audit.Audit;
import app.crm.common.audit.AuditQuery;
import app.crm.common.error.BizException;
import app.crm.funds.api.FundTxService;
import app.crm.recon.api.ReconDiffs;
import app.crm.sales.api.PerfEvents;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第 6 批 B6-5 出金"改判已完成"（R-05-16、R-13-05、AC-05-60、AC-12-62）：差异"已退回钱包后 TopUP 又付了"由领取人改判。
 * 一个事务：先锁客户行（#177 方向 B），<b>再锁出金单</b>（和退回钱包、回调、日对账同一把锁）→ 已退回 → 已完成（{@link FundTxService#rejudgeWithdrawalDone}，唯一入口）
 * → 按<b>改判那一刻</b>写出金业绩（记给那一刻的销售；退回时没写过，所以这里写第一次）→ 审计 → 最后一句差异条件更新成"已改判"。
 * 不动钱包：钱由之后从这条差异发起的扣回调账（B6-3 / B4-3）扣，调账通过时差异自动已处理。
 */
@Service
public class WithdrawalRejudgeService {
  private final ReconDiffs diffs;
  private final WithdrawalRepo repo;
  private final WithdrawalPayoutService payouts;
  private final FundTxService funds;
  private final PerfEvents perf;
  private final Audit audit;
  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final TransactionTemplate tx;
  private final app.crm.customer.api.Customers customers;

  public WithdrawalRejudgeService(ReconDiffs diffs, WithdrawalRepo repo, WithdrawalPayoutService payouts, FundTxService funds, PerfEvents perf,
      Audit audit, JdbcTemplate jdbc, Clock clock, PlatformTransactionManager txm, app.crm.customer.api.Customers customers) {
    this.customers = customers;
    this.diffs = diffs;
    this.repo = repo;
    this.payouts = payouts;
    this.funds = funds;
    this.perf = perf;
    this.audit = audit;
    this.jdbc = jdbc;
    this.clock = clock;
    this.tx = new TransactionTemplate(txm);
  }

  public Map<String, Object> rejudge(AdminContext ctx, long diffId, String reason) {
    ReconDiffs.Diff d = diffs.find(diffId);
    if (d == null) throw new BizException(404, "NOT_FOUND", "没有这条差异");
    if (!ReconDiffs.PARTY_TOPUP.equals(d.party()) || !ReconDiffs.PAYOUT_PAID_AFTER_REFUND.equals(d.type())) {
      throw new BizException(409, "DIFF_METHOD", "只有\"出金已退回钱包后 TopUP 又付了\"的差异能改判已完成");
    }
    if (!ReconDiffs.PROCESSING.equals(d.status()) || d.claimedBy() == null || d.claimedBy() != ctx.staffId()) {
      throw new BizException(409, "DIFF_NOT_MINE", "先领取这条差异，且只能由领取人处理（别人领取的、已处理的都不行），请刷新");
    }
    String why = reason == null ? "" : reason.strip();
    if (why.isEmpty()) throw new BizException(400, "REASON_REQUIRED", "请填写改判原因（例如 TopUP 后台付款记录）");
    if (why.length() > 500) throw new BizException(400, "REASON_TOO_LONG", "原因最多 500 字");
    List<Map<String, Object>> ids = jdbc.queryForList("SELECT id, customer_id FROM fund_tx WHERE tx_no=? AND type='WITHDRAW'", d.refNo());
    if (ids.isEmpty()) throw new BizException(404, "WITHDRAWAL_NOT_FOUND", "出金单不存在");
    long id = ((Number) ids.get(0).get("id")).longValue();
    long customerId = ((Number) ids.get(0).get("customer_id")).longValue();
    payouts.adminDetail(id, ctx); // 数据范围：看不到的单按不存在
    Audit.Actor actor = Audit.Actor.staff(ctx.staffId(), ctx.name());
    tx.executeWithoutResult(s -> {
      // 第一句：锁这位客户的客户行（#177 方向 B，Amos 12-23 定：写带客户外键的行（业绩事件）、改对账差异的事务第一步先锁客户行；
      // 和扣回监听器、导入加限制、回调、日对账同一把锁排队。客户号建单后不变，事务外读）
      customers.lockForUpdate(customerId);
      // 再锁出金单（"出金单"层，不带 JOIN / 子查询）
      WithdrawalRepo.Row row = repo.lockForUpdate(id);
      if (row == null) throw new BizException(404, "WITHDRAWAL_NOT_FOUND", "出金单不存在");
      if (!"REFUNDED".equals(row.status())) {
        throw new BizException(409, "WITHDRAWAL_STATE", "这张出金单不是已退回钱包（现在是 " + row.status() + "），不能改判");
      }
      funds.rejudgeWithdrawalDone(id, actor, "改判已完成（对账差异 " + diffId + "）：" + why);
      Instant at = clock.instant();
      perf.record(PerfEvents.WITHDRAW, row.txNo(), row.customerId(), at, row.amount().negate());
      Map<String, Object> after = new LinkedHashMap<>();
      after.put("status", "DONE");
      after.put("diffId", diffId);
      after.put("amount", row.amount().setScale(2).toPlainString());
      audit.write(new Audit.Entry(actor, AuditQuery.FUNDS, "fund_tx", String.valueOf(id), "出金改判已完成", Map.of("status", "REFUNDED"), after,
          Map.of("txNo", row.txNo()), ctx.ip(), why, true));
      // 最后一句：差异条件更新（本人领取、处理中、还没改判）
      if (!diffs.markRejudged(diffId, ctx.staffId())) {
        throw new BizException(409, "DIFF_NOT_MINE", "这条差异刚被放回、改判过或处理了，请刷新");
      }
    });
    return Map.of("id", diffId, "status", ReconDiffs.PROCESSING, "handleMethod", ReconDiffs.METHOD_REJUDGE, "withdrawalId", id, "withdrawalStatus", "DONE");
  }
}
