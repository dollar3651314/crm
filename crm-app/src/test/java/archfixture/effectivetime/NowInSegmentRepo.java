package archfixture.effectivetime;

import java.time.LocalDateTime;

/** B152 反例：写段的仓库自己取 LocalDateTime.now() */
public class NowInSegmentRepo {
  public String close(long id) {
    return "UPDATE plan_version SET effective_to_mt5_utc = ? WHERE id = ?" + id + LocalDateTime.now();
  }
}
