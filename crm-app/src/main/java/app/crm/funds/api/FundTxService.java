package app.crm.funds.api;

import app.crm.common.audit.Audit;

/**
 * 资金单（技术方案 5.1、5.2）：建单、状态机、按请求编号 / 事件号查单。
 * 状态迁移表按类型写死，不在表里的迁移抛 409 {@link #TRANSITION_INVALID}；每次变化和建单都在同一事务写审计。
 */
public interface FundTxService {
  String FUND_TX_NOT_FOUND = "FUND_TX_NOT_FOUND";
  String TRANSITION_INVALID = "TRANSITION_INVALID";
  String STATE_CHANGED = "STATE_CHANGED";
  String REQUEST_ID_USED = "REQUEST_ID_USED";
  String REQUEST_INVALID = "REQUEST_INVALID";
  String AMOUNT_INVALID = "AMOUNT_INVALID";
  String TYPE_NOT_SUPPORTED = "TYPE_NOT_SUPPORTED";

  /** 建单。同一提交人同一请求编号：内容一致原样返回第一次那张；内容不一致 409 REQUEST_ID_USED"请求编号已用过"。 */
  FundTx create(NewFundTx cmd);

  /** 在调用方已经打开的事务里建单：回调入账等需要把建单和钱包记账放在同一事务；撞唯一键由调用方接住后另开事务查重。 */
  FundTx createInTx(NewFundTx cmd);

  /** 状态迁移；不在允许表里 409 TRANSITION_INVALID。actor 写审计，reason 也写审计。 */
  FundTx transition(long id, FundTxStatus to, Audit.Actor actor, String reason);

  /**
   * 已经持有这张 fund_tx 行锁时用：不再普通读，直接按传入的加锁行做条件更新并写审计。
   * 供审批处理器在 lockSubject 里已拿到加锁行、onApproved / onRejected 又要改状态的场景使用。
   */
  void transitionLocked(FundTx before, FundTxStatus to, Audit.Actor actor, String reason);

  /**
   * 同 {@link #transitionLocked}，但<b>不改</b>单子上的原因列：{@code reason} 只写进状态变更审计。调账审批通过（含恢复确认后执行）用它，
   * 员工写的调账原因留在 {@code fund_tx.reason}，"已审批通过"由状态和审批记录表示（crm-batch-b#1，后台 B3，Amos 01-01 定，同资金第 11 条）
   */
  void transitionLockedKeepReason(FundTx before, FundTxStatus to, Audit.Actor actor, String reason);

  /**
   * 出金单改判已完成（第 6 批 B6-5，R-05-16）：<b>只有这一个入口</b>能把出金单从已退回（REFUNDED）改成已完成（DONE），
   * {@link #transition} / {@link #transitionLocked} 的允许表里没有这一步（别的入口仍 409）。调用方先锁住这张出金单；
   * 条件更新 {@code status = REFUNDED → DONE}，改到 0 行 409 STATE_CHANGED；写审计（原因必填）。不动钱包（钱走扣回调账）。
   */
  void rejudgeWithdrawalDone(long id, Audit.Actor actor, String reason);

  /**
   * 划转单改判完成（第 6 批 B6-6，R-06-07、R-06-08、N12 ⑤）：<b>只有这一个入口</b>能把钱包 ↔ MT5 单从失败（FAILED，财务标失败 = 单号作废）
   * 改成完成（DONE），{@link #transition} / {@link #transitionLocked} 的允许表里没有这一步（别的入口仍 409）。调用方先锁住这张单（"资金单"层）；
   * 条件更新 {@code status = FAILED → DONE}，改到 0 行 409 STATE_CHANGED；写审计（原因必填）。不动钱包（调用方按情况结算冻结或走调账）。
   */
  void rejudgeTransferDone(long id, Audit.Actor actor, String reason);

  /**
   * 互转第 2 段改判完成（crm-transfer-child-manual#1，R-06-07 / N12 ⑤）：财务标失败、钱还冻着的第 2 段子单，日对账在 MT5 查到这笔 → 从失败改成完成。
   * 和 {@link #rejudgeTransferDone} 一样只此一个入口、调用方先锁住这张子单；条件更新只认 {@code TRANSFER_CHILD}、第 2 段、FAILED、还没记解冻时刻，
   * 改到 0 行 409 STATE_CHANGED；写审计（原因必填）。不动钱包、不动父单（调用方结算冻结、改父单）。
   */
  void rejudgeChildDone(long id, Audit.Actor actor, String reason);

  /**
   * 入金单标"已冲正"（第 3 批 B3-4 登记；说明书 04 的 4.3 / R-04-13：冲正是加标记、不改状态，钱由财务走扣回调账，这里不动钱包）。
   * 条件更新 {@code reversed = 0 → 1}（不加锁读，和 {@link #transition} 同一做法），同一事务写审计"入金冲正"（对象 {@code fund_tx}）。
   * 返回 true = 这次标上的；false = 已经标过（重复的 {@code deposit.reversed}，调用方只记回调记录，不再记差异、写业绩、发通知）。
   * 没有这张单 404 {@link #FUND_TX_NOT_FOUND}；不是入金单 409 {@link #TRANSITION_INVALID}。
   *
   * <p><b>调用顺序</b>（冲正回调同一个事务里）：{@code Customers.lockForUpdate}（客户行）→ <b>本方法</b> → {@code Customers.clearFirstDeposit}
   * → {@code ReconDiffs.record} → {@code PerfEvents.record}。必须在调用方事务里调（和后面几步同进同退），否则抛 {@code IllegalTransactionStateException}。
   *
   * @param reason 写进审计的原因（例如"TopUP 冲正 事件号 …"，最多 500 字）
   */
  boolean markReversed(long id, Audit.Actor actor, String reason);

  /** 按编号查；没有返回 null。 */
  FundTx byId(long id);

  /** 按提交人 + 请求编号查；没有返回 null。 */
  FundTx byRequest(String submitterKind, long submitterId, String requestId);

  /** 按支付通道事件号查；没有返回 null。 */
  FundTx byProviderEvent(String provider, String eventId);
}
