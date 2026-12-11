package app.crm.identity.internal;

import java.time.LocalDateTime;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 登录失败要落下去：失败次数、锁定时间、登录日志。
 *
 * <p><b>必须独立事务</b>：{@code PortalAuthService.login} 是 {@code @Transactional}，失败时抛 {@code BizException} 让整个事务回滚——
 * 如果不另起事务，失败次数和锁定时间会跟请求一起回滚，"错 5 次锁 15 分钟"就永远不会生效（AC-01-60，本批用例发现）。
 * 所以这里用 {@code REQUIRES_NEW}：先提交计数和日志，再把错误抛给调用方。
 */
@Component
public class LoginFailures {
  /** 连续错几次锁定 */
  static final int LOCK_AFTER = 5;
  /** 锁多久 */
  static final int LOCK_MINUTES = 15;

  private final JdbcTemplate jdbc;

  public LoginFailures(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * 记一次失败：客户存在就加一次失败次数，到 5 次锁定 15 分钟并把计数清零；然后写一行登录日志。
   *
   * @return 这一次刚好被锁住时返回解锁时间，否则 null
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public LocalDateTime record(Long customerId, String emailLc, String ip, String reason, LocalDateTime now) {
    LocalDateTime until = null;
    if (customerId != null && "WRONG_PASSWORD".equals(reason)) {
      jdbc.update("UPDATE customer SET failed_count = failed_count + 1, updated_at = ? WHERE id = ?", now, customerId);
      Integer n = jdbc.queryForObject("SELECT failed_count FROM customer WHERE id = ?", Integer.class, customerId);
      if (n != null && n >= LOCK_AFTER) {
        until = now.plusMinutes(LOCK_MINUTES);
        jdbc.update("UPDATE customer SET locked_until = ?, failed_count = 0, updated_at = ? WHERE id = ?", until, now, customerId);
      }
    }
    jdbc.update("INSERT INTO customer_login_log (email_lc, customer_id, ip, ok, reason, at_utc) VALUES (?,?,?,?,?,?)", emailLc, customerId, ip, false,
        reason, now);
    return until;
  }
}
