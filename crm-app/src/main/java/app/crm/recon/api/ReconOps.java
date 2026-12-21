package app.crm.recon.api;

import java.time.LocalDate;

/**
 * 日对账（第 6 批 B6-2，技术方案 7.3；说明书 R-13-01、02、04，R-08-07，38 的 F17、F19）。夜间任务链第 ③ 步调。
 *
 * <p><b>数据来源</b>：MT5 这一天有什么只看整天补拉记下的 {@code refill_seen}（不另调 MT5）；crm 这边看 {@code fund_tx}、{@code deal_copy}、
 * {@code commission_item}、{@code mt_account}。比的结果按 {@link ReconDiffs#record} 记差异（重跑只加 {@code seen_count}），
 * 批次一天一个对账方一行（{@code recon_batch}，重跑 {@code attempt + 1}）。
 *
 * <p><b>锁</b>：全是自动提交的单条语句（读不加锁、差异 upsert、批次 upsert / 条件更新），不加锁读，不加锁顺序层；
 * 重跑和链同时跑由夜间任务链的租约挡。
 */
public interface ReconOps {
  /**
   * 一个批次的结果。
   *
   * @param matched 一致几条
   * @param diffs 这一次发现的差异条数（含以前已记过、这次只加次数的）
   * @param newDiffs 其中新记的
   * @param covered 覆盖了几个：MT5 = 比过的成交笔数；TopUP = 查成功的客户数（B6-4"覆盖 N / M"的 N）
   * @param coverageTotal 应覆盖几个：MT5 = 同 covered；TopUP = 有入金地址的客户数（M）
   * @param mailed 这一次发了"对账差异"邮件（重跑不重复发）
   */
  record Batch(LocalDate day, String party, int matched, int diffs, int newDiffs, int covered, int coverageTotal, boolean mailed) {}

  /**
   * crm ↔ MT5 对 D 日。整天补拉没完成（{@code settle_run} 完成标记不在、最后一页不是不满）抛 {@link IllegalStateException}：
   * 批次记失败，链停在第 ③ 步发高级提醒（不出假差异）。比的时候出错同样批次记失败再抛出。
   */
  Batch runMt5(LocalDate day);

  /**
   * 第 6 批 B6-4 crm ↔ TopUP 入金对 D 日（R-13-03、13.7）：逐个有入金地址的客户查 D 日到账，crm 没入账记 {@link ReconDiffs#TOPUP_MISSING}、
   * 取到分不等记 {@link ReconDiffs#TOPUP_AMOUNT_MISMATCH}；查失败的客户不判，批次记"覆盖 N / M 个客户"（AC-13-03）。
   * 批次 {@code (D, TOPUP)} 一行，差异邮件和 MT5 同一个"对账差异"类。TopUP 都查不通也不抛（覆盖 0 / M），不挡链。
   */
  Batch runTopUpDeposits(LocalDate day);
}
