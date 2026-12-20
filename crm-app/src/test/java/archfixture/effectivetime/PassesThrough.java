package archfixture.effectivetime;

import java.time.LocalDateTime;

/** B152：中间一层，只把时间转交给写段的仓库，自己不取时间（不违规） */
public class PassesThrough {
  public String close(long id, LocalDateTime to) {
    return new SegmentRepo().close(id, to);
  }
}
