package app.crm.rebate.api;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * 返佣模块给运行监控的只读口子（第 6 批 B6-7）：成交同步拉到哪了（13.7"成交同步落后"）、某个服务器日的佣金明细重算对比（7.2 第 5 步，6.12 ③）。
 * 都只普通读，不写不锁、不发提醒。
 */
public interface RebateHealth {
  /** 成交拉取的游标（MT5 时钟的 UTC）：一轮全部成功才往前推（4.10）；还没拉过返回空 */
  Optional<Instant> dealsPulledTo();

  /** 重算对比里一条对不上的：这笔成交这个 IB 明细里记的 stored，按现在的数据重算是 recomputed（不该拿时为 0.00） */
  record Mismatch(long deal, long ibId, BigDecimal stored, BigDecimal recomputed) {}

  /** 一天的重算对比结果：核了几条明细、几条对不上（最多带 {@link #MISMATCH_MAX} 条明细）、几条数据不全算不出（不算对不上） */
  record Recheck(LocalDate serverDay, int checked, int mismatchCount, List<Mismatch> mismatches, int incomplete) {}

  /** {@link Recheck#mismatches} 最多带几条 */
  int MISMATCH_MAX = 20;

  /**
   * 重算对比（7.2 第 5 步"D 日明细按 6.4 重算一遍，只比不改"）：这一天（成交的服务器日）的每条佣金明细，用提佣审批"重算一遍"同一套只读代码
   * （{@code CommissionCalcService#recomputeAll}）重算，金额不等的算对不上。只比不改。
   */
  Recheck recheckDay(LocalDate serverDay);
}
