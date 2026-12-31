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

  /** 状态筛选认的值（列表里会出现的状态） */
  static final java.util.Set<String> STATUSES = java.util.Set.of("PENDING", "PROCESSING", "UNKNOWN", "MANUAL", "DONE", "FAILED", "FAILED_VOID", "PARTIAL",
      "PARTIAL_DEBT_REPAID");
  /** 类型筛选认的值（同 {@link #TYPES}） */
  static final java.util.Set<String> KINDS = java.util.Set.of("WALLET_TO_MT5", "MT5_TO_WALLET", "TRANSFER_PARENT");
  /** 关键字最长几个字符 */
  static final int Q_MAX = 64;
  /** 人工处理的两个审计动作（TransferService / AccountTransferService 写） */
  static final List<String> MANUAL_ACTIONS = List.of("资金单标完成", "资金单标失败");

  private final JdbcTemplate jdbc;
  private final Audit audit;
  private final Clock clock;
  private final app.crm.common.audit.AuditQuery auditQuery;

  public CustomerTransfersService(JdbcTemplate jdbc, Audit audit, Clock clock, app.crm.common.audit.AuditQuery auditQuery) {
    this.jdbc = jdbc;
    this.audit = audit;
    this.clock = clock;
    this.auditQuery = auditQuery;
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

  public Paging.Page<Map<String, Object>> list(AdminContext ctx, long customerId, Integer size, String after, String span, String from, String to) {
    return list(ctx, customerId, size, after, span, from, to, null, null, null);
  }

  /**
   * 列表（R-06-24、25）：按建单时间新 → 旧；stats 按筛选结果算笔数、金额合计、处理中 / 状态不明、失败 / 部分完成。
   * 筛选（crm-a-batch#2，遗留资金 B6-11c ①）：type（三种之一）、status（{@link #STATUSES}）、关键字 q = 单号、子单号（整号，不分大小写，
   * 可带 {@code CRM#}）或 MT5 登录号（整号；没有 KH-15 的不按登录号搜，免得用搜索试出登录号）。类型、状态、关键字也管"处理中"和"另有 N 条"，
   * 时间段照旧不管它们（#148）。
   */
  public Paging.Page<Map<String, Object>> list(AdminContext ctx, long customerId, Integer size, String after, String span, String from, String to, String type,
      String status, String q) {
    checkVisible(ctx, customerId, "GET /api/admin/customers/{id}/transfers");
    DayRange range = DayRange.of(span, from, to, clock);
    boolean all = span != null && DayRange.ALL.equalsIgnoreCase(span.strip());
    boolean kh15 = ctx.has("KH-15");
    Paging p = Paging.of(size, after);
    List<Object> ownArgs = new ArrayList<>(List.of(customerId));
    String own = " WHERE f.customer_id = ? AND f.type IN " + TYPES + filters(type, status, q, kh15, ownArgs);
    List<Object> base = new ArrayList<>(ownArgs);
    // "全部"：没结束的单不限 12 个月（处理中 / 待人工一条都不能藏）；结束了的仍是最近 12 个月
    String where = own + (all ? " AND (f.status IN " + RUNNING + " OR (1 = 1" + range.sql("f.created_at") + "))" : range.sql("f.created_at"));
    base.addAll(range.args());
    Map<String, Object> agg = jdbc.queryForMap("SELECT COUNT(*) AS n, COALESCE(SUM(f.amount), 0) AS amount,"
        + " COALESCE(SUM(f.status IN " + FAILED + "), 0) AS failed FROM fund_tx f" + where, base.toArray());
    // 处理中 / 状态不明不跟时间段走；早于所选时间段的没结束的单另报（olderOpen）
    long running = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx f" + own + " AND f.status IN " + RUNNING, Long.class, ownArgs.toArray());
    List<Object> olderArgs = new ArrayList<>(ownArgs);
    olderArgs.add(range.startUtc());
    long olderOpen = all || range.from() == null ? 0L
        : jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx f" + own + " AND f.status IN " + RUNNING + " AND f.created_at < ?", Long.class, olderArgs.toArray());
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
    debtRepaid(items, customerId);
    Map<String, Object> stats = new LinkedHashMap<>();
    stats.put("count", ((Number) agg.get("n")).longValue());
    stats.put("amount", agg.get("amount"));
    stats.put("running", running);
    stats.put("olderOpen", olderOpen);
    stats.put("failed", ((Number) agg.get("failed")).longValue());
    return new Paging.Page<>(items, ((Number) agg.get("n")).longValue(), p.size(), next, DayRange.withRange(stats, range));
  }

  /** 类型、状态、关键字筛选拼成 SQL 片段，参数加进 args；不认的类型、状态 400 */
  static String filters(String type, String status, String q, boolean kh15, List<Object> args) {
    StringBuilder sql = new StringBuilder();
    if (type != null && !type.isBlank()) {
      if (!KINDS.contains(type.strip())) throw new BizException(400, "BAD_TYPE", "类型只能是钱包 → MT5、MT5 → 钱包、账号互转");
      sql.append(" AND f.type = ?");
      args.add(type.strip());
    }
    if (status != null && !status.isBlank()) {
      if (!STATUSES.contains(status.strip())) throw new BizException(400, "BAD_STATUS", "没有这个状态");
      sql.append(" AND f.status = ?");
      args.add(status.strip());
    }
    String k = withoutPrefix(q);
    if (!k.isEmpty()) {
      if (k.length() > Q_MAX) throw new BizException(400, "Q_TOO_LONG", "关键字最长 " + Q_MAX + " 个字符");
      String no = k.toUpperCase(java.util.Locale.ROOT);
      sql.append(" AND (f.tx_no = ? OR EXISTS (SELECT 1 FROM fund_tx s WHERE s.parent_tx_id = f.id AND s.tx_no = ?)");
      args.add(no);
      args.add(no);
      if (kh15 && k.matches("[0-9]{1,18}")) {
        sql.append(" OR f.login = ? OR f.to_login = ?");
        args.add(Long.parseLong(k));
        args.add(Long.parseLong(k));
      }
      sql.append(")");
    }
    return sql.toString();
  }

  /**
   * 单号的写法统一（#294 审查 🟡5，crm-a-batch#2#5）：去首尾空白、去掉 MT5 备注里的 {@code CRM#} 前缀（不分大小写）或单独的 {@code #}，再去空白。
   * 列表关键字 {@code q} 和按单号看详情 {@code /no/{txNo}}（{@code CRM%23单号}）都经这里，两处口径一致
   */
  static String withoutPrefix(String raw) {
    String k = raw == null ? "" : raw.strip();
    if (k.regionMatches(true, 0, "CRM#", 0, 4)) k = k.substring(4).strip();
    if (k.startsWith("#")) k = k.substring(1).strip();
    return k;
  }

  /**
   * 互转"部分完成·已归还欠款"：第 1 段到钱包时先还掉的欠款（遗留资金 B6-11c ⑥，06-3 的 6.11 "先还了欠款 {y}"）。fund_tx 上没有这个数，
   * 从钱包流水取：第 1 段子单的流水欠款减少的合计（{@code before_debt − after_debt}）。别的状态不放这个字段
   */
  private void debtRepaid(List<Map<String, Object>> rows, long customerId) {
    // 一页一次查（#294 审查 🟡6，crm-a-batch#2#5：以前每行一句，N+1）：按父单分组合计；没有流水的父单记 0（同以前 COALESCE）
    List<Long> ids = new ArrayList<>();
    for (Map<String, Object> m : rows) {
      if ("PARTIAL_DEBT_REPAID".equals(m.get("status")) && "TRANSFER_PARENT".equals(m.get("type"))) ids.add(((Number) m.get("id")).longValue());
    }
    if (ids.isEmpty()) return;
    Map<Long, java.math.BigDecimal> sums = new java.util.HashMap<>();
    List<Object> args = new ArrayList<>();
    args.add(customerId);
    args.add(customerId);
    args.addAll(ids);
    jdbc.query("SELECT s.parent_tx_id, SUM(l.before_debt - l.after_debt) FROM wallet_ledger l JOIN fund_tx s ON s.id = l.fund_tx_id"
            + " WHERE l.wallet_id IN (SELECT w.id FROM wallet w WHERE w.customer_id = ?) AND s.customer_id = ? AND s.leg = 1"
            + " AND s.parent_tx_id IN (" + String.join(",", java.util.Collections.nCopies(ids.size(), "?")) + ") GROUP BY s.parent_tx_id",
        rs -> {
          sums.put(rs.getLong(1), rs.getBigDecimal(2));
        }, args.toArray());
    for (Map<String, Object> m : rows) {
      if (!ids.contains(((Number) m.get("id")).longValue())) continue;
      java.math.BigDecimal v = sums.get(((Number) m.get("id")).longValue());
      m.put("debtRepaid", v == null ? java.math.BigDecimal.ZERO : v);
    }
  }

  /** 财务人工标完成 / 标失败的最近一次：时间、经办人、原因（R-06-26"人工处理人和原因"；遗留资金 B6-11c ②）；没有回空 */
  private Map<String, Object> manual(long txId) {
    Map<String, Object> best = null;
    for (String action : MANUAL_ACTIONS) {
      Map<String, Object> m = auditQuery.latest("fund_tx", String.valueOf(txId), action).orElse(null);
      if (m == null) continue;
      if (best == null || String.valueOf(m.get("at")).compareTo(String.valueOf(best.get("at"))) > 0) {
        best = new LinkedHashMap<>(m);
        best.put("action", action.equals(MANUAL_ACTIONS.get(0)) ? "DONE" : "FAILED");
      }
    }
    return best;
  }

  /**
   * 按单号看详情（R-06-26"网址带单号，可以发给同事"）：单号是这位客户的划转单或互转父单 → 同 {@link #detail}；是互转子单 → 打开它的父单；
   * 别的（不存在、别的客户的）按 {@link #detail} 的口径 404（范围外的记越权）
   */
  public Map<String, Object> detailByNo(AdminContext ctx, long customerId, String txNo) {
    checkVisible(ctx, customerId, "GET /api/admin/customers/{id}/transfers/no/{txNo}");
    // 和列表关键字同一口径：认 CRM#单号 / #单号（#294 审查 🟡5，crm-a-batch#2#5）
    String no = withoutPrefix(txNo).toUpperCase(java.util.Locale.ROOT);
    List<Long> id = no.isEmpty() || no.length() > Q_MAX ? List.of()
        : jdbc.queryForList("SELECT COALESCE(CASE WHEN f.type = 'TRANSFER_CHILD' THEN f.parent_tx_id END, f.id) FROM fund_tx f WHERE f.tx_no = ?"
            + " AND f.type IN ('WALLET_TO_MT5','MT5_TO_WALLET','TRANSFER_PARENT','TRANSFER_CHILD')", Long.class, no);
    if (id.isEmpty()) throw new BizException(404, FundTxService.FUND_TX_NOT_FOUND, "资金单不存在");
    return detail(ctx, customerId, id.get(0));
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
    m.put("manual", manual(txId));
    debtRepaid(List.of(m), customerId);
    if ("TRANSFER_PARENT".equals(m.get("type"))) {
      List<Map<String, Object>> children = jdbc.query("SELECT " + COLS + " FROM fund_tx f WHERE f.parent_tx_id = ? AND f.customer_id = ? ORDER BY f.leg, f.id",
          (rs, i) -> row(rs, ctx.has("KH-15")), txId, customerId);
      // 互转的人工处理在子单上（AccountTransferService），父单详情里每张子单各带自己的
      children.forEach(c -> c.put("manual", manual(((Number) c.get("id")).longValue())));
      m.put("children", children);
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
    m.put("reason", app.crm.common.text.WalletMask.mask(rs.getString("reason"))); // LB-11 原因里的钱包地址前 6 后 4（全站一个打码函数）
    LocalDateTime created = rs.getObject("created_at", LocalDateTime.class);
    m.put("at", created == null ? null : ServerTime.toWall(created.toInstant(ZoneOffset.UTC)).format(WALL));
    // 悬停看本地时间（R-06-24"悬停看本地时间"；遗留资金 B6-11c ⑦）：给 UTC 时刻，前端按浏览器时区换
    m.put("atUtc", created == null ? null : created.toInstant(ZoneOffset.UTC).toString());
    return m;
  }
}
