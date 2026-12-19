package app.crm.recon.api;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 对账差异（{@code recon_diff}，技术方案 7.3"幂等"、7.4、5.8 补漏；说明书 13 的 R-13-01、R-13-03；第 3 批 B3-4 我方登记）。
 * 表归 recon（技术方案 1.4"recon：对账批次、差异、调账"），别的模块（B3-4 补漏扫描、冲正回调；以后的日对账）只经这里写，不直接 INSERT。
 * 表由外包 B3-4 的 V25 建（列见 {@link NewDiff}，DDL 写在派工说明里）。
 *
 * <p><b>唯一</b>：{@code (server_day, party, diff_type, ref_no)}，"重跑只更新不新增"——同一条差异第二轮再发现，不多一行，
 * 只把 {@code last_seen_at_utc} 改成这一次、{@code seen_count + 1}；状态、金额、说明都不动（财务已经在处理的不会被重新打开）。
 *
 * <p><b>锁</b>：{@code INSERT … ON DUPLICATE KEY UPDATE} 只给差异这一行加锁，不是加锁读，全局锁顺序不加层。
 * 可以在调用方事务里调（冲正回调：同一事务里"标已冲正 → 记差异 → 写负的业绩事件"），也可以不在事务里调（补漏扫描每发现一条记一条）。
 */
public interface ReconDiffs {
  /** 对账方：TopUP */
  String PARTY_TOPUP = "TOPUP";
  /** 对账方：MT5（日对账，下一批） */
  String PARTY_MT5 = "MT5";

  /** TopUP 有到账、crm 没入账（回调丢了，R-04-11、R-13-03 第一类）：ref_no = TopUP 事件号，server_day = 到账时刻的服务器日 */
  String TOPUP_MISSING = "TOPUP_MISSING";
  /** TopUP 冲正（入账后收到 {@code deposit.reversed}，R-04-13、R-13-03）：ref_no = 被冲正的入金单号，server_day = 那张入金单的服务器日 */
  String TOPUP_REVERSED = "TOPUP_REVERSED";

  /** 新差异的状态：待处理（领取、处理、标已处理在第 4、6 批的差异处理页做） */
  String OPEN = "OPEN";
  /** 已从这条差异发起调账，等调账审批（B4-3）；不参加 30 分钟释放 */
  String WAITING_ADJUSTMENT = "WAITING_ADJUSTMENT";
  /** 调账已通过，差异处理完 */
  String DONE = "DONE";

  /**
   * 一条差异。
   *
   * @param serverDay 归属的服务器日（唯一键的一部分；同一条差异每轮扫描必须算出同一天，所以用到账时刻 / 原单的日子，不用"扫描那天"）
   * @param party 对账方 {@link #PARTY_TOPUP} / {@link #PARTY_MT5}
   * @param type 差异类型（{@link #TOPUP_MISSING}、{@link #TOPUP_REVERSED} …，最多 32 字）
   * @param refNo 关联号（入金单号 / deal 号 / 事件号，最多 128 字）
   * @param customerId 涉及的客户（查不到为 null）
   * @param fundTxId crm 这边的资金单（crm 没有的为 null）
   * @param crmAmount crm 这边的金额（到分；crm 没有为 null）
   * @param partyAmount 对方的金额（取到分，R-13-03；对方没有为 null）
   * @param partyAmountRaw 对方金额原文（TopUP 实付原文；没有为 null，最多 64 字）
   * @param detail 给财务看的说明（最多 500 字，超了截短）
   */
  record NewDiff(LocalDate serverDay, String party, String type, String refNo, Long customerId, Long fundTxId, BigDecimal crmAmount,
      BigDecimal partyAmount, String partyAmountRaw, String detail) {}

  /**
   * 记一条差异。新的返回 true；同一 {@code (serverDay, party, type, refNo)} 已经有了返回 false（只更新最后发现时间和次数，不算错）。
   * 参数不合法（日子 / 对账方 / 类型 / 关联号为空，对账方不认识，超长）抛 {@link IllegalArgumentException}、不写。
   */
  boolean record(NewDiff diff);

  /**
   * 调账发起：把差异从待处理 / 处理中改成等调账审批，并记下调账单（B4-3）。
   * 只有 {@code OPEN} / {@code PROCESSING} 能进；条件更新，返回 false 表示别人已经处理 / 已经在等别的调账。
   */
  boolean beginAdjustment(long diffId, long customerId, long fundTxId);

  /** 调账通过：把这条调账关联的、仍在等审批的差异标成已处理。 */
  void finishAdjustment(long diffId, long fundTxId);

  /** 调账驳回 / 撤回：把这条调账单关联的、仍在等审批的差异退回待处理，并清空调账单号。 */
  void reopenAdjustment(long fundTxId);
}
