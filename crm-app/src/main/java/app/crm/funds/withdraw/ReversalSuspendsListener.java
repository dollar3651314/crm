package app.crm.funds.withdraw;

import app.crm.funds.api.ReversalSuspends;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/** 回调事务提交后再挂起，避免在冲正入金单的同一事务里把钱包锁排在 fund_tx 后面。 */
@Component
public class ReversalSuspendsListener {
  private static final Logger log = LoggerFactory.getLogger(ReversalSuspendsListener.class);
  private final WithdrawalPayoutService payouts;

  public ReversalSuspendsListener(WithdrawalPayoutService payouts) {
    this.payouts = payouts;
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void on(ReversalSuspends event) {
    try {
      payouts.addReversalForCustomer(event.customerId());
    } catch (RuntimeException e) {
      log.error("客户 {} 入金冲正后挂起出金失败，保持原状态", event.customerId(), e);
    }
  }
}
