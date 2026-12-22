package app.crm.notify.mail;

import app.crm.notify.api.MailHealth;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** {@link MailHealth} 的实现（第 6 批 B6-7）：按发件箱编号从新到旧看最近 max 封发完的信。编号是排进发件箱的顺序，不是发完的顺序【推断：够判"连续失败"】。 */
@Component
class MailHealthImpl implements MailHealth {
  private final JdbcTemplate jdbc;

  MailHealthImpl(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public int trailingFailures(int max) {
    List<String> last = jdbc.queryForList("SELECT status FROM mail_outbox WHERE status IN ('SENT','FAILED') ORDER BY id DESC LIMIT ?", String.class, Math.max(1, max));
    int n = 0;
    for (String s : last) {
      if (!"FAILED".equals(s)) break;
      n++;
    }
    return n;
  }
}
