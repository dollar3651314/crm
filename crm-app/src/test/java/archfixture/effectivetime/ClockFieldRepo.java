package archfixture.effectivetime;

import archfixture.effectivetimehelper.OutsideClock;
import java.time.Clock;

/** B152 反例：写段的仓库自己不调 now，但留着 Clock 字段交给别的包的帮手去取（拦 Clock 类型的字段 / 参数） */
public class ClockFieldRepo {
  private final Clock clock;

  public ClockFieldRepo(Clock clock) {
    this.clock = clock;
  }

  public String close(long id) {
    return "UPDATE ib_plan_binding SET effective_to_mt5_utc = ? WHERE id = ?" + id + OutsideClock.read(clock);
  }
}
