package archfixture.effectivetime;

import java.time.OffsetDateTime;

/** B152 反例：写段的仓库的内部类里取 OffsetDateTime.now()（按顶层类算） */
public class NestedRepo {
  static final String SQL = "UPDATE account_owner_log SET effective_to_mt5_utc = ? WHERE id = ?";

  static class Helper {
    Object now() {
      return OffsetDateTime.now();
    }
  }

  public String close(long id) {
    return SQL + id + new Helper().now();
  }
}
