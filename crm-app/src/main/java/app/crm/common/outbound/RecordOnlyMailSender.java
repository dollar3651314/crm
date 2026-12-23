package app.crm.common.outbound;

import app.crm.common.guard.NonProductionOnly;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.io.InputStream;
import java.util.Properties;
import org.springframework.context.annotation.Profile;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

/**
 * 演练模式（{@code verify} profile）的邮件：换掉 Spring Boot 自动配置的 JavaMailSender（那边是 {@code @ConditionalOnMissingBean}），
 * 每封信只记一笔（渠道 SMTP、不记收件人和正文）、<b>不连邮件服务器</b>，然后按"发送失败"抛出——发件箱照常重试、最后记失败，
 * 库里不会出现"已发送"的假记录（第 7 批 B7-6）。
 */
@Component
@Profile("verify")
@NonProductionOnly
public class RecordOnlyMailSender implements JavaMailSender {
  private final RecordOnlyOutbound recorder;

  public RecordOnlyMailSender(RecordOnlyOutbound recorder) {
    this.recorder = recorder;
  }

  @Override
  public MimeMessage createMimeMessage() {
    return new MimeMessage(Session.getInstance(new Properties()));
  }

  @Override
  public MimeMessage createMimeMessage(InputStream contentStream) {
    try {
      return new MimeMessage(Session.getInstance(new Properties()), contentStream);
    } catch (jakarta.mail.MessagingException e) {
      throw new MailSendException("邮件内容读不了", e);
    }
  }

  @Override
  public void send(MimeMessage... mimeMessages) {
    for (int i = 0; i < mimeMessages.length; i++) recorder.record(OutboundGate.Channel.SMTP, "SEND", "message", "");
    throw new MailSendException("VERIFY-ONLY：演练模式只记录、不发邮件");
  }

  @Override
  public void send(SimpleMailMessage... simpleMessages) {
    for (int i = 0; i < simpleMessages.length; i++) recorder.record(OutboundGate.Channel.SMTP, "SEND", "message", "");
    throw new MailSendException("VERIFY-ONLY：演练模式只记录、不发邮件");
  }
}
