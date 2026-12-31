package app.crm.sales.internal;

import app.crm.common.time.EffectiveTime;
import app.crm.common.time.ServerTime;
import app.crm.sales.api.PerfEvents;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** {@link PerfEvents} 的实现：只 INSERT（表有拦改删的触发器）；撞唯一键返回 false，不用 INSERT IGNORE（会把截断等别的错误也吞成警告）。 */
@Component
class PerfEventRepo implements PerfEvents {
  private final JdbcTemplate jdbc;
  /** 事件时刻、记录时刻都从这里拿（crm-a-batch#2#4：和销售分配段同一把 MT5 时钟；这个类不注入 Clock，arch/EffectiveTimeOnlyTest） */
  private final EffectiveTime effective;

  PerfEventRepo(JdbcTemplate jdbc, EffectiveTime effective) {
    this.jdbc = jdbc;
    this.effective = effective;
  }

  @Override
  public boolean recordNow(String eventType, String sourceId, long customerId, BigDecimal amount) {
    EffectiveTime.Stamp now = effective.forEvent();
    return insert(eventType, sourceId, customerId, now.mt5Utc().toInstant(ZoneOffset.UTC), amount, now.crmAtUtc());
  }

  @Override
  public boolean recordAtCrmTime(String eventType, String sourceId, long customerId, Instant crmAt, BigDecimal amount) {
    Objects.requireNonNull(crmAt, "crmAt");
    return insert(eventType, sourceId, customerId, effective.mt5Of(crmAt), amount, effective.forEvent().crmAtUtc());
  }

  @Override
  public boolean record(String eventType, String sourceId, long customerId, Instant eventAt, BigDecimal amount) {
    return insert(eventType, sourceId, customerId, eventAt, amount, effective.forEvent().crmAtUtc());
  }

  private boolean insert(String eventType, String sourceId, long customerId, Instant eventAt, BigDecimal amount, LocalDateTime createdAt) {
    if (eventType == null || eventType.isBlank() || eventType.length() > 24) throw new IllegalArgumentException("业绩事件类型不能为空、最多 24 字");
    if (sourceId == null || sourceId.isBlank() || sourceId.length() > 64) throw new IllegalArgumentException("业绩事件来源不能为空、最多 64 字");
    Objects.requireNonNull(eventAt, "eventAt");
    Objects.requireNonNull(amount, "amount");
    // 插 perf_event 的外键给客户行加共享锁（#177 方向 B：本事务第一步先锁这位客户）
    app.crm.customer.api.CustomerLocks.requireHeld(customerId, "写业绩事件 perf_event");
    LocalDateTime at = LocalDateTime.ofInstant(eventAt, ZoneOffset.UTC);
    Long sales = salesAt(customerId, at);
    Long team = sales == null ? null : teamAt(sales, at);
    try {
      jdbc.update("INSERT INTO perf_event (event_type, source_id, customer_id, sales_id, team_id, event_mt5_utc, server_day, amount, created_at)"
              + " VALUES (?,?,?,?,?,?,?,?,?)",
          eventType, sourceId, customerId, sales, team, at, ServerTime.serverDay(eventAt), amount, createdAt);
      return true;
    } catch (DuplicateKeyException e) {
      return false;
    }
  }

  /**
   * 事件时刻客户的销售：分配段左闭右开、同一秒算新段（10.7），第一段起点为空。段的起点只到秒，事件时刻带毫秒，所以按秒截断再比。
   * 普通读：改分配段的路径都先改客户行（{@code SalesRepo#newSegmentIf} 条件更新 customer），写事件的入金、冲正、算佣事务开头先锁了客户行，
   * 和换销售同一秒并发、而本事务的快照早于那次换销售提交时（算佣事务先普通读成交再锁客户行；出金完成不锁客户行），可能记给旧段（进 PR 待统一修复）。
   * 不回头读 {@code customer.sales_id}：调用方事务多半已经锁过客户行，再普通读它会读到快照里的旧值（PlainReadTest 规则 8）。
   * 客户没有任何分配段（注册都会写第一段；只有直接插库的老数据会没有）记待分配池（null）。
   */
  private Long salesAt(long customerId, LocalDateTime at) {
    LocalDateTime sec = at.withNano(0);
    List<Long[]> seg = jdbc.query("SELECT sales_id FROM sales_assignment_log WHERE customer_id = ?"
            + " AND (effective_from_mt5_utc IS NULL OR effective_from_mt5_utc <= ?) AND (effective_to_mt5_utc IS NULL OR effective_to_mt5_utc > ?)"
            + " ORDER BY effective_from_mt5_utc IS NULL, effective_from_mt5_utc DESC, id DESC LIMIT 1",
        (rs, i) -> new Long[] {rs.getObject(1, Long.class)}, customerId, sec, sec);
    return seg.isEmpty() ? null : seg.get(0)[0];
  }

  /** 事件时刻销售所在的团队（团队段同样左闭右开、第一段不设起点）；没有团队为 null */
  private Long teamAt(long salesId, LocalDateTime at) {
    LocalDateTime sec = at.withNano(0);
    List<Long> t = jdbc.queryForList("SELECT team_id FROM staff_team_log WHERE staff_id = ?"
            + " AND (effective_from_mt5_utc IS NULL OR effective_from_mt5_utc <= ?) AND (effective_to_mt5_utc IS NULL OR effective_to_mt5_utc > ?)"
            + " ORDER BY effective_from_mt5_utc IS NULL, effective_from_mt5_utc DESC, id DESC LIMIT 1",
        Long.class, salesId, sec, sec);
    return t.isEmpty() ? null : t.get(0);
  }
}
