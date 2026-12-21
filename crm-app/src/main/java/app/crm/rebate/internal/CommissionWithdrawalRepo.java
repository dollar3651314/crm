package app.crm.rebate.internal;

import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxRows;
import app.crm.funds.api.WalletOps;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 提佣单（第 5 批 B5-4）的读和锁。提佣单就是 {@code fund_tx} 里类型 {@code COMMISSION_WITHDRAW} 的那些行（建单、改状态经 funds 的 {@code FundTxService}，
 * 本类不写 fund_tx，TableOwnershipTest）。
 *
 * <p>锁：提佣单只经 {@link #lockForUpdate(long)} 锁（名字写死在任务书 -4 B5-4，登记在 {@code LockOrder.SITES} 的「提佣单」层：钱包 → 出金单 → 提佣单 → 日结单）；
 * 通过 / 驳回 / 撤回都先 {@link #lockWallets(long)} 按钱包 id 从小到大锁这位 IB 的佣金钱包和主钱包，再锁提佣单（技术方案 6.11"一个事务里按钱包 id 从小到大锁两行"）。
 */
@Repository
public class CommissionWithdrawalRepo {
  static final String TYPE = "COMMISSION_WITHDRAW";
  private static final String COLS = "id, tx_no, customer_id, status, amount, request_id, created_at, updated_at, reason";

  private final JdbcTemplate jdbc;

  public CommissionWithdrawalRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /** 一张提佣单（只读快照） */
  public record Row(long id, String txNo, long customerId, String status, BigDecimal amount, String requestId, LocalDateTime createdAt,
      LocalDateTime updatedAt, String reason) {}

  /** 只读；不是提佣单返回 null */
  public Row byId(long id) {
    List<Row> rows = jdbc.query("SELECT " + COLS + " FROM fund_tx WHERE id = ? AND type = '" + TYPE + "'", CommissionWithdrawalRepo::map, id);
    return rows.isEmpty() ? null : rows.get(0);
  }

  public Row byRequest(long customerId, String requestId) {
    List<Row> rows = jdbc.query("SELECT " + COLS + " FROM fund_tx WHERE type = '" + TYPE + "' AND submitter_kind = 'CUSTOMER' AND submitter_id = ? AND request_id = ?",
        CommissionWithdrawalRepo::map, customerId, requestId);
    return rows.isEmpty() ? null : rows.get(0);
  }

  /** 这位 IB 的提佣记录（新的在前） */
  public List<Row> history(long customerId, int limit) {
    return jdbc.query("SELECT " + COLS + " FROM fund_tx WHERE type = '" + TYPE + "' AND customer_id = ? ORDER BY id DESC LIMIT ?", CommissionWithdrawalRepo::map,
        customerId, limit);
  }

  /** 上一张完成的提佣单的完成时刻（UTC）；没有返回 null。"重算一遍"的范围从这一刻起（技术方案 6.10、F6） */
  public LocalDateTime lastDoneAt(long customerId) {
    return jdbc.queryForObject("SELECT MAX(updated_at) FROM fund_tx WHERE type = '" + TYPE + "' AND customer_id = ? AND status = 'DONE'", LocalDateTime.class,
        customerId);
  }

  /** 提佣单行锁。名字写死在 LockOrder.SITES「提佣单」；必须在事务里、并且先 {@link #lockWallets} 锁过这位 IB 的钱包之后调用 */
  public FundTx lockForUpdate(long id) {
    List<FundTx> rows = jdbc.query("SELECT " + FundTxRows.COLS + " FROM fund_tx f WHERE f.id = ? AND f.type = '" + TYPE + "' FOR UPDATE OF f", FundTxRows::map, id);
    return rows.isEmpty() ? null : rows.get(0);
  }

  /**
   * 按钱包 id 从小到大锁这位客户的佣金钱包和主钱包（技术方案 6.11），返回锁住那一刻的值（kind → 值）。之后 WalletOps 再锁的是本事务已锁着的同一行（RELOCK）。
   */
  public Map<String, WalletOps.State> lockWallets(long customerId) {
    Map<String, WalletOps.State> out = new LinkedHashMap<>();
    jdbc.query("SELECT w.kind, w.balance, w.frozen, w.debt FROM wallet w WHERE w.customer_id = ? AND w.kind IN ('COMMISSION', 'MAIN') ORDER BY w.id FOR UPDATE OF w",
        rs -> {
          out.put(rs.getString("kind"), new WalletOps.State(rs.getBigDecimal("balance"), rs.getBigDecimal("frozen"), rs.getBigDecimal("debt"),
              BigDecimal.ZERO, BigDecimal.ZERO));
        }, customerId);
    return out;
  }

  private static Row map(ResultSet rs, int i) throws SQLException {
    return new Row(rs.getLong("id"), rs.getString("tx_no"), rs.getLong("customer_id"), rs.getString("status"), rs.getBigDecimal("amount"),
        rs.getString("request_id"), rs.getObject("created_at", LocalDateTime.class), rs.getObject("updated_at", LocalDateTime.class), rs.getString("reason"));
  }
}
