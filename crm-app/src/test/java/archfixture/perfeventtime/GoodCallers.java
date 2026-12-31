package archfixture.perfeventtime;

import app.crm.sales.api.PerfEvents;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;

/** 正例：现在发生的用 recordNow；外部时刻（MT5 成交时刻、TopUP 到账时刻）照传给 record；用 crm 时钟做别的事、不在同一个方法里交给 record 的放过 */
public class GoodCallers {
  private final PerfEvents perf;
  private final Clock clock;

  public GoodCallers(PerfEvents perf, Clock clock) {
    this.perf = perf;
    this.clock = clock;
  }

  public void now(long customerId) {
    perf.recordNow(PerfEvents.WITHDRAW, "W-2", customerId, BigDecimal.ONE.negate());
  }

  public void deal(long customerId, Instant dealTime) {
    perf.record(PerfEvents.CLOSE, "9001", customerId, dealTime, BigDecimal.ONE);
  }

  public void crmPast(long customerId, Instant sentAt) {
    perf.recordAtCrmTime(PerfEvents.FIRST_ACCOUNT, String.valueOf(customerId), customerId, sentAt, BigDecimal.ONE);
  }

  public Instant otherUse() {
    return clock.instant();
  }
}
