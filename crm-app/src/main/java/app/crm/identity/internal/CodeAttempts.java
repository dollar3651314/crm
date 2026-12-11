package app.crm.identity.internal;

import java.time.LocalDateTime;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 邮箱验证码输错一次要落下去（PR-③ 返工 🔴1）。
 *
 * <p><b>必须独立事务</b>：{@code PortalAuthService.register} / {@code resetPassword} 是 {@code @Transactional}，验证码不对时抛
 * {@code BizException} 让整个事务回滚——如果计数不另起事务，{@code tries} 会跟着回滚，"错 5 次作废"永远到不了，
 * 验证码就可以无限猜（审查实测连错 8 次 tries 仍为 0、第 9 次输对就过了）。这里用 {@code REQUIRES_NEW}：先提交计数，再把错误抛给调用方。
 *
 * <p>条件更新 {@code AND used_at IS NULL AND tries < ?}：已经用掉 / 已作废的码不再累计；并发时两个请求各加一次，不会丢。
 */
@Component
public class CodeAttempts {
  private final JdbcTemplate jdbc;

  public CodeAttempts(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /** 记一次输错，返回记完之后的次数（读不到就返回 maxTries，按已作废处理） */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public int fail(long codeId, int maxTries, LocalDateTime now) {
    // 先算 used_at、再 +1：MySQL 的 SET 是从左到右赋值，后面的表达式会看到前面刚写进去的值。
    // 反过来写（先 tries = tries + 1）会让 CASE 看到已经加过的数，第 4 次就把码作废（审查用例实测 tries 只到 4）。
    jdbc.update("UPDATE customer_email_code SET used_at = CASE WHEN tries + 1 >= ? THEN ? ELSE used_at END, tries = tries + 1"
        + " WHERE id = ? AND used_at IS NULL AND tries < ?", maxTries, now, codeId, maxTries);
    Integer n = jdbc.queryForObject("SELECT tries FROM customer_email_code WHERE id = ?", Integer.class, codeId);
    return n == null ? maxTries : n;
  }
}
