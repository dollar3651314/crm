package archfixture.gapinsert.bypass;

import org.springframework.transaction.annotation.Transactional;

/** 规则 18 绕过用例：SQL 写法换花样也要报 */
class BypassFx {
  static final String T = "provider_callback";
  static final String LOCK = "SELECT p.id FROM " + T + " p WHERE p.customer_id = ? FOR SHARE OF p";
  static final String INSERT = "INSERT INTO " + T + " (event_id, customer_id) VALUES (?, ?)";
  Db db;

  /** 常量、拼接 */
  @Transactional
  public void constants(long c) {
    db.query(LOCK, c);
    db.query(INSERT, "e", c);
  }

  /** 小写、反引号、带库名、INSERT IGNORE、换行 */
  @Transactional
  public void spelling(long c) {
    db.query("select p.id from `provider_callback` p where p.customer_id = ? for update of p", c);
    db.query("insert ignore into crm.`provider_callback`\n (event_id, customer_id) values (?, ?)", "e", c);
  }

  /** 主键列等值但用 OR 连了别的条件：不是"全部列等值"（OR 不算顶层 AND） */
  @Transactional
  public void orEq(long id, long c) {
    db.query("SELECT p.id FROM provider_callback p WHERE p.id = ? OR p.customer_id = ? FOR UPDATE OF p", id, c);
    db.query("INSERT INTO provider_callback (event_id, customer_id) VALUES (?, ?)", "e", c);
  }

  /** 主键列和别的列比（不是占位符 / 字面量）：不算等值 */
  @Transactional
  public void eqColumn(long c) {
    db.query("SELECT p.id FROM provider_callback p WHERE p.id = p.fund_tx_id AND p.customer_id = ? FOR UPDATE OF p", c);
    db.query("INSERT INTO provider_callback (event_id, customer_id) VALUES (?, ?)", "e", c);
  }

  /** IN 列表：不算等值（宁可多报） */
  @Transactional
  public void inList(long a, long b) {
    db.query("SELECT p.id FROM provider_callback p WHERE p.id IN (?, ?) FOR UPDATE OF p", a, b);
    db.query("INSERT INTO provider_callback (event_id, customer_id) VALUES (?, ?)", "e", a);
  }
}
