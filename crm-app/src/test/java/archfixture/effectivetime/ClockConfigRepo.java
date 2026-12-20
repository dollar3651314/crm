package archfixture.effectivetime;

import app.crm.common.time.ClockConfig;

/** B152 反例：写段的仓库调 ClockConfig.utc（不带 Clock 字段：时钟是别处传进来的 Object 也拦得住调用） */
public class ClockConfigRepo {
  public String close(long id, Object c) {
    return "UPDATE assignment_log SET effective_to_mt5_utc = ? WHERE id = ?" + id + ClockConfig.utc((java.time.Clock) c);
  }
}
