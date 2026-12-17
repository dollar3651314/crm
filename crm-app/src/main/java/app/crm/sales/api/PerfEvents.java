package app.crm.sales.api;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * 业绩事件（技术方案 7.7、03-数据模型-5 的 {@code perf_event}；第 3 批 B3-3 登记）：每个事件一行、只增不改，唯一 {@code (event_type, source_id)}。
 * 表归 sales（技术方案 1.4），别的模块（回调入账、以后的返佣引擎）只经这里写。{@code server_day} 按事件时刻算服务器日，{@code created_at} 用注入的时钟。
 */
public interface PerfEvents {
  /** 入金：source_id = 入金单号 */
  String DEPOSIT = "DEPOSIT";
  /** 首次入金：source_id = 入金单号（冲正后 FTD 可以换成下一笔，R-04-13） */
  String FIRST_DEPOSIT = "FIRST_DEPOSIT";

  /**
   * 写一条业绩事件。同一 {@code (eventType, sourceId)} 已经有了（重放、补发）返回 false，不算错，也不改已有的那行；
   * 唯一键冲突在 MySQL 里只回滚这一条语句，调用方的事务照常继续。
   *
   * @param eventType 事件类型（{@link #DEPOSIT}、{@link #FIRST_DEPOSIT} …，最多 24 字）
   * @param sourceId 不可重复的来源（入金单号等，最多 64 字）
   * @param salesId 写入时客户的销售（之后不改，7.7）；待分配池里的客户为 null
   * @param teamId 写入时销售的团队；还没有团队时为 null
   * @param eventAt 事件时刻（入金 = 到账时刻），写 {@code event_mt5_utc}，并按它算 {@code server_day}
   * @param amount 金额（入金 = 实付入账金额，到分）
   */
  boolean record(String eventType, String sourceId, long customerId, Long salesId, Long teamId, Instant eventAt, BigDecimal amount);
}
