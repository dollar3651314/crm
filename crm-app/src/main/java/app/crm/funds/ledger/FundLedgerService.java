package app.crm.funds.ledger;

import app.crm.admin.api.AdminContext;
import app.crm.funds.withdraw.WithdrawalPayoutService;
import app.crm.common.web.DataScope;
import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.web.DayRange;
import app.crm.common.web.Like;
import app.crm.common.web.Paging;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxStatus;
import app.crm.funds.api.FundTxType;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 后台资金管理「全部流水」「入金」两个 tab（L2，原型 funds 页；crm-funds-list#1 C、D，AC-35-01、AC-35-02）。
 * <ul>
 *   <li>全部资金单（互转子单不单列，在父单详情里看），按客户销售数据范围过滤（同划转、出金列表）；</li>
 *   <li>筛选：类型（资金单类型）、状态（资金单状态；入金另有"已到账 / 已冲正"）、关键字（单号、客户号、客户姓名、TopUP 单号、付款单号、MT5 deal）、
 *       日期（建单时间，默认近 30 天，"全部" = 12 个月）；</li>
 *   <li>统计卡（按筛选后的全部结果，LB-3）：笔数、入金合计（已到账、不含冲正）、出金合计（已付款 + 付款中）、净入金（R-13-11：不含划转和调账）、按类型的笔数和金额；</li>
 *   <li>入金行带 实付（回调原始金额 paid_raw）/ 入账（amount）/ 差额（实付 − 入账，正常是 0）和"同号不同额待财务"的笔数；手续费不显示（FL-Q21）。</li>
 * </ul>
 * 详情按字段回（不是整段 JSON，E 那条只在这两个 tab 做了）。
 */
@Service
public class FundLedgerService {
  static final Paging.CursorCols CURSOR = new Paging.CursorCols("fund_tx", "f", "created_at", "id");
  /** 全部流水列的类型：除了互转子单 */
  static final List<String> TYPES = Arrays.stream(FundTxType.values()).filter(t -> t != FundTxType.TRANSFER_CHILD).map(Enum::name).toList();
  static final Set<String> STATUSES = Arrays.stream(FundTxStatus.values()).map(Enum::name).collect(Collectors.toUnmodifiableSet());
  /** 入金的两个显示状态：没冲正 / 冲正了（入金建单就是 RECEIVED，冲正只标 reversed） */
  static final String REVERSED = "REVERSED";
  /** 出金合计算的状态：已付款 + 付款中（审核中、驳回、撤回、退回钱包的不算） */
  static final String WITHDRAW_COUNTED = "('DONE','PAYING','WAIT_PAYMENT','PAYOUT_UNKNOWN','PENDING_FIN_CONFIRM')";
  private static final String FROM = " FROM fund_tx f JOIN customer c ON c.id=f.customer_id";
  private static final String COLS = "f.id, f.tx_no, f.type, f.status, f.reversed, f.amount, f.wallet_kind, f.login, f.to_login, f.to_chain,"
      + " f.provider_event_id, f.payout_no, f.mt5_deal, f.paid_raw, f.reason, f.adj_direction, f.source, f.created_at, c.customer_no, c.name AS customer_name";

  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final Audit audit;

  public FundLedgerService(JdbcTemplate jdbc, Clock clock, Audit audit) {
    this.jdbc = jdbc;
    this.clock = clock;
    this.audit = audit;
  }

  public Paging.Page<Map<String, Object>> list(AdminContext ctx, Integer size, String after, String span, String from, String to, String type, String status,
      String q) {
    String ty = blank(type) ? null : type.strip().toUpperCase(Locale.ROOT);
    if (ty != null && !TYPES.contains(ty)) throw new BizException(400, "BAD_FILTER", "类型不合法");
    String st = blank(status) ? null : status.strip().toUpperCase(Locale.ROOT);
    if (st != null && !STATUSES.contains(st) && !REVERSED.equals(st)) throw new BizException(400, "BAD_FILTER", "状态不合法");
    DayRange range = DayRange.of(span, from, to, clock);
    Paging p = Paging.of(size, after);
    DataScope.Clause scope = ctx.scope("c.sales_id");
    StringBuilder where = new StringBuilder(" WHERE f.type <> 'TRANSFER_CHILD' AND ").append(scope.sql()).append(range.sql("f.created_at"));
    List<Object> args = new ArrayList<>(scope.args());
    args.addAll(range.args());
    if (ty != null) {
      where.append(" AND f.type=?");
      args.add(ty);
    }
    if (REVERSED.equals(st)) {
      where.append(" AND f.reversed=1");
    } else if (st != null) {
      where.append(" AND f.status=?");
      args.add(st);
      // 入金"已到账" = RECEIVED 且没冲正
      if (FundTxStatus.RECEIVED.name().equals(st)) where.append(" AND f.reversed=0");
    }
    keyword(q, where, args);

    Map<String, Object> stats = stats(where.toString(), args);
    long total = ((Number) stats.get("count")).longValue();
    List<Object> pageArgs = new ArrayList<>(args);
    String keyset = p.keyset(CURSOR, false, pageArgs);
    pageArgs.add(p.fetch());
    List<Map<String, Object>> items = jdbc.query("SELECT " + COLS + ","
        + " (SELECT COUNT(*) FROM provider_callback pc WHERE pc.fund_tx_id=f.id AND pc.handle_result='DIFFERENT_AMOUNT' AND pc.finance_status='PENDING') AS pending_diff"
        + FROM + where + keyset + " ORDER BY f.created_at DESC, f.id DESC LIMIT ?", (rs, i) -> row(rs), pageArgs.toArray());
    String next = null;
    if (items.size() > p.size()) {
      items = new ArrayList<>(items.subList(0, p.size()));
      Map<String, Object> last = items.get(items.size() - 1);
      next = new Paging.Cursor((LocalDateTime) last.get("createdAt"), ((Number) last.get("id")).longValue()).encode();
    }
    return new Paging.Page<>(items, total, p.size(), next, DayRange.withRange(stats, range));
  }

