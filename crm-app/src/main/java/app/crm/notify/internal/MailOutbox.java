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

  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(MailOutbox.class);
  /** V7 放宽后的 subject 列：VARCHAR(2100)（按字） */
  public static final int SUBJECT_COL = 2100;

  public MailOutbox(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  /**
   * 在当前事务里排一封信（只给 TemplateMailer 用）。V7 把 subject 放宽到 VARCHAR(2100)、body 放宽到 MEDIUMTEXT（PR #19 测试审查 🔴1；
   * Amos 2026-12-11 同意用只放宽的 MODIFY），保存模板时又按"每个变量取最长的值"限住了整封信（TemplateText.RENDERED_*_MAX），所以一律写原来的两列。
   * 返回这封信在发件箱的 id（第 1 批 D4-c：提醒邮箱的测试邮件按它取最终状态）。
   */
  public long enqueueRaw(String kind, String to, String subject, String body) {
    var now = ClockConfig.utc(clock);
    // 兜底（PR #19 复审 🟡3 默认：启动检查对 TOO_LONG_RENDERED 只告警、照常启动）：有人直接改库写了展开后超长的主题时，截到列宽再写，
    // 不让 Data too long 把整笔业务（重置 2FA、邀请……）弄成 500。正文 MEDIUMTEXT 装得下模板表能存的最坏情况（4000 字 × 变量最长值），不用截。
    if (subject.codePointCount(0, subject.length()) > SUBJECT_COL) {
      log.warn("邮件主题超过发件箱的 {} 字，截短后发出（{}）；检查通知模板", SUBJECT_COL, kind);
      subject = subject.substring(0, subject.offsetByCodePoints(0, SUBJECT_COL));
    }
    String subj = subject;
    var keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
    jdbc.update(con -> {
      var ps = con.prepareStatement("INSERT INTO mail_outbox (kind, to_addr, subject, body, status, attempts, next_at, created_at)"
          + " VALUES (?,?,?,?, 'PENDING', 0, ?, ?)", java.sql.Statement.RETURN_GENERATED_KEYS);
      ps.setString(1, kind);
      ps.setString(2, to);
      ps.setString(3, subj);
      ps.setString(4, body);
      ps.setObject(5, now);
      ps.setObject(6, now);
      return ps;
    }, keys);
    Number id = keys.getKey();
    if (id == null) throw new IllegalStateException("发件箱没有返回新信的 id");
    return id.longValue();
  }
}
