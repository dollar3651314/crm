package archfixture.gatefirst.bypass;

import org.springframework.transaction.annotation.Transactional;

/** 规则 19 绕过：换写法照样要报 */
class BypassFx {
  Db db;
  static final String T = "account_attr_log";
  static final String UPD = "UPDATE " + T + " SET effective_to_mt5_utc = NOW() WHERE login = ?";

  /** 常量拼接 */
  @Transactional
  public void constants(long login) {
    db.update(UPD, login);
  }

  /** 小写、反引号、库名 */
  @Transactional
  public void lowerQuoted(long ib) {
    db.update("update `crm`.`review_scope` set status = 'RELEASED' where ib_id = ?", ib);
  }

  /** 主键等值但 OR 别的条件 */
  @Transactional
  public void pkOr(long id, long login) {
    db.update("UPDATE account_attr_log SET effective_to_mt5_utc = NOW() WHERE id = ? OR login = ?", id, login);
  }

  /** 主键 IN 列表 */
  @Transactional
  public void pkIn(long a, long b) {
    db.update("UPDATE ib_plan_binding SET effective_to_mt5_utc = NOW() WHERE id IN (?, ?)", a, b);
  }

  /** 多表 UPDATE（按主键 JOIN 也算锁间隙） */
  @Transactional
  public void joinUpdate(long id) {
    db.update("UPDATE review_scope r JOIN review_scope_gate g ON g.id = 1 SET r.status = 'RELEASED' WHERE r.id = ?", id);
  }

  /** 主键等值但带索引提示 */
  @Transactional
  public void hinted(long id) {
    db.query("SELECT a.id FROM account_attr_log a FORCE INDEX (idx_account_attr_log_login) WHERE a.id = ? FOR UPDATE OF a", id);
  }

  /** REPLACE（撞上已有行时删旧插新） */
  @Transactional
  public void replace(long login) {
    db.update("REPLACE INTO account_attr_log (id, login) VALUES (?, ?)", 1L, login);
  }
}
