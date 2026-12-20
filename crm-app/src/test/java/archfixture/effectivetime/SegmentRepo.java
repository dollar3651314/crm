package archfixture.effectivetime;

import java.time.LocalDateTime;

/** B152 正例：写段的仓库，起止都是调用方给的（调用方经 EffectiveTime 取），自己不取时间 */
public class SegmentRepo {
  public static final String CLOSE = "UPDATE ib_plan_binding SET effective_to_mt5_utc = ? WHERE id = ? AND effective_to_mt5_utc IS NULL";
  public static final String OPEN = "INSERT INTO ib_plan_binding (ib_id, plan_id, effective_from_mt5_utc, effective_from_server, effective_from_offset, created_at) VALUES (?, ?, ?, ?, ?, ?)";

  public String close(long id, LocalDateTime to) {
    return CLOSE + id + to;
  }

  public String open(long ib, long plan, LocalDateTime from, LocalDateTime server, int offset, LocalDateTime createdAt) {
    return OPEN + ib + plan + from + server + offset + createdAt;
  }
}
