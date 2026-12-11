package archfixture.mail;

import app.crm.notify.internal.MailOutbox;

/**
 * MailEntryTest 的反例 ⑥：别的包里起一个同名的 TemplateMailer（简单名一样、全名不一样），照样要报；
 * 它还多了一个能发自定义正文的公开方法 sendRaw，公开方法检查也要报。
 */
public final class TemplateMailer {
  private final MailOutbox o;

  public TemplateMailer(MailOutbox o) {
    this.o = o;
  }

  public void send(app.crm.notify.api.TemplateKey key, String to, app.crm.notify.api.MailVars vars) {}

  public void sendRaw(String to, String subject, String body) {
    o.enqueueRaw("X", to, subject, body);
  }

  /** 反例 ⑦：TemplateMailer 的嵌套类也不算 TemplateMailer 自己（只豁免全名完全相同的那一个类） */
  static final class Leak {
    static void go(MailOutbox o) {
      o.enqueueRaw("X", "a@example.test", "s", "b");
    }
  }
}
