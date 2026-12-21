package app.crm.rebate.internal;

import app.crm.common.error.BizException;
import app.crm.common.web.Paging;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import app.crm.rebate.api.SettlementOps;
import app.crm.risk.api.Restrictions;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 日结单和 IB 门户佣金的读（第 5 批 B5-3；任务书 -4 B5-3"接口写死"）：
 * <ul>
 *   <li>后台"佣金与日结 › 日结单" {@code GET /api/admin/commission/settlements}：按日结时刻倒序、游标翻页，统计卡 = 当前筛选合计；</li>
 *   <li>门户"佣金" {@code GET /api/portal/ib/commission-summary}（待结算、佣金钱包余额、冻结、可提）和本人的佣金明细（每行只有自己那一层的金额，AC-11-57）。</li>
 * </ul>
 * 金额以字符串给（两位小数，不经浮点）。门户回应不放自增 id（C162 编号泄露契约）。
 */
@Service
public class SettlementQuery {
  static final Paging.CursorCols CURSOR = new Paging.CursorCols("settlement", "s", "settled_at_utc", "id");
  static final Paging.CursorCols ITEM_CURSOR = new Paging.CursorCols("commission_item", "i", "time_utc", "id");
  static final Set<String> STATUSES = Set.of(SettlementOps.CREDITED, SettlementOps.FROZEN);
  private static final BigDecimal LOT = BigDecimal.valueOf(10_000);

  private final JdbcTemplate jdbc;
  private final WalletOps wallets;
  private final Restrictions restrictions;

  SettlementQuery(JdbcTemplate jdbc, WalletOps wallets, Restrictions restrictions) {
    this.jdbc = jdbc;
    this.wallets = wallets;
    this.restrictions = restrictions;
  }

  /** 筛选：服务器日 [from, to]（yyyy-MM-dd，两头都含）、IB 客户号、状态；都可空 */
  public record Filter(String from, String to, String ibNo, String status) {}

