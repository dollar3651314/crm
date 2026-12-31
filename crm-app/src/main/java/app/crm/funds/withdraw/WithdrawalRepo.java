package app.crm.funds.withdraw;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 出金单的读写。锁方法名按第 4 批任务书写死：{@link #lockForUpdate(long)} 登记在
 * {@code LockOrder.SITES} 的「出金单」层（钱包行 → 出金单 → 审批单 → 挂起原因行）。
 */
@Repository
public class WithdrawalRepo {
  private static final String COLS = "id, tx_no, customer_id, status, amount, to_chain, to_address, payout_no, payout_attempt,"
      + " paid_raw, request_id, sent_at_utc, unknown_at_utc, created_at, reason, payout_state, payout_mismatch,"
      + " manual_check_result, refunded_at_utc, refunded_by, restore_check";

  private final JdbcTemplate jdbc;

  public WithdrawalRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /** 只读出金单；不是 WITHDRAW 返回 null */
  public Row byId(long id) {
    List<Row> rows = jdbc.query("SELECT " + COLS + " FROM fund_tx WHERE id=? AND type='WITHDRAW'", this::map, id);
    return rows.isEmpty() ? null : rows.get(0);
  }

  public Row byRequest(long customerId, String requestId) {
    List<Row> rows = jdbc.query("SELECT " + COLS + " FROM fund_tx WHERE type='WITHDRAW' AND submitter_kind='CUSTOMER'"
        + " AND submitter_id=? AND request_id=?", this::map, customerId, requestId);
    return rows.isEmpty() ? null : rows.get(0);
  }

  public Row byPayoutNo(String payoutNo) {
    List<Row> rows = jdbc.query("SELECT " + COLS + " FROM fund_tx WHERE type='WITHDRAW' AND payout_no=?", this::map, payoutNo);
    return rows.isEmpty() ? null : rows.get(0);
  }

  /** 出金单行锁。名字写死在 LockOrder.SITES；必须在事务里、并且先锁过同一客户的钱包行之后调用。 */
  public Row lockForUpdate(long id) {
    List<Row> rows = jdbc.query("SELECT " + COLS + " FROM fund_tx f WHERE f.id=? AND f.type='WITHDRAW' FOR UPDATE OF f", this::map, id);
    return rows.isEmpty() ? null : rows.get(0);
  }

  /** 钱包行锁：出金的提交 / 通过 / 拒绝 / 撤回都先锁钱包行（技术方案 5.5 续第 32～35 行）。返回锁住的那一刻的钱包快照。 */
  public app.crm.funds.api.WalletOps.State lockWallet(long customerId, String kind) {
    return jdbc.queryForObject("SELECT w.balance, w.frozen, w.debt FROM wallet w WHERE w.customer_id=? AND w.kind=?"
        + " FOR UPDATE OF w", (rs, i) -> new app.crm.funds.api.WalletOps.State(rs.getBigDecimal("balance"),
        rs.getBigDecimal("frozen"), rs.getBigDecimal("debt"), java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO),
        customerId, kind);
  }

  /** 审批通过时复核补单限制：只锁流水行（FOR SHARE），不新增钱包 / 资金单锁点。 */
  public java.math.BigDecimal lockMakeupCredits(long customerId, java.time.LocalDateTime now) {
    // 限制小时数在 SQL 里从 sys_param 取，不在 lockSubject 里普通读配置表；now 由调用方时钟传入，测试可控制。
    java.util.List<java.math.BigDecimal> rows = jdbc.query("SELECT l.delta FROM wallet_ledger l"
        + " JOIN fund_tx f ON f.id=l.fund_tx_id JOIN wallet w ON w.id=l.wallet_id"
        + " WHERE w.customer_id=? AND w.kind='MAIN' AND l.kind='CREDIT' AND f.makeup=1"
        + " AND l.at_utc > TIMESTAMPADD(HOUR, -COALESCE(NULLIF(CAST((SELECT param_value FROM sys_param"
        + " WHERE param_key='withdraw.makeup-hold-hours') AS SIGNED), 0), 24), ?)"
        + " FOR SHARE OF l", (rs, i) -> rs.getBigDecimal("delta"), customerId, now);
    java.math.BigDecimal sum = java.math.BigDecimal.ZERO;
    for (java.math.BigDecimal v : rows) sum = sum.add(v);
    return sum;
  }

  /** 查询轮次也看没有付款编号的单：TG-1 上线时按单号查回来补付款编号。 */
  public List<Long> queryCandidates(int limit) {
    return jdbc.queryForList("SELECT id FROM fund_tx WHERE type='WITHDRAW' AND status IN ('PAYING','PAYOUT_UNKNOWN')"
        + " ORDER BY id LIMIT ?", Long.class, limit);
  }

  /**
   * 补发（crm-async-dispatch#1）：付款中、没有付款编号、发送抢占为空或超过 2 分钟、最后改动也早于 {@code before} 的出金单。
   * 标了"恢复核对"的（等 B7-4 确认后按顺序发）、挂起中的不捡，同 {@link #waitPaymentIds}。
   */
  public List<Long> undispatchedIds(java.time.LocalDateTime before, java.time.LocalDateTime notBefore, int limit) {
    // crm-async-dispatch#2（🔴1）：进付款中在 notBefore 之后（不到 23 小时）才补发；更早的由 expiredUndispatchedIds 转人工
    // crm-async-dispatch#3（🟡4）：进付款中的时刻认 paying_since_utc（V75），不认谁都会改的 updated_at；为空的不补（转人工）
    return jdbc.queryForList("SELECT f.id FROM fund_tx f WHERE f.type='WITHDRAW' AND f.status='PAYING' AND f.payout_no IS NULL"
        + " AND f.restore_check<>'PENDING_CHECK' AND (f.dispatch_at_utc IS NULL OR f.dispatch_at_utc < ?) AND f.paying_since_utc < ? AND f.paying_since_utc > ?"
        + " AND NOT EXISTS (SELECT 1 FROM payout_suspend s WHERE s.fund_tx_id=f.id AND s.removed_at_utc IS NULL)"
        + " ORDER BY f.id LIMIT ?", Long.class, before, before, notBefore, limit);
  }

  /**
   * crm-async-dispatch#2（🔴1）：付款中、没有付款编号、进付款中已超过 23 小时（paying_since_utc 不晚于 notAfter，为空也算）、没人在发的出金（不补发，转人工）。
   * crm-async-dispatch#3（#276 复审 🟡3）：挂起中的也不转，和补发扫描一个口径——挂起中的单本来就不发，等解除挂起再按当时情况处理。
   */
  public List<Long> expiredUndispatchedIds(java.time.LocalDateTime staleBefore, java.time.LocalDateTime notAfter, int limit) {
    return jdbc.queryForList("SELECT f.id FROM fund_tx f WHERE f.type='WITHDRAW' AND f.status='PAYING' AND f.payout_no IS NULL"
        + " AND f.restore_check<>'PENDING_CHECK' AND (f.dispatch_at_utc IS NULL OR f.dispatch_at_utc < ?)"
        + " AND (f.paying_since_utc IS NULL OR f.paying_since_utc <= ?)"
        + " AND NOT EXISTS (SELECT 1 FROM payout_suspend s WHERE s.fund_tx_id=f.id AND s.removed_at_utc IS NULL)"
        + " ORDER BY f.id LIMIT ?", Long.class, staleBefore, notAfter, limit);
  }

  /** 待付款：TopUP 明确没受理，后台任务恢复后重发；挂起中的不发（B4-6）。 */
  public List<Long> waitPaymentIds(int limit) {
    // B7-3：恢复核对标了再发的单（restore_check 还是 PENDING_CHECK）不在自动重发里，等 B7-4 确认后按顺序发
    return jdbc.queryForList("SELECT f.id FROM fund_tx f WHERE f.type='WITHDRAW' AND f.status='WAIT_PAYMENT' AND f.restore_check<>'PENDING_CHECK'"
        + " AND NOT EXISTS (SELECT 1 FROM payout_suspend s WHERE s.fund_tx_id=f.id AND s.removed_at_utc IS NULL)"
        + " ORDER BY f.id LIMIT ?", Long.class, limit);
  }

  /**
   * 这个客户所有待审批 / 待付款的出金单，按单号加锁（B4-6：风控、冲正按客户挂起）。
   * 指定走 idx_fund_tx_customer_type_status（V63，#177 方向 B 的 B-0）：只锁这几张单；走客户号索引会把这位客户的全部资金单都锁上，
   * 小表上优化器会为了省排序选客户号索引，所以锁的范围不能交给统计信息（OpenWithdrawalLockScopeDbTest）
   */
  public List<Row> lockOpenByCustomer(long customerId) {
    return jdbc.query(LOCK_OPEN_SQL, this::map, customerId);
  }

  /** {@link #lockOpenByCustomer} 那一句（编译期常量；OpenWithdrawalLockScopeDbTest 直接 EXPLAIN 它，不在测试里抄一份） */
  static final String LOCK_OPEN_SQL = "SELECT " + COLS + " FROM fund_tx f FORCE INDEX (idx_fund_tx_customer_type_status) WHERE f.customer_id=? AND f.type='WITHDRAW'"
      + " AND f.status IN ('PENDING','WAIT_PAYMENT') ORDER BY f.id FOR UPDATE OF f";

  public List<Row> history(long customerId, int limit) {
    return jdbc.query("SELECT " + COLS + " FROM fund_tx WHERE type='WITHDRAW' AND submitter_kind='CUSTOMER'"
        + " AND submitter_id=? ORDER BY id DESC LIMIT ?", this::map, customerId, limit);
  }

  public List<Row> adminList(String where, List<Object> args, int limit) {
    return jdbc.query("SELECT f.* FROM fund_tx f JOIN customer c ON c.id=f.customer_id WHERE f.type='WITHDRAW'"
        + " AND " + where + " ORDER BY f.created_at DESC, f.id DESC LIMIT ?", this::map, append(args, limit));
  }

  private static Object[] append(List<Object> args, Object last) {
    Object[] out = new Object[args.size() + 1];
    for (int i = 0; i < args.size(); i++) out[i] = args.get(i);
    out[args.size()] = last;
    return out;
  }

  private Row map(ResultSet rs, int i) throws SQLException {
    return new Row(rs.getLong("id"), rs.getString("tx_no"), rs.getLong("customer_id"), rs.getString("status"),
        rs.getBigDecimal("amount"), rs.getString("to_chain"), rs.getString("to_address"), rs.getString("payout_no"),
        rs.getObject("payout_attempt", Integer.class), rs.getString("paid_raw"), rs.getString("request_id"),
        rs.getObject("sent_at_utc", LocalDateTime.class), rs.getObject("unknown_at_utc", LocalDateTime.class),
        rs.getObject("created_at", LocalDateTime.class), rs.getString("reason"), rs.getString("payout_state"),
        rs.getBoolean("payout_mismatch"), rs.getString("manual_check_result"),
        rs.getObject("refunded_at_utc", LocalDateTime.class), rs.getObject("refunded_by", Long.class),
        "PENDING_CHECK".equals(rs.getString("restore_check")));
  }

  public record Row(long id, String txNo, long customerId, String status, BigDecimal amount, String chain, String address,
      String payoutNo, Integer payoutAttempt, String txHash, String requestId, LocalDateTime sentAt, LocalDateTime unknownAt,
      LocalDateTime createdAt, String reason, String payoutState, boolean payoutMismatch, String manualCheckResult,
      LocalDateTime refundedAt, Long refundedBy, boolean restoreCheck) {}
}
