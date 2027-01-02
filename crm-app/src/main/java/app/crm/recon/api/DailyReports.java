package app.crm.recon.api;

import app.crm.admin.api.AdminContext;
import java.util.List;

/**
 * 日报的近 N 天（crm-proto-gap#1 第 3 项：后台首页经营看板用，和"日报"页同一口径、同一数据范围）。
 * 实现是 {@code recon.internal.DailyReportService}。
 */
public interface DailyReports {
  /** 看板最多看几天 */
  int MAX_DAYS = 7;

  /** 近 {@code days} 个服务器日（含今天），最新在前；没数据的日子各项为 0。asOf 是算的时刻（服务器时间 HH:mm:ss） */
  Recent recent(AdminContext ctx, int days);

  record Recent(List<DailyReportRow> rows, String asOf) {}

  /** 一次最多算几天（界面改版 PR2 看板：近 30 天趋势、"本月"和上月同期，最长约 62 天） */
  int MAX_RANGE_DAYS = 62;

  /**
   * 界面改版 PR2（crm-ui-refresh#7）：服务器日 {@code from}～{@code to}（含两头，最多 {@link #MAX_RANGE_DAYS} 天）每天一行，最新在前；
   * 口径、数据范围和日报页完全一样（同一个 buckets），不分页。asOf 同 {@link #recent}
   */
  Recent range(AdminContext ctx, java.time.LocalDate from, java.time.LocalDate to);
}
