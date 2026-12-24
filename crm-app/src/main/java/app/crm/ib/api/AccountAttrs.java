package app.crm.ib.api;

import java.time.LocalDateTime;

/**
 * 交易账号归属段 {@code account_attr_log}（第 5 批 B5-2，任务书 -3 B5-2、{@code -10} Q3 Amos 12-20 定 A；技术方案 3.11、6.4 第 1 步）。
 * 替代 V18 的 {@code ib_account_owner}（V38 把旧数据迁进来，旧表停写只读保留）。表归 ib 模块，别的模块（开户、改账号归属）只经这里写。
 * 读当前归属的页面直接读表（普通读，见 {@code customer.internal.IbPromoService}）；算佣按成交时刻读段（{@code rebate.internal.CommissionCalcService}）。
 */
public interface AccountAttrs {
  /** 开户成功后写第一段（不设起点：开户前不会有这个账号的成交）；这个账号已经有段就不动、返回 false。createdAtUtc = 记录时刻（crm 时钟） */
  boolean openFirst(long login, long ibId, LocalDateTime createdAtUtc);

  /**
   * 改账号归属（单个账号改归属单审批通过时调，同一事务）：当前段在生效时刻收尾、从生效时刻起新的一段。
   * 生效时刻只用 {@code EffectiveTime.forReview()}（夏令时结束那一小时 409 DST_END_HOUR，事务回滚）。
   * 必须在调用方事务里、已经拿了闸门行（{@link ReviewGate#enter}）之后调：改段会锁间隙（LockOrder 规则 19）；没有事务抛
   * {@link org.springframework.transaction.IllegalTransactionStateException}。
   */
  void reassign(long login, long ibId, String source);

  /**
   * 同 {@link #reassign}，生效时刻由调用方给（第 5 批 B5-6 IB 申请通过：IB 节点、方案绑定段、链路额度 v1、账号归属段要同一个生效时刻，
   * 调用方只取一次 {@code EffectiveTime.forReview()}）。ibId 为 null = 从这一刻起没有上级（R-07-08 上级改成"无"）。在调用方事务里调。
   */
  void reassignAt(long login, Long ibId, String source, app.crm.common.time.EffectiveTime.Stamp at);
}
