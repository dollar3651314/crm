package archfixture.effectivetime;

import java.time.Clock;
import java.time.LocalDateTime;

/** B152 反例：服务层自己取了现在（不写 SQL、不用 EffectiveTime），交给写段的仓库 */
public class PassesNowService {
  private final Clock clock;
  private final SegmentRepo repo = new SegmentRepo();

  public PassesNowService(Clock clock) {
    this.clock = clock;
  }

  public String close(long id) {
    return repo.close(id, LocalDateTime.now(clock));
  }
}
