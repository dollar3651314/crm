package archfixture.effectivetimehelper;

import java.time.Clock;
import java.time.Instant;

/** B152 反例用的帮手：在被管的包以外，拿传进来的时钟取现在 */
public final class OutsideClock {
  private OutsideClock() {}

  public static Instant read(Clock c) {
    return c.instant();
  }
}
