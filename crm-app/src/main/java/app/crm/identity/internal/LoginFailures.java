package app.crm.identity.internal;

import java.time.LocalDateTime;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 登录失败要落下去：失败次数、锁定时间、登录日志。
 *
 * <p><b>独立事务（{@code REQUIRES_NEW}）</b>：失败次数和锁定时间一定要先提交、再把错误抛给调用方。最早 {@code PortalAuthService.login}
 * 整个是 {@code @Transactional}，失败时抛 {@code BizException} 让事务回滚，计数跟着回滚，"错 5 次锁 15 分钟"永远不生效（AC-01-60）。
 * <p>现在 {@code login} 不再包外层事务（第 2 轮 🔴D）：比对密码、记失败都在事务外，只有登录成功那几步另开一个事务。
 * {@code REQUIRES_NEW} 留着兜底——万一以后有人在事务里调，计数也不会被回滚。但<b>不要在外层事务里调它</b>：那样一个请求要占两个连接，
 * 并发一高就把连接池占满（第 2 轮 🔴D 实测 12 个并发错误登录卡 30 秒；PR #23 联合审查 🟡1 注册路径同类第 2 次）。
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
    return record(customerId, emailLc, ip, null, reason, now);
  }

  /** 同上，带设备（{@link DeviceName}，crm-batch-b#1） */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public LocalDateTime record(Long customerId, String emailLc, String ip, String device, String reason, LocalDateTime now) {
    LocalDateTime until = null;
    if (customerId != null && "WRONG_PASSWORD".equals(reason)) {
      jdbc.update("UPDATE customer SET failed_count = failed_count + 1, updated_at = ? WHERE id = ?", now, customerId);
      Integer n = jdbc.queryForObject("SELECT failed_count FROM customer WHERE id = ?", Integer.class, customerId);
      if (n != null && n >= LOCK_AFTER) {
        until = now.plusMinutes(LOCK_MINUTES);
        jdbc.update("UPDATE customer SET locked_until = ?, failed_count = 0, updated_at = ? WHERE id = ?", until, now, customerId);
      }
    }
    jdbc.update("INSERT INTO customer_login_log (email_lc, customer_id, ip, device, ok, reason, at_utc) VALUES (?,?,?,?,?,?,?)", emailLc, customerId, ip, device,
        false, reason, now);
    return until;
  }
}
