package app.crm.tradeacct.api;

import java.util.Map;

/**
 * MT5 开户登录号池（技术方案 4.3）。别的模块只依赖本接口；实现见 {@code tradeacct.internal}。
 *
 * <p>取号必须在业务事务内：{@code FOR UPDATE SKIP LOCKED} 先把号行锁住改成 RESERVED，事务提交后才允许调 MT5；
 * 不允许“先查个号、事务外再改”。号池不删行：作废 / 不明只是状态变化。
 */
public interface LoginPool {
  /** 空闲号状态。 */
  String FREE = "FREE";
  /** 事务内已预留（尚未提交、未发给 MT5）。 */
  String RESERVED = "RESERVED";
  /** 预留事务已提交、正在调 MT5 {@code user/add}。 */
  String SENT = "SENT";
  /** MT5 确认成功、号已用。 */
  String USED = "USED";
  /** 明确拒绝（3 / 13 / 10019）作废。 */
  String VOID = "VOID";
  /** 结果不明，待人工核对；不再自动重发。 */
  String UNKNOWN = "UNKNOWN";

  /**
   * 在当前事务里占一个空闲号：只选 {@code FREE}，行锁 + SKIP LOCKED，并发不重复。
   *
   * @return 登录号；池空时抛 {@link app.crm.common.error.BizException}（POOL_EXHAUSTED）
   */
  long claimReserved();

  /** 预留事务提交后、调 MT5 之前改 SENT。 */
  void markSent(long login);

  /** MT5 明确成功改 USED。 */
  void markUsed(long login);

  /** 明确拒绝改 VOID；reason 记 MT5 拒绝码文案。 */
  void markVoid(long login, String reason);

  /** 结果不明改 UNKNOWN；后续只 {@code user/get} 查，不重发。 */
  void markUnknown(long login, String reason);

  /** 各状态计数（告警用：剩余 <10% 中级、<1% 高级）。 */
  Map<String, Long> counts();
}