  public Paging.Page<Map<String, Object>> settlements(Filter f, Integer size, String after) {
    Paging pg = Paging.of(size, after);
    StringBuilder where = new StringBuilder(" WHERE 1 = 1");
    List<Object> args = new ArrayList<>();
    LocalDate from = day(f.from(), "from");
    LocalDate to = day(f.to(), "to");
    if (from != null) {
      where.append(" AND s.server_day >= ?");
      args.add(from);
    }
    if (to != null) {
      where.append(" AND s.server_day <= ?");
      args.add(to);
    }
    if (f.status() != null && !f.status().isBlank()) {
      if (!STATUSES.contains(f.status())) throw new BizException(400, "BAD_FILTER", "没有这种日结单状态");
      where.append(" AND s.status = ?");
      args.add(f.status());
    }
    if (f.ibNo() != null && !f.ibNo().isBlank()) {
      var no = app.crm.customer.api.CustomerNo.normalize(f.ibNo());
      if (no.isEmpty()) return new Paging.Page<>(List.of(), 0, pg.size(), null, stats(0, BigDecimal.ZERO, 0));
      where.append(" AND c.customer_no = ?");
      args.add(no.get());
    }
    String base = " FROM settlement s JOIN customer c ON c.id = s.customer_id" + where;
    Map<String, Object> agg = jdbc.queryForMap("SELECT COUNT(*) AS cnt, COALESCE(SUM(s.amount), 0) AS amount, COALESCE(SUM(s.status = 'FROZEN'), 0) AS frozen" + base,
        args.toArray());
    List<Object> pageArgs = new ArrayList<>(args);
    String keyset = pg.keyset(CURSOR, false, pageArgs);
    pageArgs.add(pg.fetch());
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT s.id, s.ib_id, s.server_day, s.status, s.item_count, s.deal_count, s.volume_raw, s.amount, s.late_deal_count,"
        + " s.repaid, s.settled_at_utc, s.credited_at_utc, c.customer_no, c.name, (SELECT f.tx_no FROM fund_tx f WHERE f.id = s.fund_tx_id) AS tx_no" + base + keyset
        + " ORDER BY s.settled_at_utc DESC, s.id DESC LIMIT ?", pageArgs.toArray());
    List<Map<String, Object>> items = new ArrayList<>();
    String next = null;
    for (int k = 0; k < rows.size(); k++) {
      Map<String, Object> r = rows.get(k);
      if (k == pg.size()) {
        Map<String, Object> last = rows.get(k - 1);
        next = new Paging.Cursor((LocalDateTime) last.get("settled_at_utc"), ((Number) last.get("id")).longValue()).encode();
        break;
      }
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("id", ((Number) r.get("id")).longValue());
      m.put("serverDay", String.valueOf(r.get("server_day")));
      m.put("ibId", ((Number) r.get("ib_id")).longValue());
      m.put("ibNo", r.get("customer_no"));
      m.put("ibName", r.get("name"));
      m.put("status", r.get("status"));
      m.put("items", ((Number) r.get("item_count")).intValue());
      m.put("deals", ((Number) r.get("deal_count")).intValue());
      m.put("lots", lots(((Number) r.get("volume_raw")).longValue()));
      m.put("amount", ((BigDecimal) r.get("amount")).toPlainString());
      m.put("lateDeals", ((Number) r.get("late_deal_count")).intValue());
      m.put("repaid", ((BigDecimal) r.get("repaid")).toPlainString());
      m.put("fundTxNo", r.get("tx_no"));
      m.put("settledAtUtc", String.valueOf(r.get("settled_at_utc")));
      items.add(m);
    }
    long total = ((Number) agg.get("cnt")).longValue();
    return new Paging.Page<>(items, total, pg.size(), next, stats(total, (BigDecimal) agg.get("amount"), ((Number) agg.get("frozen")).longValue()));
  }

  // ------------------------------------------------------------------ 门户

  /** 门户"佣金"卡片：待结算、佣金钱包余额、冻结（提佣在审）、可提、佣金是否被冻结、已冻结的日结单合计 */
  public Map<String, Object> summary(long customerId) {
    long ib = ibOf(customerId);
    BigDecimal pending = jdbc.queryForObject("SELECT COALESCE(SUM(amount), 0) FROM commission_item WHERE ib_id = ? AND status = 'PENDING'", BigDecimal.class, ib);
    BigDecimal frozenSettled = jdbc.queryForObject("SELECT COALESCE(SUM(amount), 0) FROM settlement WHERE ib_id = ? AND status = 'FROZEN'", BigDecimal.class, ib);
    BigDecimal balance = BigDecimal.ZERO;
    BigDecimal frozen = BigDecimal.ZERO;
    BigDecimal debt = BigDecimal.ZERO;
    try {
      WalletOps.State w = wallets.read(customerId, Wallets.COMMISSION);
      balance = w.balance();
      frozen = w.frozen();
      debt = w.debt();
    } catch (BizException e) {
      if (!WalletOps.WALLET_NOT_FOUND.equals(e.code())) throw e;
    }
    boolean commissionFrozen = restrictions.active(customerId, Restrictions.COMMISSION_FREEZE);
    BigDecimal available = commissionFrozen ? BigDecimal.ZERO : balance.subtract(frozen).max(BigDecimal.ZERO);
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("pending", money(pending));
    m.put("balance", money(balance));
    m.put("frozen", money(frozen));
    m.put("debt", money(debt));
    m.put("available", money(available));
    m.put("commissionFrozen", commissionFrozen);
    m.put("frozenSettlements", money(frozenSettled));
    return m;
  }

  /** 门户本人的佣金明细（只有自己那一层，按成交时刻倒序、游标翻页）；交易账号只露头两位和末两位（B5-10 名下客户另做打码规则前的默认） */
  public Paging.Page<Map<String, Object>> myItems(long customerId, Integer size, String after) {
    long ib = ibOf(customerId);
    Paging pg = Paging.of(size, after);
    List<Object> args = new ArrayList<>();
    args.add(ib);
    String base = " FROM commission_item i WHERE i.ib_id = ?";
    long total = jdbc.queryForObject("SELECT COUNT(*)" + base, Long.class, ib);
    String keyset = pg.keyset(ITEM_CURSOR, false, args);
    args.add(pg.fetch());
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT i.id, i.login, i.symbol, i.volume_raw, i.rate_per_lot, i.amount, i.status, i.server_day, i.settle_day, i.time_utc"
        + base + keyset + " ORDER BY i.time_utc DESC, i.id DESC LIMIT ?", args.toArray());
    List<Map<String, Object>> items = new ArrayList<>();
    String next = null;
    for (int k = 0; k < rows.size(); k++) {
      Map<String, Object> r = rows.get(k);
      if (k == pg.size()) {
        Map<String, Object> last = rows.get(k - 1);
        next = new Paging.Cursor((LocalDateTime) last.get("time_utc"), ((Number) last.get("id")).longValue()).encode();
        break;
      }
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("timeUtc", String.valueOf(r.get("time_utc")));
      m.put("serverDay", String.valueOf(r.get("server_day")));
      m.put("settleDay", String.valueOf(r.get("settle_day")));
      m.put("login", mask(String.valueOf(((Number) r.get("login")).longValue())));
      m.put("symbol", r.get("symbol"));
      m.put("lots", lots(((Number) r.get("volume_raw")).longValue()));
      m.put("rate", ((BigDecimal) r.get("rate_per_lot")).toPlainString());
      m.put("amount", ((BigDecimal) r.get("amount")).toPlainString());
      m.put("status", r.get("status"));
      items.add(m);
    }
    return new Paging.Page<>(items, total, pg.size(), next, Map.of());
  }

  private long ibOf(long customerId) {
    List<Long> ib = jdbc.queryForList("SELECT id FROM ib_node WHERE customer_id = ?", Long.class, customerId);
    if (ib.isEmpty()) throw new BizException(404, "NOT_IB", "你还不是 IB");
    return ib.get(0);
  }

  static String mask(String login) {
    if (login.length() <= 4) return "*".repeat(login.length());
    return login.substring(0, 2) + "*".repeat(login.length() - 4) + login.substring(login.length() - 2);
  }

  private static String lots(long volumeRaw) {
    return new BigDecimal(volumeRaw).divide(LOT).setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
  }

  private static String money(BigDecimal v) {
    return v.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
  }

  private static Map<String, Object> stats(long count, BigDecimal amount, long frozen) {
    Map<String, Object> s = new LinkedHashMap<>();
    s.put("settlements", count);
    s.put("amount", amount.setScale(2).toPlainString());
    s.put("frozen", frozen);
    return s;
  }

  private static LocalDate day(String s, String name) {
    if (s == null || s.isBlank()) return null;
    try {
      return LocalDate.parse(s.strip());
    } catch (DateTimeParseException e) {
      throw new BizException(400, "BAD_DATE", "日期格式不对（" + name + "，要 yyyy-MM-dd）");
    }
  }
}
