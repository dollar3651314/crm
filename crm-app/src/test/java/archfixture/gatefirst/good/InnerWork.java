package archfixture.gatefirst.good;

import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** REQUIRES_NEW 的内层事务自己先拿闸门、再锁间隙：算拿了（正例用） */
class InnerWork {
  Db db;

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void work(long ib) {
    db.query("SELECT `g`.`id` FROM `review_scope_gate` `g` WHERE `g`.`id` = 1 FOR UPDATE");
    db.query("SELECT r.id FROM review_scope r WHERE r.ib_id = ? FOR UPDATE OF r", ib);
  }
}
