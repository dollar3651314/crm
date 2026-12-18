package archfixture.outbox.notify;

/** B1：在"允许的包"里另写一个类直接写发件箱（以前整个包都放行；现在白名单按完整类名，照样报）。只在测试代码里。 */
public final class OtherWriter {
  private OtherWriter() {}

  public static final String SQL = "UPDATE mail_outbox SET status = 'SENT'";
}
