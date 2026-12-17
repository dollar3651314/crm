package app.crm.common.param;

import app.crm.common.time.ClockConfig;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 系统参数（表 {@code sys_param}，归 common）：各模块读写开关、默认值都走这里，不直接写这张表
 * （以前 tradeacct 的暂停开户、customer 的 IB 默认上级各自写，是表归属检查的两条例外；第 2 批收尾改成走这个类，例外删掉）。
 * 值最长 200 个字（列长）；没有这一行 = 没设过。
 */
@Component
public class SysParams {
  /** 暂停注册（应急开关"注册"，AC-01-06）：空 = 开着；非空 = 关着，值就是给访客看的原因 */
  public static final String REGISTER_PAUSED = "REGISTER_PAUSED";
  public static final int MAX_LEN = 200;

  private final JdbcTemplate jdbc;
  private final Clock clock;

  public SysParams(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  public Optional<String> get(String key) {
    List<String> v = jdbc.query("SELECT param_value FROM sys_param WHERE param_key=?", (rs, i) -> rs.getString(1), key);
    return v.isEmpty() ? Optional.empty() : Optional.ofNullable(v.get(0));
  }

  /** 写一个参数（没有就插入）；staffId 是改的人（系统改的写 null） */
  public void set(String key, String value, Long staffId) {
    if (value == null || value.length() > MAX_LEN) throw new IllegalArgumentException("系统参数的值不能为空、最多 " + MAX_LEN + " 个字");
    jdbc.update("INSERT INTO sys_param (param_key, param_value, updated_at, updated_by) VALUES (?,?,?,?)"
        + " ON DUPLICATE KEY UPDATE param_value=VALUES(param_value), updated_at=VALUES(updated_at), updated_by=VALUES(updated_by)",
        key, value, ClockConfig.utc(clock), staffId);
  }
}
