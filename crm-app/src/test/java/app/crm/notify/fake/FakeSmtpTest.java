package app.crm.notify.fake;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** SMTP 模拟：只收不发；前 N 次失败（技术方案 9.5、12.4）。 */
class FakeSmtpTest {

  /** 按 SMTP 对话发一封信，返回每一步的应答码。 */
  static List<String> send(int port, String to, String body) throws Exception {
    List<String> codes = new ArrayList<>();
    try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port);
        BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))) {
      OutputStream out = s.getOutputStream();
      codes.add(in.readLine().substring(0, 3));
      for (String cmd : List.of("EHLO crm", "MAIL FROM:<noreply@example.test>", "RCPT TO:<" + to + ">", "DATA")) {
        out.write((cmd + "\r\n").getBytes(StandardCharsets.UTF_8));
        String r = in.readLine().substring(0, 3);
        codes.add(r);
        if (r.startsWith("4") || r.startsWith("5")) return codes;
      }
      out.write(("Subject: test\r\n\r\n" + body + "\r\n.\r\nQUIT\r\n").getBytes(StandardCharsets.UTF_8));
      codes.add(in.readLine().substring(0, 3));
    }
    return codes;
  }

  @Test
  void 收信_前N次临时失败() throws Exception {
    try (FakeSmtp smtp = new FakeSmtp().start()) {
      smtp.failFirst.set(2);
      assertThat(send(smtp.port(), "a@example.test", "1")).endsWith("451");
      assertThat(send(smtp.port(), "a@example.test", "2")).endsWith("451");
      assertThat(send(smtp.port(), "a@example.test", "3")).endsWith("250");
      assertThat(smtp.rejected.get()).isEqualTo(2);
      assertThat(smtp.messages).hasSize(1);
      assertThat(smtp.messages.get(0).to()).containsExactly("a@example.test");
      assertThat(smtp.messages.get(0).data()).contains("Subject: test").contains("3");
    }
  }
}
