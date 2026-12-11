package archfixture.outbox.notify;

/** OutboxSqlTest 的正例：在"允许的包"里写发件箱（反例测试里把 archfixture.outbox.notify 当成允许的包） */
public final class OutboxWriter {
  private OutboxWriter() {}

  public static final String SQL = "INSERT INTO mail_outbox (kind, to_addr) VALUES (?, ?)";
}
