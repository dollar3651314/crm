package archfixture.gapinsert.bad;

import org.springframework.transaction.annotation.Transactional;

/** 规则 18 反例：每个方法都是"先加锁读锁了间隙、之后插同一张表" */
class BadFx {
  Db db;
  RepoFx repo;

  /** #194 改之前的入金回调写法：按客户等范围 FOR SHARE 回调记录，之后插回调记录 */
  @Transactional
  public void rangeThenInsert(long customerId, String txid) {
    db.query("SELECT p.fund_tx_id FROM provider_callback p WHERE p.customer_id = ? AND p.txid = ? FOR SHARE OF p", customerId, txid); // LOCK-RANGE
    db.query("INSERT INTO provider_callback (event_id, customer_id, txid) VALUES (?, ?, ?)", "e", customerId, txid); // INSERT-RANGE
  }

  @Transactional
  public void replaceAfter(long customerId) {
    db.query("SELECT p.id FROM provider_callback p WHERE p.customer_id = ? FOR UPDATE OF p", customerId);
    db.query("REPLACE INTO provider_callback (event_id, customer_id) VALUES (?, ?)", "e", customerId);
  }

  @Transactional
  public void upsertAfter(long customerId) {
    db.query("SELECT p.id FROM provider_callback p WHERE p.customer_id = ? FOR UPDATE OF p", customerId);
    db.query("INSERT INTO provider_callback (event_id, customer_id) VALUES (?, ?) ON DUPLICATE KEY UPDATE customer_id = VALUES(customer_id)", "e", customerId);
  }

  @Transactional
  public void insertSelectAfter(long customerId) {
    db.query("SELECT p.id FROM provider_callback p WHERE p.customer_id = ? FOR UPDATE OF p", customerId);
    db.query("INSERT INTO provider_callback (event_id, customer_id) SELECT CONCAT('x', p.event_id), p.customer_id FROM provider_callback p WHERE p.id = ?", 1L);
  }

  /** 主键上的范围读照样锁间隙 */
  @Transactional
  public void pkRange(long id) {
    db.query("SELECT p.id FROM provider_callback p WHERE p.id > ? ORDER BY p.id LIMIT 1 FOR UPDATE OF p", id);
    db.query("INSERT INTO provider_callback (event_id, customer_id) VALUES (?, ?)", "e", 1L);
  }

  /** FORCE INDEX 指定唯一索引本身不豁免：唯一索引上的范围读照样锁间隙 */
  @Transactional
  public void forceUniqueRange(String txNo) {
    db.query("SELECT f.id FROM fund_tx f FORCE INDEX (uk_fund_tx_no) WHERE f.tx_no > ? ORDER BY f.tx_no LIMIT 1 FOR UPDATE OF f", txNo);
    db.query("INSERT INTO fund_tx (tx_no, type, status) VALUES (?, 'DEPOSIT', 'PENDING')", txNo);
  }

  /** 唯一键只等值了一部分列（uk_fund_tx_provider_event 是 provider + provider_event_id） */
  @Transactional
  public void partialUnique(String provider) {
    db.query("SELECT f.id FROM fund_tx f WHERE f.provider = ? FOR UPDATE OF f", provider);
    db.query("INSERT INTO fund_tx (tx_no, type, status, provider) VALUES ('x', 'DEPOSIT', 'PENDING', ?)", provider);
  }

  /** 加锁读、插行都在别的方法里（沿调用链） */
  @Transactional
  public void viaRepo(long customerId) {
    repo.lockByCustomer(customerId);
    repo.insert(customerId);
  }

  /** 循环里每轮"先插后锁"：第二轮的插排在第一轮的加锁读之后 */
  @Transactional
  public void loop(java.util.List<Long> customers) {
    for (long c : customers) {
      db.query("INSERT INTO provider_callback (event_id, customer_id) VALUES (?, ?)", "e", c);
      db.query("SELECT p.id FROM provider_callback p WHERE p.customer_id = ? FOR SHARE OF p", c);
    }
  }
}
