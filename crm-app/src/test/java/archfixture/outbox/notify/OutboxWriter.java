package archfixture.outbox.notify;

/** OutboxSqlTest 的正例：反例测试里把这个类（按全名）登记成"只许 INSERT"，它不报 */
public final class OutboxWriter {
  private OutboxWriter() {}

  public static final String SQL = "INSERT INTO mail_outbox (kind, to_addr) VALUES (?, ?)";
}
