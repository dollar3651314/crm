package archfixture.mail;

import app.crm.notify.internal.MailOutbox;

/**
 * MailEntryTest 的反例 ⑥：别的包里起一个同名的 TemplateMailer（简单名一样、全名不一样），照样要报；
 * 它还多了一个能发自定义正文的公开方法 sendRaw，公开方法检查也要报。
 * PR #19 测试审查 🟡2 的 B4（同名重载 send 发自定义正文）、B5（包内可见的 raw）也放在这里：方法按"名字 + 参数类型"比、非 private 的都算。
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

  /** B4：和允许的 send 同名，参数不一样（只按方法名比时放行） */
  public void send(String kind, String to, String subject, String body) {
    o.enqueueRaw(kind, to, subject, body);
  }

  /** B5：包内可见（只查 public 时放行），同包别的类能调 */
  void raw(String to, String body) {
    o.enqueueRaw("X", to, "s", body);
  }

  /** private 的不算 API（只能自己用） */
  private void helper() {}

  /** 反例 ⑦：TemplateMailer 的嵌套类也不算 TemplateMailer 自己（只豁免全名完全相同的那一个类） */
  static final class Leak {
    static void go(MailOutbox o) {
      o.enqueueRaw("X", "a@example.test", "s", "b");
    }
  }
}
