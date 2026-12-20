package app.crm.funds.adjustment;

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

/** Q-D5 / Q-D6：调账提交后另开事务；锁钱包 → 查该客户未处理的 TOPUP 冲正差异 → 全部 DONE 才撤 REVERSAL。 */
@Component
public class AdjustmentReversalListener {
  private static final Logger log = LoggerFactory.getLogger(AdjustmentReversalListener.class);
  private final AdjustmentRepo repo;
  private final JdbcTemplate jdbc;
  private final WithdrawalPayoutService payouts;

  public AdjustmentReversalListener(AdjustmentRepo repo, JdbcTemplate jdbc, WithdrawalPayoutService payouts) {
    this.repo = repo;
    this.jdbc = jdbc;
    this.payouts = payouts;
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void on(AdjustmentCommitted event) {
    try {
      repo.lockWallet(event.customerId(), Wallets.MAIN);
      Long open = jdbc.queryForObject("SELECT COUNT(*) FROM recon_diff WHERE customer_id=? AND diff_type=? AND status<>?",
          Long.class, event.customerId(), ReconDiffs.TOPUP_REVERSED, ReconDiffs.DONE);
      if (open != null && open == 0) {
        payouts.clearReversalForCustomer(event.customerId());
      }
    } catch (RuntimeException e) {
      log.warn("客户 {} 冲正扣回后撤挂起失败，保持挂起", event.customerId(), e);
    }
  }
}
