package app.crm.funds.withdraw;

import java.time.LocalDateTime;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * {@code payout_suspend}（V33）：待付款出金的挂起原因。锁名按开工说明第三节写死：
 * {@link #lockActive(long)} 只锁 {@code payout_suspend} 自己的行。
 */
@Repository
public class WithdrawalSuspendRepo {
  public record Row(long id, long fundTxId, String reason) {}

  private final JdbcTemplate jdbc;

  public WithdrawalSuspendRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /** 一张单还挂着的原因行，按 id；调用方已按钱包 → 出金单加锁。 */
  public List<Row> lockActive(long fundTxId) {
    return jdbc.query("SELECT s.id, s.fund_tx_id, s.reason FROM payout_suspend s"
        + " WHERE s.fund_tx_id=? AND s.removed_at_utc IS NULL ORDER BY s.id FOR UPDATE OF s", this::map, fundTxId);
  }

  /** 一个客户某个原因还挂着的行（只锁 payout_suspend，不锁出金单）；Q-D2 / Q-D3 用。 */
  public List<Row> lockActiveByCustomer(long customerId, String reason) {
    return jdbc.query("SELECT s.id, s.fund_tx_id, s.reason FROM payout_suspend s JOIN fund_tx f ON f.id=s.fund_tx_id"
        + " WHERE f.customer_id=? AND s.reason=? AND s.removed_at_utc IS NULL ORDER BY s.fund_tx_id, s.id FOR UPDATE OF s",
        this::map, customerId, reason);
  }

  /** 按主键撤（单表更新，避免多表写；调用方已锁过这些行）。 */
  public int removeByIds(List<Long> ids, LocalDateTime now) {
    if (ids.isEmpty()) return 0;
    String marks = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
    Object[] args = new Object[ids.size() + 1];
    args[0] = now;
    for (int i = 0; i < ids.size(); i++) args[i + 1] = ids.get(i);
    return jdbc.update("UPDATE payout_suspend SET removed_at_utc=? WHERE id IN (" + marks + ") AND removed_at_utc IS NULL", args);
  }

  /** 撤某客户某原因的全部行：先锁这些行，再按主键单表更新。 */
  public int removeByCustomerReason(long customerId, String reason, LocalDateTime now) {
    List<Long> ids = lockActiveByCustomer(customerId, reason).stream().map(Row::id).toList();
    return removeByIds(ids, now);
  }

  /** 回调冲正：只对一张待付款单补 REVERSAL；调用方已锁钱包 / 审批单，这里只锁这张单的挂起原因。 */
  public boolean addReversalIfAbsent(long fundTxId, LocalDateTime now) {
    List<Row> active = lockActive(fundTxId);
    if (active.stream().anyMatch(r -> "REVERSAL".equals(r.reason()))) return false;
    jdbc.update("INSERT INTO payout_suspend (fund_tx_id, reason, added_at_utc) VALUES (?, 'REVERSAL', ?)", fundTxId, now);
    return true;
  }

  /** 加一个原因；同一张单同一原因已经挂着返回 false。调用方必须已经锁过这张单的 active 行。 */
  public boolean add(long fundTxId, String reason, LocalDateTime now, List<Row> active) {
    if (active.stream().anyMatch(r -> reason.equals(r.reason()))) return false;
    jdbc.update("INSERT INTO payout_suspend (fund_tx_id, reason, added_at_utc) VALUES (?,?,?)", fundTxId, reason, now);
    return true;
  }

  /** 撤一个原因；没挂着返回 false。调用方已经锁过 active 行。 */
  public boolean remove(long fundTxId, String reason, LocalDateTime now) {
    return jdbc.update("UPDATE payout_suspend SET removed_at_utc=? WHERE fund_tx_id=? AND reason=? AND removed_at_utc IS NULL",
        now, fundTxId, reason) == 1;
  }

  /** 这张单全部原因一起撤（客户撤回）；返回撤了几行。 */
  public int removeAll(long fundTxId, LocalDateTime now) {
    return jdbc.update("UPDATE payout_suspend SET removed_at_utc=? WHERE fund_tx_id=? AND removed_at_utc IS NULL", now, fundTxId);
  }

  public List<String> activeReasons(long fundTxId) {
    return jdbc.queryForList("SELECT reason FROM payout_suspend WHERE fund_tx_id=? AND removed_at_utc IS NULL ORDER BY id",
        String.class, fundTxId);
  }

  public long activeCount(long fundTxId) {
    Long n = jdbc.queryForObject("SELECT COUNT(*) FROM payout_suspend WHERE fund_tx_id=? AND removed_at_utc IS NULL",
        Long.class, fundTxId);
    return n == null ? 0 : n;
  }

  private Row map(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
    return new Row(rs.getLong(1), rs.getLong(2), rs.getString(3));
  }
}
