package app.crm.notify.internal;

import app.crm.common.time.ClockConfig;
import java.time.Clock;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 往发件箱（{@code mail_outbox}）排一封信：和业务同一事务（技术方案 9.1）。发送任务 {@code notify.mail.MailOutboxSender} 每 2 秒取待发的发出。
 *
 * <p><b>只有 {@code notify.api.TemplateMailer} 能调这里</b>（第 1 批 D3b，机器检查 M1，{@code MailEntryTest} 用 ArchUnit 读编译后的类核对）：
 * 业务代码只能按模板键发信，正文来自通知模板、变量值一律转义，不能自己拼一段正文绕过模板。原来的公开入口 {@code Mail.enqueue(kind, to, subject, body)} 已删掉。
 * 别的模块本来就碰不到 {@code internal} 包（ModuleBoundaryTest）；M1 管的是 notify 模块自己里面的类。
 */
@Component
public final class MailOutbox {
  private final JdbcTemplate jdbc;
  private final Clock clock;

  public MailOutbox(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  /** 在当前事务里排一封信（只给 TemplateMailer 用） */
  public void enqueueRaw(String kind, String to, String subject, String body) {
    var now = ClockConfig.utc(clock);
    jdbc.update("INSERT INTO mail_outbox (kind, to_addr, subject, body, status, attempts, next_at, created_at) VALUES (?,?,?,?, 'PENDING', 0, ?, ?)",
        kind, to, subject, body, now, now);
  }
}
