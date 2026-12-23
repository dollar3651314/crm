package archfixture.plainread.first.good;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 正例（都不报规则 15）：
 * <ul>
 *   <li>#161 改好的写法：REQUIRES_NEW 回调里先锁客户行，再普通读 recon_diff（快照晚于加锁）；</li>
 *   <li>普通读在事务外，事务里第一句就是加锁读；</li>
 *   <li>普通读和加锁读在两个独立事务里（外面没有事务，各自一个 tx.execute）；</li>
 *   <li>事务里只有普通读、没有加锁读。</li>
 * </ul>
 */
class GoodFx {
  Db db;
  private final TransactionTemplate liftTx;
  TransactionTemplate tx;

  GoodFx(PlatformTransactionManager txm) {
    this.liftTx = new TransactionTemplate(txm);
    this.liftTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  void liftFixed(long customerId) {
    liftTx.executeWithoutResult(st -> {
      db.query("SELECT c.id FROM customer c WHERE c.id = ? FOR UPDATE OF c", customerId);
      Long open = db.count("SELECT COUNT(*) FROM recon_diff WHERE customer_id=? AND status<>'DONE'", customerId);
      if (open != null && open == 0) db.query("UPDATE restriction SET status = 'RELEASED' WHERE customer_id = ? AND status = 'ACTIVE'", customerId);
    });
  }

  void readOutside(long customerId) {
    db.count("SELECT COUNT(*) FROM recon_diff WHERE customer_id=?", customerId);
    tx.executeWithoutResult(st -> db.query("SELECT c.id FROM customer c WHERE c.id = ? FOR UPDATE OF c", customerId));
  }

  void twoTx(long customerId) {
    tx.executeWithoutResult(st -> db.count("SELECT COUNT(*) FROM recon_diff WHERE customer_id=?", customerId));
    tx.executeWithoutResult(st -> db.query("SELECT c.id FROM customer c WHERE c.id = ? FOR UPDATE OF c", customerId));
  }

  @Transactional
  public long readOnly(long customerId) {
    Long n = db.count("SELECT COUNT(*) FROM recon_diff WHERE customer_id=?", customerId);
    return n == null ? 0 : n;
  }
}
