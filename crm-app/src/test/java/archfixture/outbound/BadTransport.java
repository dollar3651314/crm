package archfixture.outbound;

/** 反例 Y3：直接用 jakarta.mail.Transport 发信（绕开 JavaMailSender Bean） */
public class BadTransport {
  void go(jakarta.mail.Message m) throws Exception {
    jakarta.mail.Transport.send(m);
  }
}
