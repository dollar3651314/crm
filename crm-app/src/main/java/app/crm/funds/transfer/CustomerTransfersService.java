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
 * <p>#148 审查（主会话 12-22 定默认口径、报 Amos）：
 * <ul>
 *   <li>处理中 / 待人工这类没结束的单不能被时间段藏掉（同 #135 🔴1）："全部"对它们不限 12 个月；stats.running 不跟时间段走；
 *       stats.olderOpen = 早于所选时间段的没结束的单（卡片上方"另有 N 条"，一键看全部）。</li>
 *   <li>没有 KH-15（看客户的交易账号）不回 MT5 登录号（同 #122 返回体按权限点分块）。</li>
 *   <li>名下客户号 + 范围外客户的单号查详情：仍 404，但记越权访问（同 #122 出金详情）。</li>
 *   <li>人工处理原因里像钱包地址的串按 LB-11 前 6 后 4 打码。</li>
 * </ul>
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
    if (inScope(ctx, customerId)) return;
    Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE id = ?", Integer.class, customerId);
    if (exists != null && exists > 0) {
      audit.writeAlone(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "账号与权限", "customer", String.valueOf(customerId), "越权访问", null, null,
          Map.of("api", api, "why", "不在数据范围"), ctx.ip(), null, false));
    }
    throw new BizException(404, "CUSTOMER_NOT_FOUND", "客户不存在");
  }

  private boolean inScope(AdminContext ctx, long customerId) {
    DataScope.Clause scope = ctx.scope("c.sales_id");
    List<Object> args = new ArrayList<>(scope.args());
    args.add(customerId);
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM customer c WHERE " + scope.sql() + " AND c.id = ?", Integer.class, args.toArray());
    return n != null && n > 0;
  }

  /** LB-11：像钱包地址的串（0x + 40 位十六进制、T 开头 34 位 base58）只留前 6 后 4（资金管理的划转列表、全部流水的原因也用，crm-scope-fix#1） */
  static final java.util.regex.Pattern WALLET = java.util.regex.Pattern.compile("0x[0-9a-fA-F]{40}|T[1-9A-HJ-NP-Za-km-z]{33}");

  public static String maskWallets(String text) {
    if (text == null) return null;
    return WALLET.matcher(text).replaceAll(m -> java.util.regex.Matcher.quoteReplacement(m.group().substring(0, 6) + "…" + m.group().substring(m.group().length() - 4)));
  }

  /** 列表（R-06-24、25）：按建单时间新 → 旧；stats 按筛选结果算笔数、金额合计、处理中 / 状态不明、失败 / 部分完成 */
  public Paging.Page<Map<String, Object>> list(AdminContext ctx, long customerId, Integer size, String after, String span, String from, String to) {
    checkVisible(ctx, customerId, "GET /api/admin/customers/{id}/transfers");
    DayRange range = DayRange.of(span, from, to, clock);
    boolean all = span != null && DayRange.ALL.equalsIgnoreCase(span.strip());
    boolean kh15 = ctx.has("KH-15");
    Paging p = Paging.of(size, after);
    List<Object> base = new ArrayList<>(List.of(customerId));
    String own = " WHERE f.customer_id = ? AND f.type IN " + TYPES;
    // "全部"：没结束的单不限 12 个月（处理中 / 待人工一条都不能藏）；结束了的仍是最近 12 个月
    String where = own + (all ? " AND (f.status IN " + RUNNING + " OR (1 = 1" + range.sql("f.created_at") + "))" : range.sql("f.created_at"));
    base.addAll(range.args());
    Map<String, Object> agg = jdbc.queryForMap("SELECT COUNT(*) AS n, COALESCE(SUM(f.amount), 0) AS amount,"
        + " COALESCE(SUM(f.status IN " + FAILED + "), 0) AS failed FROM fund_tx f" + where, base.toArray());
    // 处理中 / 状态不明不跟时间段走；早于所选时间段的没结束的单另报（olderOpen）
    long running = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx f" + own + " AND f.status IN " + RUNNING, Long.class, customerId);
    long olderOpen = all || range.from() == null ? 0L
        : jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx f" + own + " AND f.status IN " + RUNNING + " AND f.created_at < ?", Long.class, customerId, range.startUtc());
    List<Object> args = new ArrayList<>(base);
    String pageWhere = where + p.keyset(TransferService.CURSOR, false, args);
    args.add(p.fetch());
    List<LocalDateTime> at = new ArrayList<>();
    List<Map<String, Object>> items = jdbc.query("SELECT " + COLS + " FROM fund_tx f" + pageWhere + " ORDER BY f.created_at DESC, f.id DESC LIMIT ?", (rs, i) -> {
      at.add(rs.getObject("created_at", LocalDateTime.class));
      return row(rs, kh15);
    }, args.toArray());
    String next = null;
    if (items.size() > p.size()) {
      items = new ArrayList<>(items.subList(0, p.size()));
      next = new Paging.Cursor(at.get(p.size() - 1), ((Number) items.get(p.size() - 1).get("id")).longValue()).encode();
    }
    Map<String, Object> stats = new LinkedHashMap<>();
    stats.put("count", ((Number) agg.get("n")).longValue());
    stats.put("amount", agg.get("amount"));
    stats.put("running", running);
    stats.put("olderOpen", olderOpen);
    stats.put("failed", ((Number) agg.get("failed")).longValue());
    return new Paging.Page<>(items, ((Number) agg.get("n")).longValue(), p.size(), next, DayRange.withRange(stats, range));
  }

  /** 一张单的详情（R-06-26）：只认这位客户的单（别人的单号按不存在 404）；互转父单带两张子单 */
  public Map<String, Object> detail(AdminContext ctx, long customerId, long txId) {
    checkVisible(ctx, customerId, "GET /api/admin/customers/{id}/transfers/{txId}");
    List<Map<String, Object>> rows = jdbc.query("SELECT " + COLS + " FROM fund_tx f WHERE f.id = ? AND f.customer_id = ? AND f.type IN " + TYPES,
        (rs, i) -> row(rs, ctx.has("KH-15")), txId, customerId);
    if (rows.isEmpty()) {
      // 单号是范围外客户的：仍 404（和不存在一样），但记越权访问（同出金详情，AC-31-02）
      List<Long> owner = jdbc.queryForList("SELECT f.customer_id FROM fund_tx f WHERE f.id = ? AND f.type IN " + TYPES, Long.class, txId);
      if (!owner.isEmpty() && !inScope(ctx, owner.get(0))) {
        audit.writeAlone(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "账号与权限", "fund_tx", String.valueOf(txId), "越权访问", null, null,
            Map.of("api", "GET /api/admin/customers/{id}/transfers/{txId}", "why", "单号不在数据范围"), ctx.ip(), null, false));
      }
      throw new BizException(404, FundTxService.FUND_TX_NOT_FOUND, "资金单不存在");
    }
    Map<String, Object> m = rows.get(0);
    if ("TRANSFER_PARENT".equals(m.get("type"))) {
      m.put("children", jdbc.query("SELECT " + COLS + " FROM fund_tx f WHERE f.parent_tx_id = ? AND f.customer_id = ? ORDER BY f.leg, f.id", (rs, i) -> row(rs, ctx.has("KH-15")),
          txId, customerId));
    }
    return m;
  }

  /** kh15：没有 KH-15 的 MT5 登录号不回（null） */
  private static Map<String, Object> row(java.sql.ResultSet rs, boolean kh15) throws java.sql.SQLException {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("id", rs.getLong("id"));
    m.put("txNo", rs.getString("tx_no"));
    m.put("type", rs.getString("type"));
    m.put("status", rs.getString("status"));
    m.put("login", kh15 ? rs.getObject("login", Long.class) : null);
    m.put("toLogin", kh15 ? rs.getObject("to_login", Long.class) : null);
    m.put("leg", rs.getObject("leg", Integer.class));
    m.put("amount", rs.getBigDecimal("amount"));
    m.put("mt5Deal", rs.getString("mt5_deal"));
    m.put("reason", maskWallets(rs.getString("reason")));
    LocalDateTime created = rs.getObject("created_at", LocalDateTime.class);
    m.put("at", created == null ? null : ServerTime.toWall(created.toInstant(ZoneOffset.UTC)).format(WALL));
    return m;
  }
}
