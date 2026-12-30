package app.crm.rebate.internal;

import app.crm.common.web.Paging;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 后台"佣金与日结 › 佣金明细"列表（第 5 批 B5-2；任务书 -3 B5-2"接口写死" {@code GET /api/admin/commission/items}）。
 * 按成交时刻倒序、游标翻页；统计卡 = 当前筛选的合计（AC-34-55），金额以字符串给（两位小数，前端加千分位，不经浮点）。
 */
@Service
public class CommissionQuery {
  static final Paging.CursorCols CURSOR = new Paging.CursorCols("commission_item", "i", "time_utc", "id");
  private static final BigDecimal LOT = BigDecimal.valueOf(10_000);

  private final JdbcTemplate jdbc;
  private final java.time.Clock clock;

  CommissionQuery(JdbcTemplate jdbc, java.time.Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  /**
   * 筛选：成交时间段（第 6 批 B6-9c，LB-2 / AC-35-06 L5：span = all / today / 7d / 30d，或自定义服务器日 from / to，最长 12 个月；
   * 都不给就不按时间筛——"前端显式发"，页面总发、默认近 30 天）、交易账号、MT5 成交号、IB 客户号；都可空
   */
  public record Filter(String span, String from, String to, Long login, Long deal, String ibNo, boolean unconfigured) {
    public Filter(String from, String to, Long login, Long deal, String ibNo) {
      this(null, from, to, login, deal, ibNo, false);
    }

    public Filter(String span, String from, String to, Long login, Long deal, String ibNo) {
      this(span, from, to, login, deal, ibNo, false);
    }
  }

  /**
   * 时间按成交时刻 {@code i.time_utc}（服务器日的起止换成 UTC，和原来按 server_day 两头都含一样），
   * EXPLAIN 实测（测试库 11.5 万条，2026-12-22）：列表和统计都走 {@code idx_commission_item_time (time_utc, id)}（range；列表倒序读索引，不 filesort）。
   */
  public Paging.Page<Map<String, Object>> items(Filter f, Integer size, String after) {
    Paging pg = Paging.of(size, after);
    StringBuilder where = new StringBuilder(" WHERE 1 = 1");
    List<Object> args = new ArrayList<>();
    app.crm.common.web.DayRange range = app.crm.common.web.DayRange.ofOptional(f.span(), f.from(), f.to(), clock);
    if (range != null) {
      where.append(range.sql("i.time_utc"));
      args.addAll(range.args());
    }
    if (f.login() != null) {
      where.append(" AND i.login = ?");
      args.add(f.login());
    }
    if (f.deal() != null) {
      where.append(" AND i.deal = ?");
      args.add(f.deal());
    }
    // crm-proto-gap-2 H10：「未配返佣」标签只列成交时用户组 / 产品还没配返佣的明细（reason = UNCONFIGURED，记 0、不补发）
    if (f.unconfigured()) where.append(" AND i.reason = 'UNCONFIGURED'");
    if (f.ibNo() != null && !f.ibNo().isBlank()) {
      var no = app.crm.customer.api.CustomerNo.normalize(f.ibNo());
      if (no.isEmpty()) return new Paging.Page<>(List.of(), 0, pg.size(), null, app.crm.common.web.DayRange.withRange(stats(0, 0, BigDecimal.ZERO, 0, 0), range));
      where.append(" AND c.customer_no = ?");
      args.add(no.get());
    }
    String base = " FROM commission_item i JOIN ib_node n ON n.id = i.ib_id JOIN customer c ON c.id = n.customer_id" + where;
    List<Object> statArgs = new ArrayList<>(args);
    Map<String, Object> agg = jdbc.queryForMap("SELECT COUNT(*) AS cnt, COUNT(DISTINCT i.deal) AS deals, COALESCE(SUM(i.amount), 0) AS amount,"
        + " COUNT(DISTINCT CASE WHEN i.reason = 'UNCONFIGURED' THEN i.deal END) AS unconfigured" + base, statArgs.toArray());
    // 手数合计（H10，原型 commission）：按成交算，一笔成交不管分给几层 IB 只算一次（同一笔的每层明细手数一样，取最大的那条）
    Long volRaw = jdbc.queryForObject("SELECT COALESCE(SUM(v), 0) FROM (SELECT MAX(i.volume_raw) AS v" + base + " GROUP BY i.deal) d", Long.class,
        statArgs.toArray());
    List<Object> pageArgs = new ArrayList<>(args);
    String keyset = pg.keyset(CURSOR, false, pageArgs);
    pageArgs.add(pg.fetch());
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT i.id, i.deal, i.login, i.ib_id, i.layer, c.customer_no, c.name, i.group_name, i.symbol_group, i.symbol,"
        + " i.volume_raw, i.rate_per_lot, i.amount, i.reason, i.status, i.server_day, i.time_utc" + base + keyset + " ORDER BY i.time_utc DESC, i.id DESC LIMIT ?",
        pageArgs.toArray());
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
      m.put("deal", ((Number) r.get("deal")).longValue());
      m.put("login", ((Number) r.get("login")).longValue());
      m.put("timeUtc", String.valueOf(r.get("time_utc")));
      // T-12（B5-5）：夏令时结束那一小时的成交，另给服务器时间和 GMT 偏移，页面在时间旁标（GMT+3）/（GMT+2）分清第几遍；别的时候为空
      java.time.Instant t = ((LocalDateTime) r.get("time_utc")).toInstant(java.time.ZoneOffset.UTC);
      boolean dst = app.crm.common.time.ServerTime.inDstEndHour(t);
      m.put("dstServerTime", dst ? app.crm.common.time.ServerTime.toWall(t).toString() : null);
      m.put("dstGmt", dst ? app.crm.common.time.ServerTime.offsetHours(t) : null);
      m.put("serverDay", String.valueOf(r.get("server_day")));
      m.put("ibId", ((Number) r.get("ib_id")).longValue());
      m.put("ibNo", r.get("customer_no"));
      m.put("ibName", r.get("name"));
      m.put("layer", ((Number) r.get("layer")).intValue());
      m.put("group", r.get("group_name"));
      m.put("symbolGroup", r.get("symbol_group"));
      m.put("symbol", r.get("symbol"));
      m.put("lots", new BigDecimal(((Number) r.get("volume_raw")).longValue()).divide(LOT).stripTrailingZeros().toPlainString());
      m.put("rate", ((BigDecimal) r.get("rate_per_lot")).toPlainString());
      m.put("amount", ((BigDecimal) r.get("amount")).toPlainString());
      m.put("reason", r.get("reason"));
      m.put("status", r.get("status"));
      items.add(m);
    }
    long total = ((Number) agg.get("cnt")).longValue();
    return new Paging.Page<>(items, total, pg.size(), next,
        app.crm.common.web.DayRange.withRange(stats(total, ((Number) agg.get("deals")).longValue(), (BigDecimal) agg.get("amount"),
            volRaw == null ? 0 : volRaw, ((Number) agg.get("unconfigured")).longValue()), range));
  }

  /** 统计卡：明细条数、成交笔数、佣金合计；H10 加手数合计（两位小数，按成交算一次）、未配返佣的成交笔数 */
  private static Map<String, Object> stats(long items, long deals, BigDecimal amount, long volumeRaw, long unconfigured) {
    Map<String, Object> s = new LinkedHashMap<>();
    s.put("items", items);
    s.put("deals", deals);
    s.put("amount", amount.setScale(2).toPlainString());
    s.put("lots", BigDecimal.valueOf(volumeRaw).divide(LOT, 2, java.math.RoundingMode.HALF_UP).toPlainString());
    s.put("unconfigured", unconfigured);
    return s;
  }
}
