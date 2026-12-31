package archfixture.perfeventtime;

import app.crm.sales.api.PerfEvents;
import java.math.BigDecimal;
import java.time.Instant;

/** 反例：Instant.now() */
public class InstantNowCaller {
  private final PerfEvents perf;

  public InstantNowCaller(PerfEvents perf) {
    this.perf = perf;
  }

  public void reversed(long customerId) {
    Instant at = Instant.now();
    perf.record(PerfEvents.DEPOSIT_REVERSED, "D-1", customerId, at, BigDecimal.ONE.negate());
  }
}
