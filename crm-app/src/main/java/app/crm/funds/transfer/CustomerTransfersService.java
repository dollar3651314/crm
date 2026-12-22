package app.crm.funds.transfer;

import app.crm.admin.api.AdminContext;
import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.time.ServerTime;
import app.crm.common.web.DataScope;
import app.crm.common.web.DayRange;
import app.crm.common.web.Paging;
import app.crm.funds.api.FundTxService;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 客户档案"划转 / 互转"块（B6-11c；说明书 06-划转与互转-3 的 R-06-21～30，agents main 8cbafb6）：这位客户的钱包 ↔ MT5 划转和账号互转父单，
 * 只看不处理（标完成 / 标失败仍在资金管理 ZJ-04）。守 KH-17，接口都带客户号；客户不在数据范围 → 404 并记越权访问（和不存在一样）。
 * <p>和资金管理的划转列表（{@link TransferService#list}，ZJ-01）是同一张 fund_tx，状态实时一致（R-06-29）。互转子单不单独成行，在详情里列（R-06-26）。
 * <p>时间：默认近 30 天（LB-2），"全部"= 最近 12 个月，自定义最长 12 个月；新 → 旧。
 */
@Service
public class CustomerTransfersService {
  /** 列表里的类型：单笔划转两种 + 互转父单（子单在详情里） */
  static final String TYPES = "('WALLET_TO_MT5','MT5_TO_WALLET','TRANSFER_PARENT')";
  static final String RUNNING = "('PENDING','PROCESSING','UNKNOWN','MANUAL')";
  static final String FAILED = "('FAILED','FAILED_VOID','PARTIAL','PARTIAL_DEBT_REPAID')";
  private static final String COLS = "f.id, f.tx_no, f.type, f.status, f.login, f.to_login, f.leg, f.amount, f.mt5_deal, f.reason, f.created_at";
  private static final DateTimeFormatter WALL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  private final JdbcTemplate jdbc;
  private final Audit audit;
  private final Clock clock;

  public CustomerTransfersService(JdbcTemplate jdbc, Audit audit, Clock clock) {
    this.jdbc = jdbc;
    this.audit = audit;
    this.clock = clock;
  }

  /** 客户在不在看的人的数据范围里；不在（或不存在）404 CUSTOMER_NOT_FOUND，存在的记越权访问（R-06-23） */
  public void checkVisible(AdminContext ctx, long customerId, String api) {
    DataScope.Clause scope = ctx.scope("c.sales_id");
    List<Object> args = new ArrayList<>(scope.args());
    args.add(customerId);
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM customer c WHERE " + scope.sql() + " AND c.id = ?", Integer.class, args.toArray());
    if (n != null && n > 0) return;
    Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE id = ?", Integer.class, customerId);
    if (exists != null && exists > 0) {
      audit.writeAlone(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "账号与权限", "customer", String.valueOf(customerId), "越权访问", null, null,
          Map.of("api", api, "why", "不在数据范围"), ctx.ip(), null, false));
    }
    throw new BizException(404, "CUSTOMER_NOT_FOUND", "客户不存在");
  }

  /** 列表（R-06-24、25）：按建单时间新 → 旧；stats 按筛选结果算笔数、金额合计、处理中 / 状态不明、失败 / 部分完成 */
  public Paging.Page<Map<String, Object>> list(AdminContext ctx, long customerId, Integer size, String after, String span, String from, String to) {
    checkVisible(ctx, customerId, "GET /api/admin/customers/{id}/transfers");
    DayRange range = DayRange.of(span, from, to, clock);
    Paging p = Paging.of(size, after);
    List<Object> base = new ArrayList<>(List.of(customerId));
    String where = " WHERE f.customer_id = ? AND f.type IN " + TYPES + range.sql("f.created_at");
    base.addAll(range.args());
    Map<String, Object> agg = jdbc.queryForMap("SELECT COUNT(*) AS n, COALESCE(SUM(f.amount), 0) AS amount, COALESCE(SUM(f.status IN " + RUNNING + "), 0) AS running,"
        + " COALESCE(SUM(f.status IN " + FAILED + "), 0) AS failed FROM fund_tx f" + where, base.toArray());
    List<Object> args = new ArrayList<>(base);
    String pageWhere = where + p.keyset(TransferService.CURSOR, false, args);
    args.add(p.fetch());
    List<LocalDateTime> at = new ArrayList<>();
    List<Map<String, Object>> items = jdbc.query("SELECT " + COLS + " FROM fund_tx f" + pageWhere + " ORDER BY f.created_at DESC, f.id DESC LIMIT ?", (rs, i) -> {
      at.add(rs.getObject("created_at", LocalDateTime.class));
      return row(rs);
    }, args.toArray());
    String next = null;
    if (items.size() > p.size()) {
      items = new ArrayList<>(items.subList(0, p.size()));
      next = new Paging.Cursor(at.get(p.size() - 1), ((Number) items.get(p.size() - 1).get("id")).longValue()).encode();
    }
    Map<String, Object> stats = new LinkedHashMap<>();
    stats.put("count", ((Number) agg.get("n")).longValue());
    stats.put("amount", agg.get("amount"));
    stats.put("running", ((Number) agg.get("running")).longValue());
    stats.put("failed", ((Number) agg.get("failed")).longValue());
    return new Paging.Page<>(items, ((Number) agg.get("n")).longValue(), p.size(), next, DayRange.withRange(stats, range));
  }

  /** 一张单的详情（R-06-26）：只认这位客户的单（别人的单号按不存在 404）；互转父单带两张子单 */
  public Map<String, Object> detail(AdminContext ctx, long customerId, long txId) {
    checkVisible(ctx, customerId, "GET /api/admin/customers/{id}/transfers/{txId}");
    List<Map<String, Object>> rows = jdbc.query("SELECT " + COLS + " FROM fund_tx f WHERE f.id = ? AND f.customer_id = ? AND f.type IN " + TYPES,
        (rs, i) -> row(rs), txId, customerId);
    if (rows.isEmpty()) throw new BizException(404, FundTxService.FUND_TX_NOT_FOUND, "资金单不存在");
    Map<String, Object> m = rows.get(0);
    if ("TRANSFER_PARENT".equals(m.get("type"))) {
      m.put("children", jdbc.query("SELECT " + COLS + " FROM fund_tx f WHERE f.parent_tx_id = ? AND f.customer_id = ? ORDER BY f.leg, f.id", (rs, i) -> row(rs),
          txId, customerId));
    }
    return m;
  }

  private static Map<String, Object> row(java.sql.ResultSet rs) throws java.sql.SQLException {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("id", rs.getLong("id"));
    m.put("txNo", rs.getString("tx_no"));
    m.put("type", rs.getString("type"));
    m.put("status", rs.getString("status"));
    m.put("login", rs.getObject("login", Long.class));
    m.put("toLogin", rs.getObject("to_login", Long.class));
    m.put("leg", rs.getObject("leg", Integer.class));
    m.put("amount", rs.getBigDecimal("amount"));
    m.put("mt5Deal", rs.getString("mt5_deal"));
    m.put("reason", rs.getString("reason"));
    LocalDateTime created = rs.getObject("created_at", LocalDateTime.class);
    m.put("at", created == null ? null : ServerTime.toWall(created.toInstant(ZoneOffset.UTC)).format(WALL));
    return m;
  }
}
