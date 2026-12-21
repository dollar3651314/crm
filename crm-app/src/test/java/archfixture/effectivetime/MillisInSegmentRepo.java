package archfixture.effectivetime;

/** B152 反例：写段的仓库用 System.currentTimeMillis() */
public class MillisInSegmentRepo {
  public String open(long id) {
    return "INSERT INTO chain_quota_version (chain_id, effective_from_mt5_utc) VALUES (?, ?)" + id + System.currentTimeMillis();
  }
}
