package archfixture.plainread.first.indirect;

import org.springframework.transaction.annotation.Transactional;

/** 反例：普通读、加锁读都在别的 repo 方法里（经调用链间接读），服务方法本身没有 SQL */
class IndirectFx {
  DiffRepoFx diffs;
  CustomerRepoFx customers;

  @Transactional
  public void lift(long customerId) {
    if (diffs.openCount(customerId) == 0) {
      customers.lockForUpdate(customerId);
    }
  }
}

class DiffRepoFx {
  Db db;

  long openCount(long customerId) {
    Long n = db.count("SELECT COUNT(*) FROM recon_diff WHERE customer_id=? AND status<>'DONE'", customerId); // READ-INDIRECT
    return n == null ? 0 : n;
  }
}

class CustomerRepoFx {
  Db db;

  void lockForUpdate(long customerId) {
    db.query("SELECT c.id FROM customer c WHERE c.id = ? FOR UPDATE OF c", customerId); // LOCK-INDIRECT
  }
}
