package app.crm.common.param;

import app.crm.common.time.ClockConfig;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 系统参数（表 {@code sys_param}，归 common）：各模块读写开关、默认值都走这里，不直接写这张表
 * （以前 tradeacct 的暂停开户、customer 的 IB 默认上级各自写，是表归属检查的两条例外；第 2 批收尾改成走这个类，例外删掉）。
 * 值最长 200 个字（列长）；没有这一行 = 没设过。版本号 {@code version}（V70）：插入时 1、每写一次加 1，后台系统参数页按它防两个人互相覆盖。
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

  /** 一行参数：值、最后改的时刻（UTC）、改的人（系统写的为 null）、版本号（插入时 1，每写一次加 1；crm-sysparam-fix#1） */
  public record Row(String value, LocalDateTime updatedAt, Long updatedBy, long version) {}

  /** 一次读多个参数（crm-proto-gap#1 第 4 项系统参数页）：键 → 行，没设过的键不在结果里 */
  public Map<String, Row> getAll(Collection<String> keys) {
    Map<String, Row> out = new LinkedHashMap<>();
    if (keys.isEmpty()) return out;
    String marks = String.join(",", java.util.Collections.nCopies(keys.size(), "?"));
    jdbc.query("SELECT param_key, param_value, updated_at, updated_by, version FROM sys_param WHERE param_key IN (" + marks + ")", rs -> {
      long by = rs.getLong(4);
      Long staff = rs.wasNull() ? null : by;
      out.put(rs.getString(1), new Row(rs.getString(2), rs.getObject(3, LocalDateTime.class), staff, rs.getLong(5)));
    }, keys.toArray());
    return out;
  }

  /**
   * 没有这一行才写（crm-proto-gap#1 第 4 项：第一次迁移把 .env 的值导入一次）：已有（后台改过、别的实例先导入了）就不动，返回 false。
   * 按主键插入，两个实例同时启动只有一个插进去。
   */
  public boolean insertIfAbsent(String key, String value, Long staffId) {
    if (value == null || value.length() > MAX_LEN) throw new IllegalArgumentException("系统参数的值不能为空、最多 " + MAX_LEN + " 个字");
    return jdbc.update("INSERT IGNORE INTO sys_param (param_key, param_value, updated_at, updated_by) VALUES (?,?,?,?)", key, value, ClockConfig.utc(clock), staffId) == 1;
  }

  /** 写一个参数（没有就插入）；staffId 是改的人（系统改的写 null）；已有的行版本号加 1 */
  public void set(String key, String value, Long staffId) {
    if (value == null || value.length() > MAX_LEN) throw new IllegalArgumentException("系统参数的值不能为空、最多 " + MAX_LEN + " 个字");
    jdbc.update("INSERT INTO sys_param (param_key, param_value, updated_at, updated_by) VALUES (?,?,?,?)"
        + " ON DUPLICATE KEY UPDATE param_value=VALUES(param_value), updated_at=VALUES(updated_at), updated_by=VALUES(updated_by), version=version+1",
        key, value, ClockConfig.utc(clock), staffId);
  }

  /**
   * 乐观锁写（crm-sysparam-fix#1，后台系统参数页）：只有这一行现在的版本号还是 {@code expected} 才改、版本号加 1；
   * 被别人先改了（版本号变了）或行没了返回 false，调用方回 409。带条件的 UPDATE，不加锁读。
   */
  public boolean setIfVersion(String key, String value, Long staffId, long expected) {
    if (value == null || value.length() > MAX_LEN) throw new IllegalArgumentException("系统参数的值不能为空、最多 " + MAX_LEN + " 个字");
    return jdbc.update("UPDATE sys_param SET param_value=?, updated_at=?, updated_by=?, version=version+1 WHERE param_key=? AND version=?",
        value, ClockConfig.utc(clock), staffId, key, expected) == 1;
  }
}
