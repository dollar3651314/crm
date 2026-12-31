package app.crm.sales.api;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * 业绩事件（技术方案 7.7、03-数据模型-5 的 {@code perf_event}；第 3 批 B3-3 登记）：每个事件一行、只增不改，唯一 {@code (event_type, source_id)}。
 * 表归 sales（技术方案 1.4），别的模块（回调入账、以后的返佣引擎）只经这里写。{@code server_day} 按事件时刻算服务器日，{@code created_at} 用 crm 时钟（经 {@code EffectiveTime#forEvent}）。
 */
public interface PerfEvents {
  /** 入金：source_id = 入金单号 */
  String DEPOSIT = "DEPOSIT";
  /** 首次入金：source_id = 入金单号（冲正后 FTD 可以换成下一笔，R-04-13） */
  String FIRST_DEPOSIT = "FIRST_DEPOSIT";
  /**
   * 入金冲正（第 3 批 B3-4 登记；技术方案 7.7、说明书 R-04-13）：冲正那一刻写，amount = −被冲正那笔的入账金额，source_id = 被冲正的入金单号，
   * 记给冲正那一刻的销售；同一笔重复冲正被唯一键挡住（返回 false）。
   */
  String DEPOSIT_REVERSED = "DEPOSIT_REVERSED";
  /** 首次入金冲正（第 3 批 B3-4 登记）：被冲正的是当前 FTD（{@code Customers.clearFirstDeposit} 返回 true）时同一刻再写，amount、source_id 同 {@link #DEPOSIT_REVERSED} */
  String FIRST_DEPOSIT_REVERSED = "FIRST_DEPOSIT_REVERSED";
  /**
   * 平仓（第 5 批 B5-2 登记；技术方案 6.1 输出、7.7）：算佣写明细的同一事务里写，不管有没有上级 IB；source_id = MT5 deal 号，
   * amount = 计佣量换成手（计佣量原值 ÷ 10,000，到分），eventAt = 成交时刻。
   */
  String CLOSE = "CLOSE";

  /**
   * 出金（第 5 批 B5-9；技术方案 7.7、说明书 R-12-09）：出金"已完成那一刻"写，同一事务；source_id = 出金单号，amount = −出金金额。
   */
  String WITHDRAW = "WITHDRAW";
  /**
   * 首个真实账号（第 5 批 B5-9；FL-Q13）：开户完成的同一事务写；source_id = 客户 id，靠唯一键一个客户只算一次，amount = 1。
   */
  String FIRST_ACCOUNT = "FIRST_ACCOUNT";

  /**
   * 写一条业绩事件。同一 {@code (eventType, sourceId)} 已经有了（重放、补发）返回 false，不算错，也不改已有的那行；
   * 唯一键冲突在 MySQL 里只回滚这一条语句，调用方的事务照常继续。
   *
   * <p><b>记给谁</b>（第 5 批 B5-9 起由这里定，调用方不再传）：按事件时刻在客户的分配段 {@code sales_assignment_log} 里找段
   * （左闭右开，同一秒算新段；第一段不设起点）→ 销售；再按同一时刻在这位销售的团队段 {@code staff_team_log} 里找 → 团队。
   * 之后换销售、换团队都不改已写的事件（7.7）。迟到的事件（日结后才拉到的成交、对账补单）因此记给事件时刻的销售，不是"现在的销售"。
   *
   * @param eventType 事件类型（{@link #DEPOSIT}、{@link #FIRST_DEPOSIT} …，最多 24 字）
   * @param sourceId 不可重复的来源（入金单号等，最多 64 字）
   * @param eventAt 事件时刻，<b>已经是 MT5 时钟或外部来源的时刻</b>（平仓 = MT5 成交时刻；事后补单的入金 = TopUP 到账时刻），写 {@code event_mt5_utc}，
   *     并按它算 {@code server_day}。"现在"发生的事件用 {@link #recordNow}，crm 时钟记下的过去时刻用 {@link #recordAtCrmTime}（crm-a-batch#2#4）
   * @param amount 金额（入金 = 实付入账金额，到分；冲正两类、出金是负数；平仓是手数；首个真实账号是 1）
   */
  boolean record(String eventType, String sourceId, long customerId, Instant eventAt, BigDecimal amount);

  /**
   * 事件就发生在"现在"（入金回调入账、入金冲正、出金完成、恢复核对补记出金……；crm-a-batch#2#4，#294 审查 🟡4）：时刻由这里按 MT5 时钟取
   * （{@code EffectiveTime#forEvent}，和销售分配段起止同一把时钟、同样取整到秒），调用方不传时间、不用自己的 crm 时钟。
   * 换销售那一刻之后发生的记给新销售，之前的记给原销售，边界按同一把时钟判。其余同 {@link #record}。
   */
  boolean recordNow(String eventType, String sourceId, long customerId, BigDecimal amount);

  /**
   * 事件发生在过去、那一刻是 crm 时钟记下的（例：开户请求发出时刻 {@code mt_open_order.sent_at}）：这里换成 MT5 时钟（{@code EffectiveTime#mt5Of}）再找段。
   * 只有"事件时刻本来就是外部时钟"（MT5 成交时刻、TopUP 到账时刻的事后补单）才用 {@link #record} 直接传。
   */
  boolean recordAtCrmTime(String eventType, String sourceId, long customerId, Instant crmAt, BigDecimal amount);
}
