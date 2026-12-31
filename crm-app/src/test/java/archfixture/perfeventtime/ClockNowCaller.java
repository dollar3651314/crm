package archfixture.perfeventtime;

import app.crm.sales.api.PerfEvents;
import java.math.BigDecimal;
import java.time.Clock;

/** 反例：同一个方法里自己取 crm 时钟"现在"、交给 PerfEvents.record（改动前出金完成的写法） */
public class ClockNowCaller {
  private final PerfEvents perf;
  private final Clock clock;

  public ClockNowCaller(PerfEvents perf, Clock clock) {
    this.perf = perf;
    this.clock = clock;
  }

  public void done(long customerId) {
    perf.record(PerfEvents.WITHDRAW, "W-1", customerId, clock.instant(), BigDecimal.ONE.negate());
  }
}
