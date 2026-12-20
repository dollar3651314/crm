package archfixture.effectivetime;

/** B152 反例：写段的 SQL 用数据库时钟 NOW() */
public class SqlNowRepo {
  public static final String OPEN = "INSERT INTO plan_version (plan_id, effective_from_mt5_utc) VALUES (?, NOW())";

  public String open(long id) {
    return OPEN + id;
  }
}
