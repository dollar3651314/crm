package archfixture.plainread.first.cross;

import org.springframework.transaction.annotation.Transactional;

/** 反例：跨表，先普通读 recon_diff（不锁的表）、再锁客户行；之后也不再普通读客户行，规则 8、9 都不报，只有规则 15 */
class CrossFx {
  Db db;

  @Transactional
  public void lift(long customerId) {
    Long open = db.count("SELECT COUNT(*) FROM recon_diff WHERE customer_id=? AND status<>'DONE'", customerId); // READ-CROSS
    if (open != null && open == 0) {
      db.query("SELECT c.id FROM customer c WHERE c.id = ? FOR UPDATE OF c", customerId); // LOCK-CROSS
      db.query("UPDATE restriction SET status = 'RELEASED' WHERE customer_id = ? AND status = 'ACTIVE'", customerId);
    }
  }
}
