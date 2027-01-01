package app.crm.notify.mail;

import app.crm.common.time.ClockConfig;
import jakarta.mail.internet.MimeMessage;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 发送任务（技术方案 9.1、9.5）：每 2 秒取到期的待发邮件，先把状态从 PENDING 抢成 SENDING（多实例、手动 flush 同时跑也只发一次），
 * 发成功 → SENT 并清空正文（验证码不长期留在库里）；失败 → 1 分钟、5 分钟后各重试一次，第三次还失败 → FAILED，也清空正文。
 * 日志只记邮件编号、类别和失败的异常类型，不记收件人、正文。
 */
@Component
public class MailOutboxSender {
  private static final Logger log = LoggerFactory.getLogger(MailOutboxSender.class);
  private static final int[] RETRY_MINUTES = {1, 5};
  /** 一轮最多取几封 */
  static final int BATCH = 50;
  /** 验证码类（员工重新绑定 2FA、门户验证码）的发件箱类型：每轮先取 */
  static final String CODE_KINDS = "('STAFF_CODE','CUST_CODE')";

  private final JdbcTemplate jdbc;
  private final JavaMailSender sender;
  private final Clock clock;
  private final String from;

  public MailOutboxSender(JdbcTemplate jdbc, JavaMailSender sender, Clock clock, @Value("${crm.mail.from:}") String from) {
    this.jdbc = jdbc;
    this.sender = sender;
    this.clock = clock;
    this.from = from;
  }

  // 第一轮的延迟也从配置读：测试里设成 1 小时（以前写死 5 秒，测试只改了间隔，每个上下文起来 5 秒后后台照样发一轮，
  // 和用例里手动 flush 抢同一封信，Reset2faTest.AC_14_63 偶发 0 封；PR #15 测试审查 🟡4、C57）
  @Scheduled(fixedDelayString = "${crm.mail.poll-ms:2000}", initialDelayString = "${crm.mail.initial-delay-ms:5000}")
  public void scheduled() {
    try {
      flush();
    } catch (RuntimeException e) {
      log.warn("邮件发送任务这一轮出错：{}", e.getClass().getName());
    }
  }

  /** 把到期的都发一遍，返回发成功几封 */
  public int flush() {
    LocalDateTime now = ClockConfig.utc(clock);
    // crm-batch-b#1（遗留 通知 B3）：验证码先取。以前一轮按 id 取最早的 50 封，积压时验证码排在提醒、汇总后面，可能过了 5 分钟有效期才发出
    List<Long> ids = new java.util.ArrayList<>(jdbc.queryForList("SELECT id FROM mail_outbox WHERE status = 'PENDING' AND next_at <= ? AND kind IN "
        + CODE_KINDS + " ORDER BY id LIMIT ?", Long.class, now, BATCH));
    if (ids.size() < BATCH) {
      ids.addAll(jdbc.queryForList("SELECT id FROM mail_outbox WHERE status = 'PENDING' AND next_at <= ? AND kind NOT IN " + CODE_KINDS
          + " ORDER BY id LIMIT ?", Long.class, now, BATCH - ids.size()));
    }
    int ok = 0;
    for (long id : ids) {
      if (jdbc.update("UPDATE mail_outbox SET status = 'SENDING' WHERE id = ? AND status = 'PENDING'", id) != 1) continue;
      var row = jdbc.queryForMap("SELECT kind, to_addr, subject, body, attempts FROM mail_outbox WHERE id = ?", id);
      try {
        MimeMessage m = sender.createMimeMessage();
        MimeMessageHelper h = new MimeMessageHelper(m, false, StandardCharsets.UTF_8.name());
        if (!from.isBlank()) h.setFrom(from);
        h.setTo((String) row.get("to_addr"));
        h.setSubject((String) row.get("subject"));
        h.setText(row.get("body") == null ? "" : (String) row.get("body"), false);
        sender.send(m);
        jdbc.update("UPDATE mail_outbox SET status = 'SENT', body = NULL, sent_at = ?, attempts = attempts + 1 WHERE id = ?", ClockConfig.utc(clock), id);
        ok++;
      } catch (Exception e) {
        int attempts = ((Number) row.get("attempts")).intValue();
        if (attempts < RETRY_MINUTES.length) {
          jdbc.update("UPDATE mail_outbox SET status = 'PENDING', attempts = attempts + 1, next_at = ? WHERE id = ?",
              ClockConfig.utc(clock).plusMinutes(RETRY_MINUTES[attempts]), id);
        } else {
          // 放弃了也清空正文（PR #19 第 3 轮复审 🟢5：验证码、长邮件全文不留在库里，和发成功一样）
          jdbc.update("UPDATE mail_outbox SET status = 'FAILED', body = NULL, attempts = attempts + 1 WHERE id = ?", id);
        }
        log.warn("邮件 {}（{}）没发出去：{}，第 {} 次", id, row.get("kind"), e.getClass().getName(), attempts + 1);
      }
    }
    return ok;
  }
}
