package archfixture.perfeventtime;

import app.crm.common.time.ClockConfig;
import app.crm.sales.api.PerfEvents;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/** 反例：没有时刻时退回 crm 时钟（改动前首个真实账号的写法），写在 lambda 里 */
public class ConfigUtcCaller {
  private final PerfEvents perf;
  private final Clock clock;

  public ConfigUtcCaller(PerfEvents perf, Clock clock) {
    this.perf = perf;
    this.clock = clock;
  }

  public Runnable first(long customerId, LocalDateTime openedAt) {
    return () -> {
      LocalDateTime at = openedAt == null ? ClockConfig.utc(clock) : openedAt;
      perf.record(PerfEvents.FIRST_ACCOUNT, String.valueOf(customerId), customerId, at.toInstant(ZoneOffset.UTC), BigDecimal.ONE);
    };
  }
}
