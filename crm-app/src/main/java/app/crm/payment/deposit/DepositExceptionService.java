package app.crm.payment.deposit;

import app.crm.admin.api.AdminContext;
import app.crm.common.error.BizException;
import app.crm.common.web.DataScope;
import app.crm.common.web.Paging;
import app.crm.funds.api.AdjustmentOps;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * B4-3 入金回调「同号不同额」的财务待办（AC-04-07）：
 * 领取 → 标不入账（原因必填）或从这条回调发起补差调账（+差额）。
 * 表 provider_callback 归 payment；调账单通过 {@link AdjustmentOps} 发，不跨模块写 funds 表。
 */
@Service
public class DepositExceptionService {
  private static final Paging.CursorCols CURSOR = new Paging.CursorCols("provider_callback", "pc", "received_at_utc", "id");

  private final JdbcTemplate jdbc;
  private final AdjustmentOps adjustments;
  private final Clock clock;

  public DepositExceptionService(JdbcTemplate jdbc, AdjustmentOps adjustments, Clock clock) {
    this.jdbc = jdbc;
    this.adjustments = adjustments;
    this.clock = clock;
  }

  /**
   * 门户入金页"等待确认，请不要重复转账"的依据（crm-proto-gap-2 新 14）：这位客户有几笔<b>到了、还没入账</b>的入金——
   * 同号不同额进了财务待办、还没处理完（{@code finance_status} 待领取 / 已领取）。没有就不显示那条提示。
   * 只数条数，不回金额、编号（C162）；走 {@code idx_provider_callback_customer (customer_id, id)}。
   */
  public int inTransit(long customerId) {
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM provider_callback pc WHERE pc.customer_id=? AND pc.handle_result='DIFFERENT_AMOUNT'"
        + " AND pc.finance_status IN ('PENDING','CLAIMED')", Integer.class, customerId);
    return n == null ? 0 : n;
  }

  public Paging.Page<Map<String, Object>> list(AdminContext ctx, Integer size, String after, String status) {
    return list(ctx, size, after, status, null, null, null);
  }

  /** B6-9 LB-2：按到账时间 {@code pc.received_at_utc} 筛（span / from / to 都空不筛） */
  public Paging.Page<Map<String, Object>> list(AdminContext ctx, Integer size, String after, String status, String span, String from, String to) {
    app.crm.common.web.DayRange range = app.crm.common.web.DayRange.ofOptional(span, from, to, clock);
    Paging p = Paging.of(size, after);
    DataScope.Clause scope = ctx.scope("c.sales_id");
    StringBuilder where = new StringBuilder("pc.handle_result='DIFFERENT_AMOUNT' AND ").append(scope.sql());
    List<Object> args = new ArrayList<>(scope.args());
    if (status != null && !status.isBlank()) {
      where.append(" AND pc.finance_status=?"); args.add(status.strip().toUpperCase());
    }
    if (range != null) {
      where.append(range.sql("pc.received_at_utc"));
      args.addAll(range.args());
    }
    Long total = jdbc.queryForObject("SELECT COUNT(*) FROM provider_callback pc JOIN customer c ON c.id=pc.customer_id"
        + " WHERE " + where, Long.class, args.toArray());
    List<Object> pageArgs = new ArrayList<>(args);
    String keyset = p.keyset(CURSOR, false, pageArgs);
    pageArgs.add(p.fetch());
    List<Map<String, Object>> items = jdbc.query("SELECT pc.id, pc.event_id, pc.paid_amount, pc.finance_status, pc.message,"
        + " pc.received_at_utc, pc.claimed_by, pc.handled_at_utc, pc.adjustment_fund_tx_id, c.customer_no, c.name,"
        + " COALESCE(f.paid_amount, f.amount, 0) AS credited_amount"
        + " FROM provider_callback pc JOIN customer c ON c.id=pc.customer_id LEFT JOIN fund_tx f ON f.id=pc.fund_tx_id"
        + " WHERE " + where + keyset + " ORDER BY pc.received_at_utc DESC, pc.id DESC LIMIT ?", (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong("id"));
          m.put("eventId", rs.getString("event_id"));
          m.put("customerNo", rs.getString("customer_no"));
          m.put("customerName", rs.getString("name"));
          BigDecimal paid = rs.getBigDecimal("paid_amount");
          BigDecimal credited = rs.getBigDecimal("credited_amount");
          m.put("paidAmount", paid);
          m.put("creditedAmount", credited);
          m.put("diffAmount", paid == null ? null : paid.subtract(credited == null ? BigDecimal.ZERO : credited));
          m.put("financeStatus", rs.getString("finance_status"));
          m.put("message", rs.getString("message"));
          m.put("receivedAt", rs.getObject("received_at_utc", LocalDateTime.class));
          m.put("claimedBy", rs.getObject("claimed_by", Long.class));
          m.put("handledAt", rs.getObject("handled_at_utc", LocalDateTime.class));
          m.put("adjustmentFundTxId", rs.getObject("adjustment_fund_tx_id", Long.class));
          m.put("_at", rs.getObject("received_at_utc", LocalDateTime.class));
          return m;
        }, pageArgs.toArray());
    String next = null;
    if (items.size() > p.size()) {
      items = new ArrayList<>(items.subList(0, p.size()));
      Map<String, Object> last = items.get(items.size() - 1);
      next = new Paging.Cursor((LocalDateTime) last.get("_at"), ((Number) last.get("id")).longValue()).encode();
    }
    items.forEach(m -> m.remove("_at"));
    return new Paging.Page<>(items, total == null ? 0 : total, p.size(), next, app.crm.common.web.DayRange.withRange(Map.of(), range));
  }

  @Transactional
  public Map<String, Object> claim(AdminContext ctx, long id) {
    Row row = row(ctx, id);
    if (!"PENDING".equals(row.financeStatus())) throw new BizException(409, "CALLBACK_NOT_PENDING", "这条回调不在待领取状态");
    int n = jdbc.update("UPDATE provider_callback SET finance_status='CLAIMED', claimed_by=?, claimed_at_utc=?"
        + " WHERE id=? AND finance_status='PENDING'", ctx.staffId(), now(), id);
    if (n == 0) throw new BizException(409, "CALLBACK_CLAIMED", "这条回调已被领取");
    return Map.of("id", id, "financeStatus", "CLAIMED");
  }

  @Transactional
  public void notCredit(AdminContext ctx, long id, String reason) {
    String why = reason(reason);
    Row row = row(ctx, id);
    requireClaimedByMe(ctx, row);
    jdbc.update("UPDATE provider_callback SET finance_status='NOT_CREDITED', handled_by=?, handled_at_utc=?, handle_note=?"
        + " WHERE id=? AND finance_status='CLAIMED' AND claimed_by=?", ctx.staffId(), now(), why, id, ctx.staffId());
  }

  public long createAdjustment(AdminContext ctx, long id, String reason) {
    String why = reason(reason);
    Row row = row(ctx, id);
    requireClaimedByMe(ctx, row);
    BigDecimal diff = row.diff();
    if (diff == null || diff.signum() <= 0) throw new BizException(409, "CALLBACK_NO_DIFF", "这条回调没有正差额，不能发起补差调账");
    long fundTxId = adjustments.createMakeupForCustomer(ctx, row.customerId(), diff,
        "入金回调同号不同额补差：" + why);
    jdbc.update("UPDATE provider_callback SET finance_status='ADJUSTED', handled_by=?, handled_at_utc=?, handle_note=?,"
        + " adjustment_fund_tx_id=? WHERE id=? AND finance_status='CLAIMED' AND claimed_by=?",
        ctx.staffId(), now(), why, fundTxId, id, ctx.staffId());
    return fundTxId;
  }

  private Row row(AdminContext ctx, long id) {
    DataScope.Clause scope = ctx.scope("c.sales_id");
    List<Object> args = new ArrayList<>(scope.args());
    args.add(id);
    List<Row> rows = jdbc.query("SELECT pc.id, pc.customer_id, pc.finance_status, pc.claimed_by, pc.paid_amount,"
            + " COALESCE(f.paid_amount, f.amount, 0) AS credited_amount FROM provider_callback pc"
            + " JOIN customer c ON c.id=pc.customer_id LEFT JOIN fund_tx f ON f.id=pc.fund_tx_id"
            + " WHERE pc.handle_result='DIFFERENT_AMOUNT' AND " + scope.sql() + " AND pc.id=?",
        (rs, i) -> new Row(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getObject(4, Long.class),
            rs.getBigDecimal(5), rs.getBigDecimal(6)), args.toArray());
    if (rows.isEmpty()) throw new BizException(404, "CALLBACK_NOT_FOUND", "这条回调不存在");
    return rows.get(0);
  }

  private static void requireClaimedByMe(AdminContext ctx, Row row) {
    if (!"CLAIMED".equals(row.financeStatus()) || row.claimedBy() == null || row.claimedBy() != ctx.staffId()) {
      throw new BizException(409, "CALLBACK_NOT_CLAIMED", "先领取这条回调，且只能由领取人处理");
    }
  }

  private static String reason(String reason) {
    if (reason == null || reason.isBlank()) throw new BizException(400, "REASON_REQUIRED", "原因必填");
    String r = reason.strip();
    if (r.codePointCount(0, r.length()) > 500) throw new BizException(400, "REASON_TOO_LONG", "原因最多 500 个字");
    return r;
  }

  private LocalDateTime now() {
    return LocalDateTime.ofInstant(clock.instant(), java.time.ZoneOffset.UTC);
  }

  private record Row(long id, long customerId, String financeStatus, Long claimedBy, BigDecimal paid, BigDecimal credited) {
    BigDecimal diff() {
      return paid == null ? null : paid.subtract(credited == null ? BigDecimal.ZERO : credited);
    }
  }
}
