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
      + " manual_check_result, refunded_at_utc, refunded_by";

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

  /** 钱包行锁：出金的提交 / 通过 / 拒绝 / 撤回都先锁钱包行（技术方案 5.5 续第 32～35 行）。 */
  public void lockWallet(long customerId, String kind) {
    jdbc.queryForObject("SELECT w.id FROM wallet w WHERE w.customer_id=? AND w.kind=? FOR UPDATE OF w", Long.class, customerId, kind);
  }

  public List<Long> payoutCandidates(int limit) {
    return jdbc.queryForList("SELECT id FROM fund_tx WHERE type='WITHDRAW' AND status IN ('PAYING','PAYOUT_UNKNOWN')"
        + " AND payout_no IS NOT NULL ORDER BY id LIMIT ?", Long.class, limit);
  }

  /** 查询轮次也看没有付款编号的单：TG-1 上线时按单号查回来补付款编号。 */
  public List<Long> queryCandidates(int limit) {
    return jdbc.queryForList("SELECT id FROM fund_tx WHERE type='WITHDRAW' AND status IN ('PAYING','PAYOUT_UNKNOWN')"
        + " ORDER BY id LIMIT ?", Long.class, limit);
  }

  /** 待付款：TopUP 明确没受理，后台任务恢复后重发。 */
  public List<Long> waitPaymentIds(int limit) {
    return jdbc.queryForList("SELECT id FROM fund_tx WHERE type='WITHDRAW' AND status='WAIT_PAYMENT'"
        + " ORDER BY id LIMIT ?", Long.class, limit);
  }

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
        rs.getObject("refunded_at_utc", LocalDateTime.class), rs.getObject("refunded_by", Long.class));
  }

  public record Row(long id, String txNo, long customerId, String status, BigDecimal amount, String chain, String address,
      String payoutNo, Integer payoutAttempt, String txHash, String requestId, LocalDateTime sentAt, LocalDateTime unknownAt,
      LocalDateTime createdAt, String reason, String payoutState, boolean payoutMismatch, String manualCheckResult,
      LocalDateTime refundedAt, Long refundedBy) {}
}
