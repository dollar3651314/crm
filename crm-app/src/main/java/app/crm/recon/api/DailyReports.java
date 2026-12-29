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
}
