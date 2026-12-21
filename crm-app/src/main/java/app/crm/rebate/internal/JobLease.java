package app.crm.rebate.internal;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 任务租约 {@code job_lease}（技术方案 4.5"一类任务同时只跑一个"、6.5）：拿、续、放都是自动提交的单条 UPDATE，按数据库时钟判过期（多实例共用一个时钟）。
 * 放租约把到期时间设成 1970 年，不设成"现在"——同一毫秒里别的实例按"到期 &lt; 现在"判断会抢不到（研发做法 01 C106）。
 */
@Component
class JobLease {
  /** 拉成交、算佣（定时一轮和手动补拉共用） */
  static final String DEAL_CALC = "DEAL_CALC";
  /** 租约时长：一轮最忙 5 分钟内做完（3.18），每批续一次 */
  static final int MINUTES = 10;

  private final JdbcTemplate jdbc;

  JobLease(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /** 拿到返回 true；别人拿着且没过期返回 false */
  boolean acquire(String kind, String owner) {
    return jdbc.update("UPDATE job_lease SET lease_owner = ?, lease_until_utc = UTC_TIMESTAMP(3) + INTERVAL " + MINUTES + " MINUTE"
        + " WHERE kind = ? AND (lease_owner IS NULL OR lease_until_utc < UTC_TIMESTAMP(3))", owner, kind) == 1;
  }

  /** 续期；租约已经不是自己的（过期被别人拿走）返回 false，调用方要停 */
  boolean renew(String kind, String owner) {
    return jdbc.update("UPDATE job_lease SET lease_until_utc = UTC_TIMESTAMP(3) + INTERVAL " + MINUTES + " MINUTE WHERE kind = ? AND lease_owner = ?", kind, owner) == 1;
  }

  void release(String kind, String owner) {
    jdbc.update("UPDATE job_lease SET lease_owner = NULL, lease_until_utc = '1970-01-01 00:00:01' WHERE kind = ? AND lease_owner = ?", kind, owner);
  }
}
