package app.crm.sales.internal;

import app.crm.common.time.ServerTime;
import app.crm.sales.api.PerfEvents;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** {@link PerfEvents} 的实现：只 INSERT（表有拦改删的触发器）；撞唯一键返回 false，不用 INSERT IGNORE（会把截断等别的错误也吞成警告）。 */
@Component
class PerfEventRepo implements PerfEvents {
  private final JdbcTemplate jdbc;
  private final Clock clock;

  PerfEventRepo(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  @Override
  public boolean record(String eventType, String sourceId, long customerId, Long salesId, Long teamId, Instant eventAt, BigDecimal amount) {
    if (eventType == null || eventType.isBlank() || eventType.length() > 24) throw new IllegalArgumentException("业绩事件类型不能为空、最多 24 字");
    if (sourceId == null || sourceId.isBlank() || sourceId.length() > 64) throw new IllegalArgumentException("业绩事件来源不能为空、最多 64 字");
    Objects.requireNonNull(eventAt, "eventAt");
    Objects.requireNonNull(amount, "amount");
    try {
      jdbc.update("INSERT INTO perf_event (event_type, source_id, customer_id, sales_id, team_id, event_mt5_utc, server_day, amount, created_at)"
              + " VALUES (?,?,?,?,?,?,?,?,?)",
          eventType, sourceId, customerId, salesId, teamId, LocalDateTime.ofInstant(eventAt, ZoneOffset.UTC), ServerTime.serverDay(eventAt), amount,
          LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
      return true;
    } catch (DuplicateKeyException e) {
      return false;
    }
  }
}
