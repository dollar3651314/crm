package archfixture.plainread.first.lambda;

import java.util.List;
import org.springframework.transaction.annotation.Transactional;

/** 反例：普通读在 lambda 里（交给库方法 forEach），之后才锁客户行 */
class LambdaFx {
  Db db;

  @Transactional
  public void lift(List<Long> diffIds, long customerId) {
    diffIds.forEach(id -> db.query("SELECT d.status FROM recon_diff d WHERE d.id = ?", id)); // READ-LAMBDA
    db.query("SELECT c.id FROM customer c WHERE c.id = ? FOR UPDATE OF c", customerId); // LOCK-LAMBDA
  }
}
