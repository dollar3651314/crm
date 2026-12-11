package appx;

import app.crm.notify.internal.MailOutbox;
import app.crm.notify.internal.TemplateRepo;
import java.time.LocalDateTime;

/**
 * PR #19 测试审查 🟡2 的 B2：类放在 app.crm 以外的包（检查只导入 app.crm、只扫 app.crm. 前缀时放行）。
 * MailEntryTest、OutboxSqlTest 的反例用它证明"范围是整个目录，不按包前缀"。只在测试代码里，不进生产 jar。
 */
public final class OutsideBypass {
  private OutsideBypass() {}

  /** 绕过 TemplateMailer 直接写发件箱（M1） */
  public static void send(MailOutbox o) {
    o.enqueueRaw("X", "a@example.test", "s", "b");
  }

  /** 绕过 Templates.save 直接插模板新版本（运维安全审查 🟡3） */
  public static void insert(TemplateRepo r) {
    r.insert("STAFF_INVITE", "zh", 2, "s", "b", 1L, LocalDateTime.now());
  }

  /** 删发件箱（M2） */
  public static final String SQL = "DELETE FROM mail_outbox";
}
