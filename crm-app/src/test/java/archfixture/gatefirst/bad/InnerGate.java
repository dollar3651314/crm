package archfixture.gatefirst.bad;

import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 单独一个事务拿闸门（反例用） */
class InnerGate {
  Db db;

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void gate() {
    db.query("SELECT g.id FROM review_scope_gate g WHERE g.id = 1 FOR UPDATE OF g");
  }
}
