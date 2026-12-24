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

  /** 审查 🟡1：等值的是 JOIN 进来的别的表的主键（c.id），被锁的 p 是范围 */
  @Transactional
  public void joinOtherPk(long c) {
    db.query("SELECT p.id FROM provider_callback p JOIN customer c ON c.id = p.customer_id WHERE c.id = ? FOR UPDATE OF p", c);
    db.query("INSERT INTO provider_callback (event_id, customer_id) VALUES (?, ?)", "e", c);
  }

  /** 审查 🟡2：FORCE INDEX(二级索引) + 主键等值：走整个二级索引，锁全表 */
  @Transactional
  public void forceSecondaryPkEq(long id) {
    db.query("SELECT p.id FROM provider_callback p FORCE INDEX (idx_provider_callback_customer) WHERE p.id = ? FOR UPDATE OF p", id);
    db.query("INSERT INTO provider_callback (event_id, customer_id) VALUES (?, ?)", "e", 1L);
  }

  /** 复审 🟡A：FORCE 和 INDEX 中间夹注释（字符串判断看不出），主键等值 */
  @Transactional
  public void forceCommentPkEq(long id) {
    db.query("SELECT p.id FROM provider_callback p FORCE/**/INDEX (idx_provider_callback_customer) WHERE p.id = ? FOR UPDATE OF p", id);
    db.query("INSERT INTO provider_callback (event_id, customer_id) VALUES (?, ?)", "e", 1L);
  }

  /** 复审 🟡A：USE INDEX(二级) + 主键等值 */
  @Transactional
  public void useIndexPkEq(long id) {
    db.query("SELECT p.id FROM provider_callback p USE INDEX (idx_provider_callback_customer) WHERE p.id = ? FOR UPDATE OF p", id);
    db.query("INSERT INTO provider_callback (event_id, customer_id) VALUES (?, ?)", "e", 1L);
  }

  /** 复审 🟡A：IGNORE INDEX(PRIMARY) + 主键等值 */
  @Transactional
  public void ignorePrimaryPkEq(long id) {
    db.query("SELECT p.id FROM provider_callback p IGNORE INDEX (PRIMARY) WHERE p.id = ? FOR UPDATE OF p", id);
    db.query("INSERT INTO provider_callback (event_id, customer_id) VALUES (?, ?)", "e", 1L);
  }

  /** 审查 🟡3：省略 INTO */
  @Transactional
  public void noInto(long c) {
    db.query("SELECT p.id FROM provider_callback p WHERE p.customer_id = ? FOR UPDATE OF p", c);
    db.query("INSERT provider_callback (event_id, customer_id) VALUES (?, ?)", "e", c);
  }

  /** 审查 🟡3：修饰词 */
  @Transactional
  public void modifiers(long c) {
    db.query("SELECT p.id FROM provider_callback p WHERE p.customer_id = ? FOR UPDATE OF p", c);
    db.query("INSERT LOW_PRIORITY IGNORE INTO provider_callback (event_id, customer_id) VALUES (?, ?)", "e", c);
  }

  /** 审查 🟡3：开头带注释 */
  @Transactional
  public void leadingComment(long c) {
    db.query("SELECT p.id FROM provider_callback p WHERE p.customer_id = ? FOR UPDATE OF p", c);
    db.query("/* 占位 */ INSERT INTO provider_callback (event_id, customer_id) VALUES (?, ?)", "e", c);
  }

  /** 审查 🟡3：REPLACE 带修饰词、省略 INTO */
  @Transactional
  public void replaceDelayed(long c) {
    db.query("SELECT p.id FROM provider_callback p WHERE p.customer_id = ? FOR UPDATE OF p", c);
    db.query("REPLACE DELAYED provider_callback (event_id, customer_id) VALUES (?, ?)", "e", c);
  }
}
