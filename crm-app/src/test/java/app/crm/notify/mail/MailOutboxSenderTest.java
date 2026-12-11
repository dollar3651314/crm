package app.crm.notify.mail;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.notify.internal.MailOutbox;
import app.crm.notify.fake.FakeSmtp;
import app.crm.testsupport.MutableClock;
import app.crm.testsupport.TestClockConfig;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** 邮件发送队列（技术方案 9.1、9.5）：发出后清空正文；SMTP 临时失败 → 1、5 分钟后各重试一次，三次都失败 → 失败。 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-mail-outbox")
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class MailOutboxSenderTest {
  static final FakeSmtp SMTP = new FakeSmtp().start();

  @DynamicPropertySource
  static void mail(DynamicPropertyRegistry r) {
    r.add("spring.mail.port", SMTP::port);
  }

  @Autowired
  MailOutbox mail;
  @Autowired
  MailOutboxSender sender;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  MutableClock clock;

  @Test
  @DisplayName("发成功：状态已发、正文清空；前两次失败第三次成功；三次都失败标失败")
  void 发送和重试() {
    clock.set(Instant.parse("2026-12-09T08:00:00Z"));
    // 别的用例类留下的待发邮件（发往别的 SMTP 模拟端口）先清走，只数这个用例自己的
    jdbc.update("UPDATE mail_outbox SET status = 'FAILED' WHERE status IN ('PENDING', 'SENDING')");
    SMTP.reset();
    String n = String.valueOf(System.nanoTime());
    mail.enqueueRaw("TEST", "a" + n + "@example.test", "主题", "正文 123456");
    assertThat(sender.flush()).isEqualTo(1);
    assertThat(SMTP.messages).hasSize(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE to_addr = ? AND status = 'SENT' AND body IS NULL", Integer.class, "a" + n + "@example.test"))
        .isEqualTo(1);

    SMTP.reset();
    SMTP.failFirst.set(2);
    mail.enqueueRaw("TEST", "b" + n + "@example.test", "主题", "正文");
    assertThat(sender.flush()).isZero();
    clock.advance(Duration.ofSeconds(59));
    assertThat(sender.flush()).isZero(); // 1 分钟没到不重试
    clock.advance(Duration.ofSeconds(1));
    assertThat(sender.flush()).isZero();
    clock.advance(Duration.ofMinutes(5));
    assertThat(sender.flush()).isEqualTo(1);

    SMTP.reset();
    SMTP.failFirst.set(3);
    mail.enqueueRaw("TEST", "c" + n + "@example.test", "主题", "正文");
    sender.flush();
    clock.advance(Duration.ofMinutes(1));
    sender.flush();
    clock.advance(Duration.ofMinutes(5));
    sender.flush();
    assertThat(jdbc.queryForObject("SELECT status FROM mail_outbox WHERE to_addr = ?", String.class, "c" + n + "@example.test")).isEqualTo("FAILED");
  }
}
