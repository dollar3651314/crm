package archfixture.effectivetime;

import java.time.Instant;
import java.util.function.Supplier;

/** B152 反例：写段的仓库用方法引用 Instant::now */
public class MethodRefRepo {
  public String close(long id) {
    Supplier<Instant> now = Instant::now;
    return "UPDATE ib_parent_log SET effective_to_mt5_utc = ? WHERE id = ?" + id + now.get();
  }
}
