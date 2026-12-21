package app.crm.recon.internal;

import app.crm.admin.api.AdminContext;
import app.crm.common.error.BizException;
import app.crm.common.web.DataScope;
import app.crm.common.web.Paging;
import app.crm.recon.api.ReconDiffs;
import java.sql.Date;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 对账批次列表（第 6 批 B6-3，W⑬-1 第 3 步"MT5：一致 N、差异 M"；任务书 -3 第 13 行 {@code GET /api/admin/recon/batches}）：一天一个对账方一行（{@code recon_batch}，
 * B6-2 日对账写），按服务器日倒序。每行带这一批还没处理完的差异条数，页面点一行就按"对账日 + 对账方"筛差异。只读。
 *
 * <p><b>数据范围</b>：一致 / 差异条数、失败原因是全公司的合计，只给看全部的人（财务）；只看自己 / 本团队的人看到批次状态、时刻，
 * 未处理条数按差异上的客户算自己范围内的（同差异列表），一致 / 差异条数、失败原因为空。
 *
 * <p>翻页游标借 {@link Paging.Cursor}：at = 服务器日 0 点，id = 对账方的序号（{@link #PARTIES}，MT5 1、TOPUP 2）。
 */
@Service
public class ReconBatchService {
  /** 对账方的序号（游标用，顺序固定、只追加） */
  static final List<String> PARTIES = List.of(ReconDiffs.PARTY_MT5, ReconDiffs.PARTY_TOPUP);

  private final JdbcTemplate jdbc;

  public ReconBatchService(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public Paging.Page<Map<String, Object>> list(AdminContext ctx, Integer size, String after) {
    Paging p = Paging.of(size, after);
    boolean all = ctx.dataScope().seesAll();
    List<Object> args = new ArrayList<>();
    String keyset = "";
    if (p.after() != null) {
      long idx = p.after().id();
      if (idx < 1 || idx > PARTIES.size() || !p.after().at().toLocalTime().equals(java.time.LocalTime.MIDNIGHT)) {
        throw new BizException(400, "BAD_PAGE", "翻页位置不合法");
      }
      Date d = Date.valueOf(p.after().at().toLocalDate());
      keyset = " WHERE (b.server_day < ? OR (b.server_day = ? AND b.party < ?))";
      args.add(d);
      args.add(d);
      args.add(PARTIES.get((int) idx - 1));
    }
    // 未处理条数：这一批（同一对账日、同一对账方）还没到已处理的差异，按数据范围（同差异列表：只看自己 / 本团队的不数没有客户的）
    DataScope.Clause scope = ctx.scope("c.sales_id");
    String unhandled = "(SELECT COUNT(*) FROM recon_diff d LEFT JOIN customer c ON c.id = d.customer_id WHERE d.server_day = b.server_day AND d.party = b.party"
        + " AND d.status <> '" + ReconDiffs.DONE + "' AND (" + scope.sql() + ")" + (all ? "" : " AND d.customer_id IS NOT NULL") + ")";
    List<Object> rowArgs = new ArrayList<>(scope.args());
    rowArgs.addAll(args);
    rowArgs.add(p.fetch());
    List<Map<String, Object>> rows = jdbc.query("SELECT b.server_day, b.party, b.status, b.match_count, b.diff_count, b.coverage_done, b.coverage_total, b.attempt,"
        + " b.started_utc, b.ended_utc, b.error, " + unhandled + " AS unhandled FROM recon_batch b" + keyset
        + " ORDER BY b.server_day DESC, b.party DESC LIMIT ?", (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("serverDay", rs.getObject("server_day", LocalDate.class).toString());
          m.put("party", rs.getString("party"));
          m.put("status", rs.getString("status"));
          m.put("matchCount", all ? rs.getInt("match_count") : null);
          m.put("diffCount", all ? rs.getInt("diff_count") : null);
          m.put("coverageDone", all ? rs.getObject("coverage_done", Integer.class) : null);
          m.put("coverageTotal", all ? rs.getObject("coverage_total", Integer.class) : null);
          m.put("attempt", rs.getInt("attempt"));
          m.put("startedAt", rs.getObject("started_utc", LocalDateTime.class));
          m.put("endedAt", rs.getObject("ended_utc", LocalDateTime.class));
          m.put("error", all ? rs.getString("error") : null);
          m.put("unhandled", rs.getLong("unhandled"));
          return m;
        }, rowArgs.toArray());
    String next = null;
    if (rows.size() > p.size()) {
      rows = new ArrayList<>(rows.subList(0, p.size()));
      Map<String, Object> last = rows.get(rows.size() - 1);
      next = new Paging.Cursor(LocalDate.parse((String) last.get("serverDay")).atStartOfDay(), PARTIES.indexOf((String) last.get("party")) + 1).encode();
    }
    Map<String, Object> stats = jdbc.queryForObject("SELECT COUNT(*), COALESCE(SUM(status = 'FAILED'), 0), COALESCE(SUM(status = 'RUNNING'), 0) FROM recon_batch",
        (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("batches", rs.getLong(1));
          m.put("failed", rs.getLong(2));
          m.put("running", rs.getLong(3));
          return m;
        });
    return new Paging.Page<>(rows, ((Number) stats.get("batches")).longValue(), p.size(), next, stats);
  }
}
