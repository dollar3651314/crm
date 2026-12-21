package app.crm.rebate.internal;

import app.crm.admin.api.AdminContext;
import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.web.Paging;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * "跳过·数据不完整"的成交：列表和重新计算（第 5 批 B5-5；R-11-19、AC-11-64；任务书 -5 B5-5"接口写死"
 * {@code GET /api/admin/commission/skipped-deals}、{@code POST /api/admin/commission/deals/{deal}/recalc}）。
 * 重新计算 = FY-07（★ 高危）：二次确认 + 原因必填 + 审计（和计算同一事务）。结果按 {@link CommissionCalcService.Recalc} 一一对应，
 * 只有真算完才回 200（B191：重试失败、别人刚算过都不报成成功）。
 */
@Service
public class CommissionRecalc {
  private static final BigDecimal LOT = BigDecimal.valueOf(10_000);
  private static final java.util.regex.Pattern AFTER = java.util.regex.Pattern.compile("\\d{1,18}");

  private final JdbcTemplate jdbc;
  private final CommissionCalcService calc;
  private final Audit audit;

  CommissionRecalc(JdbcTemplate jdbc, CommissionCalcService calc, Audit audit) {
    this.jdbc = jdbc;
    this.calc = calc;
    this.audit = audit;
  }

  /**
   * 跳过·数据不完整的成交，按 deal 号倒序（MT5 成交号按产生顺序递增 ≈ 成交时刻倒序）、游标 = 上一页最后一个 deal 号。
   * 不用 {@code Paging.Cursor}：`deal_calc.time_utc` 是 DATETIME（秒），时间游标要求 DATETIME(3)（`CursorColumnsTest`）。
   */
  public Paging.Page<Map<String, Object>> skipped(Long login, Integer size, String after) {
    Paging pg = Paging.of(size, null);
    Long afterDeal = null;
    if (after != null && !after.isBlank()) {
      if (!AFTER.matcher(after.strip()).matches()) throw new BizException(400, "BAD_PAGE", "翻页位置不合法");
      afterDeal = Long.parseLong(after.strip());
    }
    String where = " WHERE k.calc_status = 'SKIPPED_INCOMPLETE'" + (login == null ? "" : " AND d.login = ?");
    List<Object> args = new ArrayList<>();
    if (login != null) args.add(login);
    String base = " FROM deal_calc k JOIN deal_copy d ON d.deal = k.deal" + where;
    Long total = jdbc.queryForObject("SELECT COUNT(*)" + base, Long.class, args.toArray());
    List<Object> pageArgs = new ArrayList<>(args);
    String keyset = "";
    if (afterDeal != null) {
      keyset = " AND k.deal < ?";
      pageArgs.add(afterDeal);
    }
    pageArgs.add(pg.fetch());
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT k.deal, k.time_utc, d.login, d.symbol, d.volume_raw, d.volume_closed_raw, d.entry, d.server_day,"
        + " d.time_server, d.server_offset, d.pass_basis" + base + keyset + " ORDER BY k.deal DESC LIMIT ?", pageArgs.toArray());
    List<Map<String, Object>> items = new ArrayList<>();
    String next = null;
    for (int i = 0; i < rows.size(); i++) {
      Map<String, Object> r = rows.get(i);
      if (i == pg.size()) {
        Map<String, Object> last = rows.get(i - 1);
        next = String.valueOf(((Number) last.get("deal")).longValue());
        break;
      }
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("deal", ((Number) r.get("deal")).longValue());
      m.put("login", ((Number) r.get("login")).longValue());
      m.put("symbol", r.get("symbol"));
      long qty = ((Number) r.get(((Number) r.get("entry")).intValue() == 2 ? "volume_closed_raw" : "volume_raw")).longValue();
      m.put("lots", new BigDecimal(qty).divide(LOT).stripTrailingZeros().toPlainString());
      m.put("timeUtc", String.valueOf(r.get("time_utc")));
      m.put("timeServer", String.valueOf(r.get("time_server")));
      m.put("serverOffset", ((Number) r.get("server_offset")).intValue());
      m.put("dstHour", r.get("pass_basis") != null);
      m.put("serverDay", String.valueOf(r.get("server_day")));
      items.add(m);
    }
    return new Paging.Page<>(items, total == null ? 0 : total, pg.size(), next, Map.of());
  }

  /** 重新计算一笔（FY-07 由接口判） */
  public Map<String, Object> recalc(AdminContext ctx, long deal, String reason, boolean confirm) {
    if (!confirm) throw new BizException(400, "CONFIRM_REQUIRED", "请二次确认");
    String why = reason == null ? "" : reason.strip();
    if (why.isEmpty()) throw new BizException(400, "REASON_REQUIRED", "重新计算要写原因");
    if (why.length() > 200) throw new BizException(400, "REASON_TOO_LONG", "原因最多 200 个字");
    CommissionCalcService.Recalc out;
    try {
      out = calc.recalc(deal, r -> audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), RebateService.CATEGORY, "deal_calc",
          String.valueOf(deal), "重新计算跳过的成交", Map.of("status", "SKIPPED_INCOMPLETE"), Map.of("result", r.name()), null, ctx.ip(), why, true)));
    } catch (IllegalArgumentException e) {
      throw new BizException(404, "DEAL_NOT_FOUND", "没有这笔成交");
    }
    return switch (out) {
      case DONE, DONE_NO_ITEMS -> {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("result", out.name());
        m.put("items", calc.itemsOf(deal).size());
        yield m;
      }
      case STILL_INCOMPLETE -> throw new BizException(409, "STILL_INCOMPLETE", "数据还是不完整，这笔仍标「跳过·数据不完整」；请先补好数据");
      case NOT_SKIPPED -> throw new BizException(409, "NOT_SKIPPED", "这笔已经不是「跳过·数据不完整」（可能刚被别人重新计算过），请刷新");
      case PAUSED_CLOCK -> throw new BizException(409, "CALC_PAUSED", "MT5 时钟异常，算佣已暂停，恢复后再试");
      case BUSY -> throw new BizException(409, "CALC_BUSY", "这笔正在被别的任务处理，稍后再试");
    };
  }
}
