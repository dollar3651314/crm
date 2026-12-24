package archfixture.gatefirst.good;

import org.springframework.transaction.annotation.Transactional;

/** 规则 19 正例：都不报 */
class GoodFx {
  Db db;
  InnerWork inner;

  void gate() {
    db.query("SELECT g.id FROM review_scope_gate g WHERE g.id = 1 FOR UPDATE OF g");
  }

  /** 先拿闸门（经别的方法），再锁间隙、改行 */
  @Transactional
  public void gateFirst(long ib, long login) {
    gate();
    db.query("SELECT r.id FROM review_scope r WHERE r.ib_id = ? FOR SHARE OF r", ib);
    db.update("UPDATE account_attr_log SET effective_to_mt5_utc = NOW() WHERE login = ? AND effective_to_mt5_utc IS NULL", login);
    db.update("UPDATE review_scope SET status = 'RELEASED' WHERE order_type = 'X' AND order_no = ? AND status = 'ACTIVE'", "n");
  }

  /** 主键等值：只锁一行 */
  @Transactional
  public void pkEq(long id) {
    db.query("SELECT a.id FROM account_attr_log a WHERE a.id = ? FOR UPDATE OF a", id);
    db.update("UPDATE ib_plan_binding SET effective_to_mt5_utc = NOW() WHERE id = ?", id);
    db.update("DELETE FROM review_scope WHERE id = ?", id);
  }

  /** 唯一键全部列等值（uk_chain_quota_version_no：bottom_ib_id + version_no） */
  @Transactional
  public void uniqueEq(long bottom, int v) {
    db.query("SELECT v.id FROM chain_quota_version v WHERE v.bottom_ib_id = ? AND v.version_no = ? FOR UPDATE OF v", bottom, v);
  }

  /** 别的表 */
  @Transactional
  public void otherTable(long customerId) {
    db.query("SELECT p.id FROM provider_callback p WHERE p.customer_id = ? FOR SHARE OF p", customerId);
  }

  /** 事务外：语句结束锁就放 */
  public void outsideTx(long login) {
    db.update("UPDATE account_attr_log SET effective_to_mt5_utc = NOW() WHERE login = ? AND effective_to_mt5_utc IS NULL", login);
  }

  /** REQUIRES_NEW 内层事务里先拿闸门再锁间隙；外层事务里调它（#203 审查 🟡1） */
  @Transactional
  public void innerGated(long ib) {
    inner.work(ib);
  }

  /** INSERT … SELECT：先拿闸门再读；只按主键等值读的不锁间隙 */
  @Transactional
  public void insertSelect(long ib, long id) {
    db.update("INSERT INTO perf_event (kind, ref_id) SELECT 'X', a.id FROM account_attr_log a WHERE a.id = ?", id);
    gate();
    db.update("INSERT INTO perf_event (kind, ref_id) SELECT 'SCOPE', r.id FROM review_scope r WHERE r.ib_id = ?", ib);
  }
}