  /** 关键字：单号、TopUP 单号、付款单号、MT5 deal、客户号精确找（这些列都有索引或在时间段里筛），客户姓名包含 */
  private static void keyword(String q, StringBuilder where, List<Object> args) {
    String like = Like.contains(q, 1);
    if (like == null) return;
    String exact = q.strip();
    String custNo = exact.replace("-", "").replace(" ", "").toUpperCase(Locale.ROOT);
    where.append(" AND (f.tx_no=? OR f.provider_event_id=? OR f.payout_no=? OR f.mt5_deal=? OR c.customer_no=? OR c.name LIKE ?").append(Like.ESCAPE).append(")");
    args.addAll(List.of(exact.toUpperCase(Locale.ROOT), exact, exact, exact, custNo, like));
  }

  private Map<String, Object> stats(String where, List<Object> args) {
    Map<String, Object> s = new LinkedHashMap<>();
    long count = 0;
    BigDecimal dep = BigDecimal.ZERO;
    BigDecimal wd = BigDecimal.ZERO;
    long depN = 0;
    long wdN = 0;
    List<Map<String, Object>> byType = new ArrayList<>();
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT f.type, COUNT(*) AS n,"
        + " SUM(CASE WHEN (f.type='ADJUSTMENT' AND f.adj_direction='SUBTRACT') OR (f.type='MT5_BALANCE' AND f.source='SUBTRACT') THEN -f.amount ELSE f.amount END) AS amt,"
        + " SUM(CASE WHEN f.type='DEPOSIT' AND f.reversed=0 THEN f.amount ELSE 0 END) AS dep,"
        + " SUM(CASE WHEN f.type='DEPOSIT' AND f.reversed=0 THEN 1 ELSE 0 END) AS dep_n,"
        + " SUM(CASE WHEN f.type='WITHDRAW' AND f.status IN " + WITHDRAW_COUNTED + " THEN f.amount ELSE 0 END) AS wd,"
        + " SUM(CASE WHEN f.type='WITHDRAW' AND f.status IN " + WITHDRAW_COUNTED + " THEN 1 ELSE 0 END) AS wd_n"
        + FROM + where + " GROUP BY f.type", args.toArray());
    Map<String, Map<String, Object>> found = new LinkedHashMap<>();
    for (Map<String, Object> r : rows) {
      long n = ((Number) r.get("n")).longValue();
      count += n;
      dep = dep.add(dec(r.get("dep")));
      wd = wd.add(dec(r.get("wd")));
      depN += ((Number) r.get("dep_n")).longValue();
      wdN += ((Number) r.get("wd_n")).longValue();
      Map<String, Object> t = new LinkedHashMap<>();
      t.put("type", r.get("type"));
      t.put("count", n);
      t.put("amount", money(dec(r.get("amt"))));
      found.put(String.valueOf(r.get("type")), t);
    }
    for (String t : TYPES) if (found.containsKey(t)) byType.add(found.get(t));
    s.put("count", count);
    s.put("depositSum", money(dep));
    s.put("depositCount", depN);
    s.put("withdrawSum", money(wd));
    s.put("withdrawCount", wdN);
    s.put("net", money(dep.subtract(wd)));
    s.put("byType", byType);
    return s;
  }

  private static Map<String, Object> row(ResultSet rs) throws SQLException {
    Map<String, Object> m = new LinkedHashMap<>();
    String type = rs.getString("type");
    m.put("id", rs.getLong("id"));
    m.put("txNo", rs.getString("tx_no"));
    m.put("type", type);
    m.put("status", rs.getString("status"));
    m.put("reversed", rs.getBoolean("reversed"));
    m.put("customerNo", rs.getString("customer_no"));
    m.put("customerName", rs.getString("customer_name"));
    BigDecimal amount = rs.getBigDecimal("amount");
    m.put("amount", money(signed(type, rs.getString("adj_direction"), rs.getString("source"), amount)));
    m.put("walletKind", rs.getString("wallet_kind"));
    m.put("login", rs.getObject("login", Long.class));
    m.put("toLogin", rs.getObject("to_login", Long.class));
    m.put("chain", rs.getString("to_chain"));
    m.put("topupNo", rs.getString("provider_event_id"));
    m.put("payoutNo", rs.getString("payout_no"));
    m.put("mt5Deal", rs.getString("mt5_deal"));
    m.put("reason", app.crm.funds.transfer.CustomerTransfersService.maskWallets(rs.getString("reason"))); // 原因里的钱包地址前 6 后 4（LB-11，crm-scope-fix#1）
    if (FundTxType.DEPOSIT.name().equals(type)) {
      BigDecimal paid = paidRaw(rs.getString("paid_raw"));
      m.put("paidAmount", paid == null ? null : paid.toPlainString());
      m.put("creditedAmount", money(amount));
      m.put("diffAmount", paid == null || amount == null ? null : paid.subtract(amount).toPlainString());
      m.put("pendingDiff", rs.getLong("pending_diff"));
    }
    m.put("createdAt", rs.getObject("created_at", LocalDateTime.class));
    return m;
  }

  /** 一张资金单的详情（按字段）；不在数据范围按不存在 404，记越权访问（同划转详情） */
  public Map<String, Object> detail(AdminContext ctx, long id) {
    DataScope.Clause scope = ctx.scope("c.sales_id");
    List<Object> args = new ArrayList<>(scope.args());
    args.add(id);
    List<Map<String, Object>> rows = jdbc.query("SELECT " + COLS + ", 0 AS pending_diff, f.paid_amount, f.parent_tx_id, f.leg, f.adj_source, f.actual_amount,"
        + " f.debt_amount, f.to_address, f.updated_at" + FROM + " WHERE " + scope.sql() + " AND f.id=?", (rs, i) -> {
          Map<String, Object> m = row(rs);
          m.put("leg", rs.getObject("leg", Integer.class));
          m.put("adjSource", rs.getString("adj_source"));
          m.put("adjDirection", rs.getString("adj_direction"));
          m.put("actualAmount", money(rs.getBigDecimal("actual_amount")));
          m.put("debtAmount", money(rs.getBigDecimal("debt_amount")));
          m.put("address", WithdrawalPayoutService.addressFor(ctx, rs.getString("to_address")));
          m.put("source", rs.getString("source"));
          m.put("parentId", rs.getObject("parent_tx_id", Long.class));
          m.put("updatedAt", rs.getObject("updated_at", LocalDateTime.class));
          return m;
        }, args.toArray());
    if (rows.isEmpty()) {
      Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE id=?", Integer.class, id);
      if (exists != null && exists > 0) {
        audit.writeAlone(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "账号与权限", "fund_tx", String.valueOf(id), "越权访问", null, null,
            Map.of("api", "GET /api/admin/funds/ledger/{id}", "why", "不在数据范围"), ctx.ip(), null, false));
      }
      throw new BizException(404, FundTxService.FUND_TX_NOT_FOUND, "资金单不存在");
    }
    Map<String, Object> m = rows.get(0);
    if (FundTxType.DEPOSIT.name().equals(m.get("type"))) {
      m.put("pendingDiff", jdbc.queryForObject("SELECT COUNT(*) FROM provider_callback WHERE fund_tx_id=? AND handle_result='DIFFERENT_AMOUNT' AND finance_status='PENDING'",
          Long.class, id));
    }
    if (FundTxType.TRANSFER_PARENT.name().equals(m.get("type"))) {
      m.put("children", jdbc.queryForList("SELECT tx_no AS txNo, status, login, leg, amount FROM fund_tx WHERE parent_tx_id=? ORDER BY id", id));
    }
    return m;
  }

  /** 列表金额带方向：调账减少、MT5 后台减余额为负，其余照存的（存的都是正数） */
  private static BigDecimal signed(String type, String direction, String source, BigDecimal amount) {
    if (amount == null) return null;
    if (FundTxType.ADJUSTMENT.name().equals(type) && "SUBTRACT".equals(direction)) return amount.negate();
    if (FundTxType.MT5_BALANCE.name().equals(type) && "SUBTRACT".equals(source)) return amount.negate();
    return amount;
  }

  private static BigDecimal paidRaw(String raw) {
    if (raw == null || raw.isBlank()) return null;
    try {
      return new BigDecimal(raw.strip());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static BigDecimal dec(Object o) {
    return o == null ? BigDecimal.ZERO : o instanceof BigDecimal b ? b : new BigDecimal(o.toString());
  }

  private static String money(BigDecimal v) {
    return v == null ? null : v.setScale(2, RoundingMode.HALF_UP).toPlainString();
  }

  private static boolean blank(String s) {
    return s == null || s.isBlank();
  }
}
