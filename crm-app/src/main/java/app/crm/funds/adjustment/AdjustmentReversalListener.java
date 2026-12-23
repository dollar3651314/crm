package app.crm.funds.adjustment;

import app.crm.customer.api.Customers;
import app.crm.funds.api.Wallets;
import app.crm.funds.withdraw.WithdrawalPayoutService;
import app.crm.recon.api.ReconDiffs;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Q-D5 / Q-D6：调账提交后另开事务；锁客户行 → 加锁读该客户未处理的 TOPUP 冲正差异 → 锁钱包 → 全部 DONE 才撤 REVERSAL。
 * 规则 15：以前先锁钱包再普通读数差异，快照定在之后锁出金单 / 审批单之前；改成按全局锁顺序（客户行 → 对账差异 → 钱包）都用加锁读，
 * 和入金冲正（先锁客户行、再记差异、再挂起）同向。
 */
@Component
public class AdjustmentReversalListener {
  private static final Logger log = LoggerFactory.getLogger(AdjustmentReversalListener.class);
  private final AdjustmentRepo repo;
  private final JdbcTemplate jdbc;
  private final WithdrawalPayoutService payouts;
  private final Customers customers;

  public AdjustmentReversalListener(AdjustmentRepo repo, JdbcTemplate jdbc, WithdrawalPayoutService payouts, Customers customers) {
    this.repo = repo;
    this.jdbc = jdbc;
    this.payouts = payouts;
    this.customers = customers;
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void on(AdjustmentCommitted event) {
    try {
      customers.lockForUpdate(event.customerId());
      Long open = jdbc.queryForObject("SELECT COUNT(*) FROM recon_diff d WHERE d.customer_id=? AND d.diff_type=? AND d.status<>? FOR SHARE OF d",
          Long.class, event.customerId(), ReconDiffs.TOPUP_REVERSED, ReconDiffs.DONE);
      repo.lockWallet(event.customerId(), Wallets.MAIN);
      if (open != null && open == 0) {
        payouts.clearReversalForCustomer(event.customerId());
      }
    } catch (RuntimeException e) {
      log.warn("客户 {} 冲正扣回后撤挂起失败，保持挂起", event.customerId(), e);
    }
  }
}
