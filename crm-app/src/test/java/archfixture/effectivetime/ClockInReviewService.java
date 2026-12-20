package archfixture.effectivetime;

import app.crm.common.time.EffectiveTime;
import java.time.Clock;
import java.time.Instant;

/** B152 反例：用 EffectiveTime 的类又拿 crm 时钟自己算（Clock 字段 + Instant.now(clock)） */
public class ClockInReviewService {
  private final EffectiveTime effective;
  private final Clock clock;

  public ClockInReviewService(EffectiveTime effective, Clock clock) {
    this.effective = effective;
    this.clock = clock;
  }

  public Object apply() {
    effective.inDstEndHourNow();
    return Instant.now(clock);
  }
}
