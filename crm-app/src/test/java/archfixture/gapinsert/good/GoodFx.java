package archfixture.gapinsert.good;

import org.springframework.transaction.annotation.Transactional;

/** 规则 18 正例：都不报 */
class GoodFx {
  Db db;

  /** #194 改好的写法：先插占位行、再加锁读、最后按主键改 */
  @Transactional
  public void insertFirst(long customerId, String txid) {
    db.query("INSERT INTO provider_callback (event_id, customer_id, txid, handle_result) VALUES (?, ?, ?, 'PENDING')", "e", customerId, txid);
    db.query("SELECT p.fund_tx_id FROM provider_callback p WHERE p.customer_id = ? AND p.txid = ? FOR SHARE OF p", customerId, txid);
    db.query("UPDATE provider_callback SET handle_result = 'ACCEPTED' WHERE id = ?", 1L);
  }

  /** 主键等值：只锁一行 */
  @Transactional
  public void pkEq(long id) {
    db.query("SELECT p.id FROM provider_callback p WHERE p.id = ? FOR UPDATE OF p", id);
    db.query("INSERT INTO provider_callback (event_id, customer_id) VALUES (?, ?)", "e", 1L);
  }

  /** 联合主键全部列等值（deposit_address 主键 customer_id + chain） */
  @Transactional
  public void compositePkEq(long customerId) {
    db.query("SELECT d.address FROM deposit_address d WHERE d.customer_id = ? AND d.chain = 'TRC20' FOR UPDATE OF d", customerId);
    db.query("INSERT INTO deposit_address (customer_id, chain, address) VALUES (?, 'ERC20', ?)", customerId, "a");
  }

  /** 唯一键全部列等值（uk_fund_tx_provider_event） */
  @Transactional
  public void uniqueEq(String provider, String eventId) {
    db.query("SELECT f.id FROM fund_tx f WHERE f.provider = ? AND f.provider_event_id = ? FOR UPDATE OF f", provider, eventId);
    db.query("INSERT INTO fund_tx (tx_no, type, status, provider, provider_event_id) VALUES ('x', 'DEPOSIT', 'PENDING', ?, ?)", provider, eventId);
  }

  /** 锁的表和插的表不同 */
  @Transactional
  public void otherTable(long customerId) {
    db.query("SELECT p.id FROM provider_callback p WHERE p.customer_id = ? FOR SHARE OF p", customerId);
    db.query("INSERT INTO audit_log (action) VALUES (?)", "x");
  }

  /** 事务外：语句结束锁就放 */
  public void outsideTx(long customerId) {
    db.query("SELECT p.id FROM provider_callback p WHERE p.customer_id = ? FOR SHARE OF p", customerId);
    db.query("INSERT INTO provider_callback (event_id, customer_id) VALUES (?, ?)", "e", customerId);
  }
}
