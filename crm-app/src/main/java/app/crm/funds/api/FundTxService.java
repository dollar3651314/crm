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

  /** 按编号查；没有返回 null。 */
  FundTx byId(long id);

  /** 按提交人 + 请求编号查；没有返回 null。 */
  FundTx byRequest(String submitterKind, long submitterId, String requestId);

  /** 按支付通道事件号查；没有返回 null。 */
  FundTx byProviderEvent(String provider, String eventId);
}
