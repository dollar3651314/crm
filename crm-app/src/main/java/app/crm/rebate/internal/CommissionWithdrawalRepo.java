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
   * 这位 IB 待审（PENDING）的提佣单，按单号从小到大加锁，返回单号（rule15-fix #9：以前普通读，会在锁审批单、挂起原因之前定下快照）。
   * 登记在 LockOrder.SITES「提佣单」；锁过钱包的事务里要在锁日结单之前调（钱包 → 提佣单 → 日结单 → 审批单）。
   */
  public List<Long> lockPendingByCustomer(long customerId) {
    return jdbc.queryForList(PENDING_SQL, Long.class, customerId);
  }

  /** 这位 IB 待审的提佣单：钉死 idx_fund_tx_customer_type_status（crm-lock-index-check#1：表上有两个以上能用的二级索引，不指定时优化器随统计信息换索引，并发的两个事务锁的顺序不同会死锁，同 #223；scripts/check-lock-index.mjs 检查） */
  static final String PENDING_SQL = "SELECT f.id FROM fund_tx f FORCE INDEX (idx_fund_tx_customer_type_status) WHERE f.customer_id = ? AND f.type = '" + TYPE
      + "' AND f.status = 'PENDING' ORDER BY f.id FOR UPDATE OF f";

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

  // ------------------------------------------------------------------ 核对指纹（#96 审查 🔴）

  private static final String PRINT = "SELECT COUNT(*), COALESCE(MAX(s.id), 0), COALESCE(SUM(s.item_count), 0), COALESCE(SUM(s.amount), 0) FROM settlement s"
      + " WHERE s.ib_id = ? AND s.status = 'CREDITED' AND COALESCE(s.credited_at_utc, s.settled_at_utc) > ?";
  /** since 为空（第一次提佣）时的下界：比任何入账时刻都早 */
  private static final LocalDateTime EPOCH = LocalDateTime.of(1970, 1, 1, 0, 0);

  /**
   * 核对范围的指纹（事务外、普通读；审批页打开核对时用，要在读明细之前取）：范围里已入账日结单的张数、最大 id、明细条数合计、金额合计。
   * 核对之后又入账了日结单，指纹就变。每个 IB 每天一张日结单，读的行数是天数级，便宜
   */
  String settledPrint(long ibId, LocalDateTime since) {
    return jdbc.queryForObject(PRINT, CommissionWithdrawalRepo::print, ibId, since == null ? EPOCH : since);
  }

  /** 同 {@link #settledPrint}，加锁读（FOR SHARE，「日结单」层，在钱包、提佣单之后）：审批"通过"的事务快照已定，要读最新入账的 */
  String settledPrintLocked(long ibId, LocalDateTime since) {
    return jdbc.queryForObject(PRINT + " FOR SHARE OF s", CommissionWithdrawalRepo::print, ibId, since == null ? EPOCH : since);
  }

  private static String print(ResultSet rs, int n) throws SQLException {
    return rs.getLong(1) + "/" + rs.getLong(2) + "/" + rs.getLong(3) + "/" + rs.getBigDecimal(4).stripTrailingZeros().toPlainString();
  }

  /** 核对快照：打开核对时算好存下（每张提佣单一行，覆盖） */
  void saveReview(long fundTxId, LocalDateTime at, int itemCount, String fingerprint, List<String> redCodes) {
    jdbc.update("INSERT INTO cwd_review (fund_tx_id, computed_at_utc, item_count, fingerprint, red_codes) VALUES (?, ?, ?, ?, ?)"
        + " ON DUPLICATE KEY UPDATE computed_at_utc = VALUES(computed_at_utc), item_count = VALUES(item_count), fingerprint = VALUES(fingerprint),"
        + " red_codes = VALUES(red_codes)", fundTxId, at, itemCount, fingerprint, String.join(",", redCodes));
  }

  /** 核对快照：指纹、红项代码；没打开过核对为 null */
  record Snapshot(LocalDateTime at, String fingerprint, List<String> redCodes) {}

  /**
   * 核对快照，加锁读（{@code FOR SHARE}，「审批时核对」层，审批单之后、审批步骤 / 挂起原因之前）：提佣通过在锁完审批单后比指纹，
   * 之后还要锁钱包、出金挂起，不能普通读定快照（规则 15，crm-rule15-legacy#1 PR②）；打开核对页存快照（saveReview，自动提交、不拿别的锁）排在它后面
   */
  Snapshot reviewLocked(long fundTxId) {
    List<Snapshot> r = jdbc.query("SELECT r.computed_at_utc, r.fingerprint, r.red_codes FROM cwd_review r WHERE r.fund_tx_id = ? FOR SHARE OF r",
        (rs, n) -> new Snapshot(rs.getObject(1, LocalDateTime.class), rs.getString(2),
            rs.getString(3).isEmpty() ? List.of() : List.of(rs.getString(3).split(","))), fundTxId);
    return r.isEmpty() ? null : r.get(0);
  }

}
