package app.crm.funds.api;

import java.time.LocalDate;
import java.util.List;

/**
 * 第 6 批 B6-6 划转对账（R-06-07、N12 ⑤、技术方案 7.3 最后一段；任务书 -4 B6-6）：夜间链第 ③ 步经 {@code ReconOps.runMt5(D)} 在
 * D 日整天补拉闸通过之后、逐笔比之前调（条件 ① = 闸已过；闸不过整个 MT5 对账失败、链停在 ③ 发高级提醒，这里根本不会被调，单子继续冻结）。
 *
 * <p>对每张"财务标失败、钱仍冻结"的钱包 → MT5 单（{@code status = FAILED}、{@code unfrozen_at_utc} 空、建单不晚于 D 日结束）按 {@code CRM#单号}
 * 实时查 MT5 [建单 − 1 小时, min(现在, 建单 + 31 天)]（条件 ②，网络在事务外）：
 * <ul>
 *   <li>查不到 → 解冻（有欠款先还欠款）、记解冻时刻、客户站内信 E-44"x 已退回可用"；</li>
 *   <li>查到金额对得上的成交 → 改判完成：结算冻结（钱直接扣，不出调账单，AC-06-59）、{@code FAILED → DONE}；</li>
 *   <li>查询出错（含网关回包缺成交列表、翻页翻不完）、或查到但金额对不上、或这张单处理时抛错（只这张，其他单照常、批次不失败）→ 不动，继续冻结，算进 {@link Day#kept}（调用方发高级提醒），下一天再判。</li>
 * </ul>
 * 每张单一个事务：<b>第一句锁这张资金单</b>（"资金单"层，和财务标完成 / 标失败、差异页改判同一把锁）→ 锁后重读状态和解冻时刻 → 钱包 → 单子 → 通知；
 * 两边同时只一个生效（另一个锁后看到已解冻 / 已完成就跳过）。
 */
public interface TransferRecon {
  /** 判过的一张：结果 UNFROZEN 已解冻 / DONE 改判完成 / KEPT 继续冻结（查询出错、金额对不上或这张处理出错） */
  record Judged(String txNo, long customerId, String outcome, String why) {}

  /**
   * @param candidates 应判的单数
   * @param unfrozen 解冻了几张
   * @param done 改判完成几张
   * @param kept 继续冻结几张（查询出错、金额对不上、处理出错；调用方发高级提醒）
   */
  record Day(int candidates, int unfrozen, int done, int kept, List<Judged> judged) {}

  Day reconcile(LocalDate serverDay);

  /** 截至 D 日结束还在等判的单数（标失败、还冻着）；闸没过时提醒用 */
  int waiting(LocalDate serverDay);
}
