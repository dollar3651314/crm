package archfixture.plainread.first.lift;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 反例：#161 bb606ba 的 RestoreOrphanService#liftIfAllDone 原样（"RR 快照早于加锁"第 7 次）。事务外先读差异（不算），
 * REQUIRES_NEW 回调里第一句普通读 recon_diff 定下快照，之后 releaseBySystem 才锁客户行 → 规则 15。
 */
class LiftFx {
  Db db;
  RestrictionsFx restrictions;
  private final TransactionTemplate liftTx;

  LiftFx(PlatformTransactionManager txm) {
    this.liftTx = new TransactionTemplate(txm);
    this.liftTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  void liftIfAllDone(long diffId) {
    db.query("SELECT customer_id, diff_type FROM recon_diff WHERE id=?", diffId); // OUTSIDE-TX
    long customerId = 1L;
    liftTx.executeWithoutResult(st -> {
      Long open = db.count("SELECT COUNT(*) FROM recon_diff WHERE customer_id=? AND status<>?", customerId, "DONE"); // READ-COUNT
      if (open != null && open == 0) {
        restrictions.releaseBySystem(customerId);
      }
    });
  }
}

class RestrictionsFx {
  Db db;

  void releaseBySystem(long customerId) {
    db.query("SELECT c.id FROM customer c WHERE c.id = ? FOR UPDATE OF c", customerId); // LOCK-CUSTOMER
    db.query("UPDATE restriction SET status = 'RELEASED' WHERE customer_id = ? AND status = 'ACTIVE'", customerId);
  }
}
