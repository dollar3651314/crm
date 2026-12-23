package app.crm.restore.api;

import java.util.List;

/**
 * 第 7 批 B7-5：恢复点之后的孤儿差异（R-43-04、R-43-05、R-43-08；技术方案 08-权限与审计-3 第 33～42 行"确认前的放行条件"）。
 * 实现在 recon（差异表归 recon）；给 B7-4 的 {@code crm restore-confirm} 和确认后的执行任务、出金开关用。
 *
 * <p><b>放行条件</b>：每条孤儿差异（{@code recon_diff.diff_type} 是 {@code RESTORE_ORPHAN_PAYOUT / DEPOSIT / DEAL}）满足其一——
 * <ul>
 *   <li>已了结（{@code status = DONE}：补单入账了、附 TopUP 记录标已处理了、扣回 / 补加调账执行了）；</li>
 *   <li>已挂上一张"已通过·等执行"的调账（差异 {@code WAITING_ADJUSTMENT}，挂的调账单 {@code fund_tx.status = APPROVED_WAITING}）。</li>
 * </ul>
 * 不满足的就是 {@link #unsettled()}：确认命令拒绝并列这些差异号。出金开关看 {@link #notDone()}（没标已处理的都算，确认后也一直有效）。
 * 都是普通读、不加锁（确认命令自己用条件更新防并发；B7-4 在确认的同一事务里再调一次即可）。
 */
public interface RestoreOrphans {
  /** 不满足放行条件的孤儿差异号（从小到大）；没有 → 空 */
  List<Long> unsettled();

  /**
   * 还没标已处理的孤儿差异号（从小到大；含挂了等执行调账的、调账执行失败的）。出金开关看它：只要有，开关就打不开
   * （技术方案 08-权限与审计-3 第 42 行"开关这一条在确认后仍然有效"）。
   */
  List<Long> notDone();

  /**
   * 确认后最先执行的那组调账（R-43-05 ①）：挂在孤儿差异上、"已通过·等执行"的调账资金单 id，按审批通过时间（同一时刻按单号）排。
   * 确认清单把它们单独列一组、计入总笔数；执行成功由调账执行那边照常标差异已处理（{@code ReconDiffs#finishAdjustment}），
   * 提交后系统撤"恢复后差异"限制。
   */
  List<Long> adjustmentsToRun();

  /** 孤儿差异总数（确认清单第一行"共 x 条、已了结 x 条、挂等执行调账 x 条"用） */
  Summary summary();

  /** 确认清单第一行：总数、已了结、挂了等执行调账、不满足放行条件 */
  record Summary(int total, int done, int waitingAdjustment, int unsettled) {}
}
