package app.crm.funds.adjustment;

import app.crm.common.time.ClockConfig;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 调账需要的读 / 写。调账专属字段放在 fund_tx 自己身上（自动随资金单行锁），
 * 不建第二张明细表：一张资金单本来就只有一条调账，且新表归属名单在禁改的 arch 测试里。
 */
@Component
class AdjustmentRepo {
  record FundRow(long id, long customerId, BigDecimal amount, String status, String txNo, String reason, String source) {}

  record Detail(long fundTxId, long customerId, BigDecimal amount, String status, String txNo, String reason, String source,
      String direction, Long reconDiffId, BigDecimal actualAmount, BigDecimal debtAmount, Long initiatedBy, Long reviewedBy) {}

  private final JdbcTemplate jdbc;
  private final Clock clock;

  AdjustmentRepo(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  /** 审批通过前锁钱包行；调用方已先锁调账资金单（锁顺序：资金单 → 钱包 → 审批单）。 */
  void lockWallet(long customerId, String kind) {
    List<Long> rows = jdbc.query("SELECT w.id FROM wallet w WHERE w.customer_id=? AND w.kind=? FOR UPDATE OF w",
        (rs, i) -> rs.getLong(1), customerId, kind);
    if (rows.isEmpty()) throw new app.crm.common.error.BizException(404, "WALLET_NOT_FOUND", "钱包不存在");
  }

  FundRow row(long id) {
    List<FundRow> rows = jdbc.query("SELECT f.id, f.customer_id, f.amount, f.status, f.tx_no, f.reason, f.source"
            + " FROM fund_tx f WHERE f.id=? AND f.type='ADJUSTMENT'",
        (rs, i) -> new FundRow(rs.getLong(1), rs.getLong(2), rs.getBigDecimal(3), rs.getString(4), rs.getString(5),
            rs.getString(6), rs.getString(7)), id);
    return rows.isEmpty() ? null : rows.get(0);
  }

  Detail byFundTx(long id) {
    List<Detail> rows = jdbc.query("SELECT f.id, f.customer_id, f.amount, f.status, f.tx_no, f.reason, f.source,"
            + " f.adj_direction, f.recon_diff_id, f.actual_amount, f.debt_amount, f.initiated_by, f.reviewed_by"
            + " FROM fund_tx f WHERE f.id=? AND f.type='ADJUSTMENT'",
        (rs, i) -> new Detail(rs.getLong(1), rs.getLong(2), rs.getBigDecimal(3), rs.getString(4), rs.getString(5),
            rs.getString(6), rs.getString(7), rs.getString(8), rs.getObject(9, Long.class), rs.getBigDecimal(10),
            rs.getBigDecimal(11), rs.getObject(12, Long.class), rs.getObject(13, Long.class)), id);
    return rows.isEmpty() ? null : rows.get(0);
  }
  /** 审批锁业务单后读：一条 SELECT … FOR UPDATE 拿全量字段，不能再做普通读（快照可能已旧）。 */
  Detail lockDetail(long id) {
    List<Detail> rows = jdbc.query("SELECT f.id, f.customer_id, f.amount, f.status, f.tx_no, f.reason, f.source,"
            + " f.adj_direction, f.recon_diff_id, f.actual_amount, f.debt_amount, f.initiated_by, f.reviewed_by"
            + " FROM fund_tx f WHERE f.id=? AND f.type='ADJUSTMENT' FOR UPDATE",
        (rs, i) -> new Detail(rs.getLong(1), rs.getLong(2), rs.getBigDecimal(3), rs.getString(4), rs.getString(5),
            rs.getString(6), rs.getString(7), rs.getString(8), rs.getObject(9, Long.class), rs.getBigDecimal(10),
            rs.getBigDecimal(11), rs.getObject(12, Long.class), rs.getObject(13, Long.class)), id);
    return rows.isEmpty() ? null : rows.get(0);
  }

  void insert(long fundTxId, String direction, String source, Long reconDiffId, long initiatedBy) {
    LocalDateTime now = ClockConfig.utc(clock);
    jdbc.update("UPDATE fund_tx SET adj_direction=?, adj_source=?, recon_diff_id=?, initiated_by=?, updated_at=? WHERE id=?",
        direction, source, reconDiffId, initiatedBy, now, fundTxId);
  }

  void result(long fundTxId, BigDecimal actual, BigDecimal debt, long reviewerId) {
    LocalDateTime now = ClockConfig.utc(clock);
    jdbc.update("UPDATE fund_tx SET actual_amount=?, debt_amount=?, reviewed_by=?, reviewed_at_utc=?, updated_at=? WHERE id=?",
        actual, debt, reviewerId, now, now, fundTxId);
  }

  void reviewed(long fundTxId, long reviewerId) {
    LocalDateTime now = ClockConfig.utc(clock);
    jdbc.update("UPDATE fund_tx SET reviewed_by=?, reviewed_at_utc=?, updated_at=? WHERE id=?",
        reviewerId, now, now, fundTxId);
  }

  String customerNo(long customerId) {
    List<String> l = jdbc.query("SELECT customer_no FROM customer WHERE id=?", (rs, i) -> rs.getString(1), customerId);
    return l.isEmpty() ? null : l.get(0);
  }
}
