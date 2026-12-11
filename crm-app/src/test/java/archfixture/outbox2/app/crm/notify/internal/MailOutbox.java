package archfixture.outbox2.app.crm.notify.internal;

/** OutboxSqlTest 反例：简单名和白名单里的 MailOutbox 一样、全名不一样，照样只许 SELECT（白名单按全名）。只在测试代码里。 */
public final class MailOutbox {
  private MailOutbox() {}

  public static final String SQL = "INSERT INTO mail_outbox (kind, to_addr) VALUES (?, ?)";
}
