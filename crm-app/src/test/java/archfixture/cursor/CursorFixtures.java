package archfixture.cursor;

import app.crm.common.web.Paging;
import app.crm.common.web.Paging.CursorCols;
import java.util.ArrayList;

/** CursorColumnsTest 的反例和正例（只在测试代码里，不进生产 jar） */
public final class CursorFixtures {
  private CursorFixtures() {}

  /** 正例：写成 static final 常量 */
  public static final CursorCols GOOD = new CursorCols("staff_notice", "n", "created_at", "id");

  /** 反例：在方法里现拼（查库核对不到它） */
  public static String inline(Paging p) {
    return p.keyset(new CursorCols("staff_notice", "n", "created_at", "id"), false, new ArrayList<>());
  }

  /** 反例：实例字段（不是 static final 常量） */
  public final CursorCols field = new CursorCols("audit_log", "a", "at_utc", "id");
}
