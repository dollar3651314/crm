package archfixture.effectivetime;

import java.util.Date;

/** B152 反例：写段的仓库 new Date() */
public class DateRepo {
  public String close(long id) {
    return "REPLACE INTO plan_version (id, effective_from_mt5_utc) VALUES (?, ?)" + id + new Date();
  }
}
