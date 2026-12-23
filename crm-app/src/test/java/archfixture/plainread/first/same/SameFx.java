package archfixture.plainread.first.same;

import org.springframework.transaction.annotation.Transactional;

/** 反例：同一张表，先普通读客户行、再锁客户行（规则 9 也报，规则 15 单独报一条） */
class SameFx {
  Db db;

  @Transactional
  public void freeze(long customerId) {
    db.query("SELECT c.status FROM customer c WHERE c.id = ?", customerId); // READ-SAME
    db.query("SELECT c.id FROM customer c WHERE c.id = ? FOR UPDATE OF c", customerId); // LOCK-SAME
    db.query("UPDATE customer SET status = 'FROZEN' WHERE id = ?", customerId);
  }
}
