package archfixture.effectivetime;

import java.time.LocalDateTime;

/** B152 反例：隔一层传——取了现在交给 PassesThrough，PassesThrough 再交给写段的仓库（一直传到不再变多） */
public class PassesNowService2 {
  public String close(long id) {
    return new PassesThrough().close(id, LocalDateTime.now());
  }

}
