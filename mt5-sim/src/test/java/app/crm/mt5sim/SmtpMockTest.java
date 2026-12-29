package app.crm.mt5sim;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;

/** 测试环境的假邮箱：收信、解中文标题和正文、按收件人查、清空（技术方案 9.5、12.4）。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "mt5-sim.smtp-port=-1")
@ActiveProfiles("test")
class SmtpMockTest {
  @LocalServerPort
  int port;
  @Autowired
  SmtpMock smtp;

  static String b64(String s) {
    return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
  }

  void send(String to, String raw) throws Exception {
    try (Socket s = new Socket(InetAddress.getLoopbackAddress(), smtp.port());
        BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))) {
      OutputStream out = s.getOutputStream();
      assertThat(in.readLine()).startsWith("220");
      for (String cmd : List.of("EHLO crm", "MAIL FROM:<noreply@example.test>", "RCPT TO:<" + to + ">", "DATA")) {
        out.write((cmd + "\r\n").getBytes(StandardCharsets.UTF_8));
        assertThat(in.readLine()).matches("^(250|354).*");
      }
      out.write((raw + "\r\n.\r\nQUIT\r\n").getBytes(StandardCharsets.UTF_8));
      assertThat(in.readLine()).startsWith("250");
    }
  }

  @Test
  void 收信_解码_按收件人查_清空() throws Exception {
    SimClient c = new SimClient(port);
    c.call("DELETE", "/sim/mails", null);
    send("A@example.test", "Subject: =?UTF-8?B?" + b64("邮箱验证码") + "?=\r\nContent-Type: text/plain; charset=UTF-8\r\n"
        + "Content-Transfer-Encoding: base64\r\n\r\n" + b64("你的验证码是 123456，10 分钟内有效。"));
    send("b@example.test", "Subject: =?UTF-8?Q?2FA_=E9=87=8D=E7=BD=AE?=\r\nContent-Transfer-Encoding: quoted-printable\r\n\r\n"
        + "=E5=B7=B2=E9=87=8D=E7=BD=AE=\r\n ok\r\n..dot");
    JsonNode a = c.simGet("/sim/mails?to=a@example.test").path("answer");
    assertThat(a.path("port").asInt()).isEqualTo(smtp.port());
    assertThat(a.path("mails")).hasSize(1);
    assertThat(a.path("mails").get(0).path("subject").asString()).isEqualTo("邮箱验证码");
    assertThat(a.path("mails").get(0).path("text").asString()).contains("123456");
    // 收到的时刻（crm 后台"模拟邮箱"页显示）：UTC ISO，就是刚才
    java.time.Instant at = java.time.Instant.parse(a.path("mails").get(0).path("receivedAt").asString());
    assertThat(java.time.Duration.between(at, java.time.Instant.now()).abs()).isLessThan(java.time.Duration.ofMinutes(1));
    JsonNode b = c.simGet("/sim/mails?to=b@example.test").path("answer").path("mails").get(0);
    assertThat(b.path("subject").asString()).isEqualTo("2FA 重置");
    assertThat(b.path("text").asString()).startsWith("已重置 ok").contains(".dot");
    assertThat(c.simGet("/sim/mails").path("answer").path("mails")).hasSize(2);
    c.sim("/sim/reset");
    assertThat(c.simGet("/sim/mails").path("answer").path("mails")).isEmpty();
  }
}
