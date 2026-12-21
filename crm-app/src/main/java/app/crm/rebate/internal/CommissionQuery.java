package app.crm.rebate.internal;

import app.crm.common.error.BizException;
import app.crm.common.web.Paging;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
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

  CommissionQuery(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /** 筛选：服务器日 [from, to]（yyyy-MM-dd，两头都含）、交易账号、MT5 成交号、IB 客户号；都可空 */
  public record Filter(String from, String to, Long login, Long deal, String ibNo) {}

  public Paging.Page<Map<String, Object>> items(Filter f, Integer size, String after) {
    Paging pg = Paging.of(size, after);
    StringBuilder where = new StringBuilder(" WHERE 1 = 1");
    List<Object> args = new ArrayList<>();
    LocalDate from = day(f.from(), "from");
    LocalDate to = day(f.to(), "to");
    if (from != null) {
      where.append(" AND i.server_day >= ?");
      args.add(from);
    }
    if (to != null) {
      where.append(" AND i.server_day <= ?");
      args.add(to);
    }
    if (f.login() != null) {
      where.append(" AND i.login = ?");
      args.add(f.login());
    }
    if (f.deal() != null) {
      where.append(" AND i.deal = ?");
      args.add(f.deal());
    }
    if (f.ibNo() != null && !f.ibNo().isBlank()) {
      var no = app.crm.customer.api.CustomerNo.normalize(f.ibNo());
      if (no.isEmpty()) return new Paging.Page<>(List.of(), 0, pg.size(), null, stats(0, 0, BigDecimal.ZERO));
      where.append(" AND c.customer_no = ?");
      args.add(no.get());
    }
    String base = " FROM commission_item i JOIN ib_node n ON n.id = i.ib_id JOIN customer c ON c.id = n.customer_id" + where;
    List<Object> statArgs = new ArrayList<>(args);
    Map<String, Object> agg = jdbc.queryForMap("SELECT COUNT(*) AS cnt, COUNT(DISTINCT i.deal) AS deals, COALESCE(SUM(i.amount), 0) AS amount" + base,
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
    return new Paging.Page<>(items, total, pg.size(), next, stats(total, ((Number) agg.get("deals")).longValue(), (BigDecimal) agg.get("amount")));
  }

  private static Map<String, Object> stats(long items, long deals, BigDecimal amount) {
    Map<String, Object> s = new LinkedHashMap<>();
    s.put("items", items);
    s.put("deals", deals);
    s.put("amount", amount.setScale(2).toPlainString());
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
