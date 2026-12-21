package app.crm.sales.api;

import java.time.LocalDate;

/**
 * 业绩日快照（{@code perf_daily}，第 5 批 B5-9；第 6 批 B6-1 接进夜间任务链第 ④ 步，H6）。
 * 夜间任务链只经这里调（别的模块不直接写 {@code perf_daily}）。
 */
public interface PerfDailyOps {
  /**
   * 夜间任务链第 ④ 步：生成 D 日全部的行，同时把上一轮之后新来的事件涉及的、D 日及更早的行重算一遍（晚到事件）。可以重跑（每行"按事件从头合计"再覆盖）。
   * 返回这一轮 upsert 了几行。
   */
  int runThrough(LocalDate serverDay);
}
