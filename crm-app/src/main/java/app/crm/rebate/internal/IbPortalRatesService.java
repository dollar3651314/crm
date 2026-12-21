package app.crm.rebate.internal;

import app.crm.common.error.BizException;
import app.crm.customer.api.MaskedName;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * IB 门户"我每手拿多少"（第 5 批 B5-10；R-07-16、FL-Q2、AC-07-57、AC-17-53；接口写死 {@code GET /api/portal/ib/rates}）。
 *
 * <p>只给<b>自己</b>每手拿多少（{@code chain_quota.ib_id} = 自己的那几格），不给上级、下级拿多少。两类栏：
 * "直属客户" = 以自己为链底的那条链的当前生效版本；每个直属下级 X 一栏"经 X 的客户" = 以 X 为链底的链里自己那一格
 * （X 下面更深的链另有版本，门户只按直属下级这一条显示，见 PR 待统一修复）。行 = 当前方案生效版本的格子（{@code plan_rule}）
 * 并上链里填了的格子；一格没填 → {@code null}（页面写"未配置，成交记 0"）。
 *
 * <p>不给下级是否被冻结佣金（R-17-06）；不给自增 id、单号；用户组换成我方账号类型名（门户不出现 MT5 组名）；直属下级只给打码名。
 * 不是 IB 回 404 NOT_IB。全是普通读、不进事务。
 */
@Service
public class IbPortalRatesService {
  private final JdbcTemplate jdbc;

  public IbPortalRatesService(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  record Cell(String group, String symbolGroup, String symbol) {}

  public Map<String, Object> rates(long customerId) {
    List<Long> nodes = jdbc.queryForList("SELECT id FROM ib_node WHERE customer_id = ? AND status = 'ACTIVE'", Long.class, customerId);
    if (nodes.isEmpty()) throw new BizException(404, "NOT_IB", "你还不是 IB");
    long me = nodes.get(0);

    // 栏：直属 + 每个直属下级（当前上级是自己的有效 IB，按编号）
    List<Map<String, Object>> columns = new ArrayList<>();
    List<Long> bottoms = new ArrayList<>();
    columns.add(column("DIRECT", null));
    bottoms.add(me);
    jdbc.query("SELECT n.id, c.name, c.email FROM ib_node n JOIN customer c ON c.id = n.customer_id WHERE n.parent_ib_id = ? AND n.status = 'ACTIVE' ORDER BY n.id",
        rs -> {
          columns.add(column("VIA", MaskedName.of(rs.getString("name"), rs.getString("email"))));
          bottoms.add(rs.getLong("id"));
        }, me);

    // 每栏：链底的当前生效版本里自己那几格
    Map<Cell, BigDecimal[]> grid = new LinkedHashMap<>();
    Map<String, Object> version = null;
    for (int i = 0; i < bottoms.size(); i++) {
      List<Map<String, Object>> cv = jdbc.queryForList("SELECT id, version_no, effective_from_server FROM chain_quota_version"
          + " WHERE bottom_ib_id = ? AND status = 'ACTIVE' ORDER BY id DESC LIMIT 1", bottoms.get(i));
      if (cv.isEmpty()) continue;
      if (i == 0) {
        version = new LinkedHashMap<>();
        version.put("chainVersion", ((Number) cv.get(0).get("version_no")).intValue());
        LocalDateTime from = (LocalDateTime) cv.get(0).get("effective_from_server");
        version.put("effectiveFrom", from == null ? null : from.withNano(0).toString().replace('T', ' '));
      }
      final int col = i;
      jdbc.query("SELECT group_name, symbol_group, symbol, rate_per_lot FROM chain_quota WHERE chain_version_id = ? AND ib_id = ?", rs -> {
        Cell c = new Cell(rs.getString("group_name"), rs.getString("symbol_group"), rs.getString("symbol"));
        grid.computeIfAbsent(c, k -> new BigDecimal[bottoms.size()])[col] = rs.getBigDecimal("rate_per_lot");
      }, ((Number) cv.get(0).get("id")).longValue(), me);
    }

    // 当前方案和它生效版本的格子（没填的格子也列出来，写"未配置"）
    List<Map<String, Object>> plan = jdbc.queryForList("SELECT p.id, p.name FROM ib_plan_binding b JOIN rebate_plan p ON p.id = b.plan_id"
        + " WHERE b.ib_id = ? AND b.effective_to_mt5_utc IS NULL ORDER BY b.id DESC LIMIT 1", me);
    String planName = null;
    if (!plan.isEmpty()) {
      planName = (String) plan.get(0).get("name");
      jdbc.query("SELECT r.group_name, r.symbol_group, r.symbol FROM plan_rule r JOIN plan_version v ON v.id = r.plan_version_id"
          + " WHERE v.plan_id = ? AND v.status = 'ACTIVE' ORDER BY r.group_name, r.symbol_group, r.symbol", rs -> {
            grid.computeIfAbsent(new Cell(rs.getString("group_name"), rs.getString("symbol_group"), rs.getString("symbol")), k -> new BigDecimal[bottoms.size()]);
          }, ((Number) plan.get(0).get("id")).longValue());
    }

    Map<String, String[]> types = new HashMap<>();
    jdbc.query("SELECT mt_group, code, name_zh, name_en FROM mt_account_type ORDER BY sort, code", rs -> {
      types.putIfAbsent(rs.getString("mt_group"), new String[] {rs.getString("code"), rs.getString("name_zh"), rs.getString("name_en")});
    });
    List<Map<String, Object>> rows = new ArrayList<>();
    for (Map.Entry<Cell, BigDecimal[]> e : grid.entrySet()) {
      Cell c = e.getKey();
      String[] t = types.get(c.group());
      Map<String, Object> r = new LinkedHashMap<>();
      r.put("typeZh", t == null ? null : t[1]);
      r.put("typeEn", t == null ? null : t[2]);
      r.put("product", c.symbol().isEmpty() ? c.symbolGroup() : c.symbol());
      r.put("single", !c.symbol().isEmpty());
      List<String> rates = new ArrayList<>();
      for (BigDecimal v : e.getValue()) rates.add(v == null ? null : v.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString());
      r.put("rates", rates);
      rows.add(r);
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("plan", planName);
    out.put("version", version);
    out.put("columns", columns);
    out.put("rows", rows);
    return out;
  }

  private static Map<String, Object> column(String kind, String via) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("kind", kind);
    m.put("via", via);
    return m;
  }
}
