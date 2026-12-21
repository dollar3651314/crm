package app.crm.rebate.internal;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 契约 E 证明用的最小实现（不合并）：拉取 / 算佣共用一个租约（{@code calc_lease} 唯一一行）。拿租约、放租约都是自动提交的单条 UPDATE，按数据库时钟判过期；
 * 放租约把到期时间设成 1970 年（不设成"现在"，同一毫秒内别的实例也抢得到，研发做法 01 C106）。
 */
@Component
class CalcLease {
  private final JdbcTemplate jdbc;

  CalcLease(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  boolean acquire(String owner) {
    return jdbc.update("UPDATE calc_lease SET lease_owner = ?, lease_until_utc = UTC_TIMESTAMP(3) + INTERVAL 10 MINUTE"
        + " WHERE id = 1 AND (lease_owner IS NULL OR lease_until_utc < UTC_TIMESTAMP(3))", owner) == 1;
  }

  void release(String owner) {
    jdbc.update("UPDATE calc_lease SET lease_owner = NULL, lease_until_utc = '1970-01-01 00:00:01' WHERE id = 1 AND lease_owner = ?", owner);
  }
}
