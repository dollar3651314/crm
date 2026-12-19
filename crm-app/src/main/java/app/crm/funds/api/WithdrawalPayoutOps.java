package app.crm.funds.api;

import java.math.BigDecimal;

/**
 * 契约 C（第 4 批 B4-1 出金付款）：同一笔"已付"的回调和查询并发只结算一次；回调说拒绝、查询还在处理就不退钱
 * （说明书 05 的 R-05-05、R-05-12、R-05-13、R-05-14；技术方案 05-资金与钱包-2.md 5.5"发出""回调和查询走同一个函数"及其测试第 36 行；
 * 加锁顺序 05-资金与钱包-5.md 第 32～35 行，Amos 2026-12-18 定 Q1 A）。外包实现、我方写契约测试 {@code app.crm.funds.contract.WithdrawalPayout*}；
 * 本文件原样放进仓库，一个字都不能改（改了整块退回）。
 *
 * <p>共同规矩（契约测试逐条测）：
 * <ol>
 *   <li><b>提交</b>（{@link #submit}）：一个事务里建出金单（{@link FundTxType#WITHDRAW}）+ {@link WalletOps#freeze}(金额) + 审批中心建一张
 *       {@code WITHDRAW} 类型的审批单（审核权限 SP-05）。这是门户 {@code POST /api/portal/withdrawals} 去掉验证码、限流那一层之后的同一个函数。</li>
 *   <li><b>审批通过</b>（审批中心 {@code ApprovalCenter.approve}，处理器的 {@code onApproved}）：在审批的事务里把单<b>原子认领</b>成 {@link #PAYING}；
 *       事务<b>提交之后、同一线程里</b>（{@code TransactionSynchronization.afterCommit} 或等价写法）发 TopUP {@code POST /api/v1/withdrawals}：
 *       {@code merchant_ref} = 单号（Q5 A，一直用原单号），{@code Idempotency-Key} = 单号-第 n 次；200 → 记付款编号（TopUP 的 {@code withdrawal_no}），
 *       仍是 {@link #PAYING}。所以 {@code approve} 所在的事务模板返回时，TopUP 那边已经有这一笔、单上已有付款编号。</li>
 *   <li><b>回调和查询走同一个函数</b>：出金回调 {@code withdrawal.updated} 和入金共用现有入口 {@code TopUpCallbackService.handle}（Q4 A，按 {@code type} 分）；
 *       定时查询（{@link #queryRound}）按付款编号查；两边都只调同一个 {@code applyPayout(单号, TopUP 状态)}。</li>
 *   <li>{@code applyPayout} 在一个事务里<b>先锁钱包行、再锁出金单</b>（钱包行 → 出金单），按单子<b>当前</b>状态判：已是终态 → 什么都不做；
 *       TopUP 说 {@code completed} → {@link #DONE} + {@link WalletOps#settleFrozen}(金额) + 记交易哈希（{@code txid}）。
 *       同一笔"已付"不管来几次、回调和查询怎么并发，{@code settleFrozen} 只调一次、流水只多一条 SETTLE。</li>
 *   <li>TopUP 说 {@code rejected}（审核拒绝）：<b>先按付款编号再查一次</b>确认；查到的不是 {@code rejected}（还在处理）→ <b>不动钱</b>（不 {@code unfreeze}），
 *       单子留在 {@link #PAYING} 或改成 {@link #PAYOUT_UNKNOWN}（技术方案 5.5 第 33 行）。B4-1 还不处理拒绝的，也一样不能动钱。</li>
 *   <li>钱只经 {@link WalletOps}；网络调用不在事务里；回调、查询的调用都不抛异常（被拒、重复、对不上都在函数里记下，不往外抛）。</li>
 * </ol>
 *
 * <p>状态名：{@code FundTxStatus} 里要有和 {@link #PAYING}、{@link #PAYOUT_UNKNOWN} 同名的值（{@link #DONE} 已有）；其余状态名外包自己定。
 * 定时查询的间隔、首次延迟用配置项 {@code crm.withdraw.payout-query-ms}、{@code crm.withdraw.payout-query-initial-delay-ms}（契约测试把它们调成 1 小时，
 * 用例自己调 {@link #queryRound}）。
 */
public interface WithdrawalPayoutOps {
  /** 付款中（说明书 5.3） */
  String PAYING = "PAYING";
  /** 付款状态不明（R-05-14） */
  String PAYOUT_UNKNOWN = "PAYOUT_UNKNOWN";
  /** 已完成（= {@link FundTxStatus#DONE}） */
  String DONE = "DONE";

  /**
   * 一张出金单的当前样子（按库里最新值）。
   *
   * @param status   {@code FundTxStatus} 的名字
   * @param chain    crm 的链名：TRC20 / ERC20 / BSC
   * @param payoutNo TopUP 的付款编号（{@code withdrawal_no}）；还没发出去为 null
   * @param txHash   交易哈希（TopUP 的 {@code txid}）；没完成为 null
   */
  record View(long id, String txNo, long customerId, String status, BigDecimal amount, String chain, String address, String payoutNo, String txHash) {}

  /**
   * 提交（规矩第 1 条）。被拒抛 {@link app.crm.common.error.BizException}。
   *
   * @param chain     TRC20 / ERC20 / BSC
   * @param amount    &gt; 0、最多两位小数
   * @param requestId 请求编号（R-05-04）
   */
  View submit(long customerId, String chain, String address, BigDecimal amount, String requestId);

  /** 这张出金单的审批单 id（{@code approval.id}），审批中心按它领取、通过 */
  long approvalId(long withdrawalId);

  /** 读一张；没有 → 404 {@code FUND_TX_NOT_FOUND} */
  View get(long withdrawalId);

  /**
   * 定时查询跑一轮（每 5 分钟的任务调的就是它）：付款中、付款状态不明的出金按付款编号去 TopUP 查一次，每一笔交给 {@code applyPayout}。
   * 可以重复调、可以和回调并发调；返回这一轮改了状态的单数。
   */
  int queryRound();
}
