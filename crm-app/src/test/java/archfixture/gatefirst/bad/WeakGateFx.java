package archfixture.gatefirst.bad;

import org.springframework.transaction.annotation.Transactional;

/** 规则 19 反例（#203 审查 🟡1 的写法）：看着像拿了闸门、其实没排上队，都报 */
class WeakGateFx {
  Db db;
  InnerGate inner;

  /** X1：闸门行 FOR SHARE——共享锁两边都拿得到，不排队 */
  @Transactional
  public void sharedGate(long ib) {
    db.query("SELECT g.id FROM review_scope_gate g WHERE g.id = 1 FOR SHARE OF g");
    db.query("SELECT r.id FROM review_scope r WHERE r.ib_id = ? FOR UPDATE OF r", ib);
  }

  /** X4：锁不存在的 id（V62 只种了 id = 1）——锁的是间隙，不是闸门行 */
  @Transactional
  public void missingGate(long login) {
    db.query("SELECT g.id FROM review_scope_gate g WHERE g.id = 2 FOR UPDATE OF g");
    db.update("UPDATE account_attr_log SET effective_to_mt5_utc = NOW() WHERE login = ? AND effective_to_mt5_utc IS NULL", login);
  }

  /** 另加：占位符，看不出锁的是不是 id = 1 */
  @Transactional
  public void paramGate(long id, long ib) {
    db.query("SELECT g.id FROM review_scope_gate g WHERE g.id = ? FOR UPDATE OF g", id);
    db.query("SELECT b.id FROM ib_plan_binding b WHERE b.ib_id = ? FOR UPDATE OF b", ib);
  }

  /** 另加：SKIP LOCKED：被占着时直接跳过，没锁上 */
  @Transactional
  public void skipGate(long ib) {
    db.query("SELECT g.id FROM review_scope_gate g WHERE g.id = 1 FOR UPDATE SKIP LOCKED");
    db.update("UPDATE review_scope SET status = 'RELEASED' WHERE ib_id = ?", ib);
  }

  /** X2：闸门在 REQUIRES_NEW 的内层事务里拿，内层提交就放了，回到外层再改归属段 */
  @Transactional
  public void innerGate(long login) {
    inner.gate();
    db.update("UPDATE account_attr_log SET effective_to_mt5_utc = NOW() WHERE login = ? AND effective_to_mt5_utc IS NULL", login);
  }

  /** X5：INSERT … SELECT 读归属段（可重复读下对读到的源表行加共享 next-key 锁） */
  @Transactional
  public void insertSelect(long login) {
    db.update("INSERT INTO perf_event (kind, ref_id) SELECT 'ATTR', a.id FROM account_attr_log a WHERE a.login = ?", login);
  }
}
