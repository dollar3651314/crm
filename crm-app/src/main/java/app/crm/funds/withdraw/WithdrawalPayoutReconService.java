package app.crm.funds.withdraw;

import app.crm.common.time.ServerTime;
import app.crm.funds.api.WithdrawalPayoutRecon;
import app.crm.payment.api.TopUpPayout;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** {@link WithdrawalPayoutRecon} 的实现（第 6 批 B6-5）。TopUP 查询都在事务外；判和记差异在 {@link WithdrawalPayoutService#reconcilePaid} 的事务里（先锁出金单）。 */
@Service
class WithdrawalPayoutReconService implements WithdrawalPayoutRecon {
  private static final Logger log = LoggerFactory.getLogger(WithdrawalPayoutReconService.class);

  private final JdbcTemplate jdbc;
  private final WithdrawalRepo repo;
  private final WithdrawalPayoutService payouts;
  private final TopUpPayout topUp;

  WithdrawalPayoutReconService(JdbcTemplate jdbc, WithdrawalRepo repo, WithdrawalPayoutService payouts, TopUpPayout topUp) {
    this.jdbc = jdbc;
    this.repo = repo;
    this.payouts = payouts;
    this.topUp = topUp;
  }

  @Override
  public Day reconcile(LocalDate serverDay) {
    LocalDateTime from = LocalDateTime.ofInstant(ServerTime.dayStartUtc(serverDay), ZoneOffset.UTC);
    LocalDateTime to = LocalDateTime.ofInstant(ServerTime.dayEndUtc(serverDay), ZoneOffset.UTC);
    // D 日有动静 = D 日内更新过（发出、变终态、退回……）；付款状态不明的不管哪天都判（推断：不明的单最需要对）。没发出去的（待审批、驳回、撤回）不判
    List<Long> ids = jdbc.queryForList("SELECT id FROM fund_tx WHERE type='WITHDRAW'"
        + " AND status IN ('PAYING','PAYOUT_UNKNOWN','FAILED','REFUNDED','DONE')"
        + " AND ((updated_at >= ? AND updated_at < ?) OR status='PAYOUT_UNKNOWN') ORDER BY id", Long.class, from, to);
    int checked = 0;
    int matched = 0;
    List<Found> found = new ArrayList<>();
    boolean tg1 = topUp.tg1Online();
    for (long id : ids) {
      WithdrawalRepo.Row row = repo.byId(id);
      if (row == null) continue;
      TopUpPayout.PayoutResponse q;
      try {
        if (row.payoutNo() != null) q = topUp.queryWithdrawal(row.payoutNo());
        else if (tg1) q = topUp.queryByMerchantRef(row.txNo());
        else continue; // Q6 A：TG-1 没上线、没有付款编号的查不到，不判，算没覆盖
      } catch (RuntimeException e) {
        log.warn("出金付款对账：{} 查 TopUP 失败：{}", row.txNo(), e.toString());
        continue;
      }
      if (q == null || !q.ok()) {
        if (q != null && q.httpStatus() == 404 && row.payoutNo() == null) { // 按单号查不到 = TopUP 没有这一笔，不是已付款
          checked++;
          matched++;
        }
        continue;
      }
      checked++;
      if (!"completed".equals(q.status() == null ? "" : q.status().strip().toLowerCase(Locale.ROOT))) {
        matched++; // TopUP 没付（或还在处理）：和 crm 的不明 / 失败 / 退回不矛盾，不记
        continue;
      }
      if (!java.util.Set.of("PAYOUT_UNKNOWN", "FAILED", "REFUNDED").contains(row.status())) {
        matched++; // crm 已完成 = 一致；付款中 = 回调还没到，交给每 5 分钟的查询
        continue;
      }
      WithdrawalPayoutService.ReconOutcome out = payouts.reconcilePaid(id, q);
      if (out.diffType() == null) {
        matched++;
      } else {
        found.add(new Found(out.diffType(), row.txNo(), row.customerId(), out.fresh()));
      }
    }
    return new Day(checked, ids.size(), matched, found);
  }
}
