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
    return jdbc.query(ACTIVE_BY_CUSTOMER_SQL, this::map, customerId, reason);
  }

  /**
   * 先按客户找出金单（idx_fund_tx_customer，按出金单号升序）、再逐单按 idx_payout_suspend_active 锁挂起行：表上有两个能用的二级索引，
   * 不指定时优化器随统计信息换索引、还会改成从挂起表整个索引扫起（锁到别的客户的行），和按出金单锁挂起行（lockActive）走不同的索引就会死锁
   * （crm-lock-index-check#1，同 #223；STRAIGHT_JOIN 固定连接顺序，scripts/check-lock-index.mjs 检查 FORCE INDEX）
   */
  static final String ACTIVE_BY_CUSTOMER_SQL = "SELECT s.id, s.fund_tx_id, s.reason FROM fund_tx f FORCE INDEX (idx_fund_tx_customer)"
      + " STRAIGHT_JOIN payout_suspend s FORCE INDEX (idx_payout_suspend_active) ON s.fund_tx_id=f.id"
      + " WHERE f.customer_id=? AND s.reason=? AND s.removed_at_utc IS NULL ORDER BY s.fund_tx_id, s.id FOR UPDATE OF s";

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

  /** 要加的一条原因：哪张单、什么原因 */
  public record Want(long fundTxId, String reason) {}

  /**
   * 先插、再加锁读、重了删自己（crm-gap-insert-legacy#1 存量 #4 / #7，照 {@code ApprovalCenter.addSuspendLocked}）：
   * 以前"加锁读这张单的原因（空 → 锁到下一张单之前的间隙）→ 插"，两张相邻、都还没原因的单同时加，各拿同一段间隙锁再插 → 插入意向锁互等 → 1213
   * （SQL 两会话实测 12/20）。现在先把要加的原因全插进去（插入意向锁只和别人的间隙锁冲突，本事务这时还没拿任何间隙锁），
   * 再逐张加锁读：同一原因已经挂着（别的行）就删掉刚插的。
   *
   * <p>{@code skipIfAnyActive}：这张单已经挂着任何原因（不只同一原因）就不加（重发 / 恢复后再发的"已挂着就跳过"）。
   * 调用方已锁钱包 → 出金单；返回真的加上的（按传入顺序）。
   */
  public List<Want> addAll(List<Want> wants, LocalDateTime now, boolean skipIfAnyActive) {
    List<Long> mine = new java.util.ArrayList<>(wants.size());
    for (Want w : wants) mine.add(insert(w.fundTxId(), w.reason(), now));
    java.util.Map<Long, List<Row>> active = new java.util.HashMap<>();
    for (Want w : wants) active.computeIfAbsent(w.fundTxId(), this::lockActive);
    List<Want> added = new java.util.ArrayList<>();
    java.util.Set<Long> inserted = new java.util.HashSet<>(mine);
    java.util.Set<String> seen = new java.util.HashSet<>();
    for (int i = 0; i < wants.size(); i++) {
      Want w = wants.get(i);
      long id = mine.get(i);
      boolean dup = !seen.add(w.fundTxId() + ":" + w.reason()) || active.get(w.fundTxId()).stream()
          .anyMatch(r -> !inserted.contains(r.id()) && (skipIfAnyActive || w.reason().equals(r.reason())));
      if (dup) jdbc.update("DELETE FROM payout_suspend WHERE id=?", id);
      else added.add(w);
    }
    return added;
  }

  private long insert(long fundTxId, String reason, LocalDateTime now) {
    org.springframework.jdbc.support.KeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
    jdbc.update(con -> {
      java.sql.PreparedStatement ps = con.prepareStatement("INSERT INTO payout_suspend (fund_tx_id, reason, added_at_utc) VALUES (?,?,?)",
          java.sql.Statement.RETURN_GENERATED_KEYS);
      ps.setLong(1, fundTxId);
      ps.setString(2, reason);
      ps.setObject(3, now);
      return ps;
    }, keys);
    return keys.getKey().longValue();
  }

  /** 撤一个原因；没挂着返回 false。调用方已经锁过 active 行。 */
  public boolean remove(long fundTxId, String reason, LocalDateTime now) {
    // 和锁 active 行的路径走同一个索引（crm-a-batch#3#3：scripts/check-lock-index.mjs 也查 UPDATE）
    return jdbc.update("UPDATE payout_suspend FORCE INDEX (idx_payout_suspend_active) SET removed_at_utc=? WHERE fund_tx_id=? AND reason=? AND removed_at_utc IS NULL",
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
