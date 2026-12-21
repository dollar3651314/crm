package archfixture.effectivetime;

import java.time.ZonedDateTime;
import java.util.function.Supplier;

/** B152 反例：写段的仓库在 lambda 里取 ZonedDateTime.now() */
public class LambdaRepo {
  public String close(long id) {
    Supplier<Object> now = () -> ZonedDateTime.now();
    return "UPDATE account_group_log SET effective_to_mt5_utc = ? WHERE id = ?" + id + now.get();
  }
}
