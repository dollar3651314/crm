package archfixture.outbox.notifyx;

/** OutboxSqlTest 的反例：包名只是以允许的包名开头（notifyx 不是 notify），照样要报 */
public final class LookAlike {
  private LookAlike() {}

  public static final String SQL = "INSERT INTO mail_outbox (kind, to_addr) VALUES (?, ?)";
}
