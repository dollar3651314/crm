package app.crm.notify.api;

import app.crm.common.time.ClockConfig;
import java.time.Clock;
import java.util.Arrays;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 发邮件的入口（技术方案 9.1 的简化版，第 1 批 B）：业务事务里只往 {@code mail_outbox} 写一行，和业务一起提交；
 * 发送任务（{@code notify.mail.MailOutboxSender}）每 2 秒取待发的，经 SMTP 发出。测试环境的 SMTP 是假邮箱（mt5-sim 里的 SMTP 模拟，只收不发）。
 * 通知模板、站内信、按语言选模板在第 1 批的通知底座里做，这里的正文中英两段都写。
 */
@Component
public class Mail {
  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final List<String> securityAlertEmails;

  public Mail(JdbcTemplate jdbc, Clock clock, @Value("${crm.security-alert-emails:}") String alertEmails) {
    this.jdbc = jdbc;
    this.clock = clock;
    this.securityAlertEmails = Arrays.stream(alertEmails.split("[,，;\\s]+")).map(String::strip).filter(s -> s.contains("@")).toList();
  }

  /** 在当前事务里排一封信 */
  public void enqueue(String kind, String to, String subject, String body) {
    var now = ClockConfig.utc(clock);
    jdbc.update("INSERT INTO mail_outbox (kind, to_addr, subject, body, status, attempts, next_at, created_at) VALUES (?,?,?,?, 'PENDING', 0, ?, ?)",
        kind, to, subject, body, now, now);
  }

  /** 安全类提醒：发给 {@code SECURITY_ALERT_EMAILS} 里的每个地址（只从环境变量读，后台改不了，11.1、G-4）；没配就不发、记 ERROR，返回发了几封 */
  public int securityAlert(String kind, String subject, String body) {
    // 没配收件人（只可能在非生产：生产没填拒绝启动）时一封都发不出去，记 ERROR 让人看得见（PR #8 运维安全 🟡4）
    if (securityAlertEmails.isEmpty()) org.slf4j.LoggerFactory.getLogger(Mail.class).error("没有安全类提醒收件人（SECURITY_ALERT_EMAILS 为空）：{} 这封提醒没发出去", kind);
    for (String to : securityAlertEmails) enqueue(kind, to, subject, body);
    return securityAlertEmails.size();
  }

  public List<String> securityAlertEmails() {
    return securityAlertEmails;
  }
}
