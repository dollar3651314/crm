package app.crm.common.outbound;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.error.BizException;
import app.crm.common.outbound.OutboundGate.Channel;
import app.crm.mtsync.api.MtGatewayClient;
import app.crm.payment.api.TopUpPayout;
import app.crm.payment.topup.TopUpClient;
import app.crm.testsupport.TestClockConfig;
import com.sun.net.httpserver.HttpServer;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * 第 7 批 B7-6 演练模式（{@code crm restore --verify-only} 起的 crm-app，profile {@code test,verify}）：TopUP、MT5 网关、邮件只记录、不发出。
 * <p>本机起一个假服务数收到几次请求，TopUP 和网关都指向它，并且<b>给了地址和密钥</b>（测试属性压过 verify 里的置空）——
 * 没有闸门时这些调用真会打到假服务上（对照：不经 Spring、自己 new 的 TopUpClient 打得到），所以"发出 0 次"是闸门挡下的，不是没配密钥。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b76-verify-only")
@ActiveProfiles({"test", "verify"})
@Import(TestClockConfig.class)
class VerifyOnlyModeTest {
  static final AtomicInteger HITS = new AtomicInteger();
  static final HttpServer STUB;
  /** 测试里现生成的假凭据（每次随机，仓库里没有像密钥的常量） */
  static final String FAKE_KEY = "test-only-" + UUID.randomUUID();

  static {
    try {
      STUB = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
    STUB.createContext("/", ex -> {
      HITS.incrementAndGet();
      byte[] body = "{\"status\":\"PENDING\",\"withdrawal_no\":\"P1\",\"outcome\":\"DONE\",\"connected\":true,\"found\":[]}".getBytes(StandardCharsets.UTF_8);
      ex.sendResponseHeaders(200, body.length);
      ex.getResponseBody().write(body);
      ex.close();
    });
    STUB.start();
  }

  static String stubUrl() {
    return "http://127.0.0.1:" + STUB.getAddress().getPort();
  }

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    r.add("crm.payment.topup.url", VerifyOnlyModeTest::stubUrl);
    r.add("crm.payment.topup.key", () -> FAKE_KEY);
    r.add("crm.payment.topup.secret", () -> FAKE_KEY);
    r.add("CRM_GATEWAY_URL", VerifyOnlyModeTest::stubUrl);
    r.add("mt.gateway.token", () -> FAKE_KEY);
  }

  @AfterAll
  static void stop() {
    STUB.stop(0);
  }

  @Autowired TopUpPayout payout;
  @Autowired MtGatewayClient gateway;
  @Autowired RecordOnlyOutbound recorder;
  @Autowired JavaMailSender mail;

  @BeforeEach
  void reset() {
    HITS.set(0);
    recorder.clear();
  }

  @Test
  @DisplayName("B7-6 verify 模式下发一张付款 → 记录里有（TopUP POST /api/v1/withdrawals、出金单号），实际发出 0 次；按没发出返回")
  void payoutRecordedNotSent() {
    TopUpPayout.PayoutResponse r = payout.payout("TRC20", "TXverifyOnlyAddress", new BigDecimal("12.50"), "C1001", "W20261222-0001", "idem-1");
    assertThat(r.ok()).isFalse();
    assertThat(r.transport()).isTrue();
    assertThat(r.errorCode()).isEqualTo(TopUpClient.VERIFY_ONLY);
    assertThat(recorder.attempts()).singleElement().satisfies(a -> {
      assertThat(a.channel()).isEqualTo(Channel.TOPUP);
      assertThat(a.method()).isEqualTo("POST");
      assertThat(a.path()).isEqualTo("/api/v1/withdrawals");
      assertThat(a.ref()).isEqualTo("W20261222-0001");
    });
    // 查询也只记、查询串（单号）不进路径
    payout.queryByMerchantRef("W20261222-0001");
    assertThat(recorder.attempts()).hasSize(2).last().satisfies(a -> assertThat(a.path()).isEqualTo("/api/v1/withdrawals"));
    assertThat(HITS.get()).as("实际发到 TopUP 的次数").isZero();
    // 记录里不留地址、金额、客户号
    assertThat(recorder.attempts().toString()).doesNotContain("TXverifyOnlyAddress", "12.50", "C1001");
  }

  @Test
  @DisplayName("B7-6 对照：同样的地址和凭据，不经闸门的 TopUpClient 真的发得出去（假服务收到 1 次）——上一条的 0 次是闸门挡的")
  void controlWithoutGateSends() {
    TopUpClient direct = new TopUpClient(stubUrl(), FAKE_KEY, FAKE_KEY, false, Clock.systemUTC());
    direct.payout("TRC20", "TXverifyOnlyAddress", new BigDecimal("12.50"), "C1001", "W20261222-0001", "idem-1");
    assertThat(HITS.get()).isEqualTo(1);
    assertThat(recorder.attempts()).isEmpty();
  }

  @Test
  @DisplayName("B7-6 MT5 网关：资金命令、查成交、问状态都只记录，实际发出 0 次；资金命令按连不上（没发出）抛")
  void gatewayRecordedNotSent() {
    gateway.forgetStatus();
    assertThatThrownBy(() -> gateway.call("trade/balance", Map.of("login", 1001, "amount", "10.00", "comment", "CRM#T1")))
        .isInstanceOf(BizException.class).satisfies(e -> assertThat(((BizException) e).code()).isEqualTo("GATEWAY_UNREACHABLE"));
    assertThatThrownBy(() -> gateway.findBalanceDeals(1001, "CRM#T1", Instant.parse("2026-12-22T00:00:00Z"), Instant.parse("2026-12-22T01:00:00Z")))
        .isInstanceOf(BizException.class);
    assertThat(gateway.connected()).isFalse();
    assertThat(recorder.attempts()).extracting(RecordOnlyOutbound.Attempt::channel).containsOnly(Channel.MT5_GATEWAY);
    assertThat(recorder.attempts()).extracting(RecordOnlyOutbound.Attempt::path)
        .containsExactly("/internal/mt5/call", "/internal/deals/find", "/internal/status");
    assertThat(recorder.attempts().get(0).ref()).isEqualTo("trade/balance");
    assertThat(HITS.get()).as("实际发到网关的次数").isZero();
  }

  @Test
  @DisplayName("B7-6 邮件：JavaMailSender 换成只记录的实现，发信记一笔后按发送失败抛（发件箱不会记成已发送），不连邮件服务器")
  void mailRecordedNotSent() throws Exception {
    assertThat(mail).isInstanceOf(RecordOnlyMailSender.class);
    var m = mail.createMimeMessage();
    m.setSubject("x");
    m.setRecipients(jakarta.mail.Message.RecipientType.TO, "someone@example.test");
    assertThatThrownBy(() -> mail.send(m)).isInstanceOf(MailSendException.class).hasMessageContaining("VERIFY-ONLY");
    assertThat(recorder.attempts()).singleElement().satisfies(a -> assertThat(a.channel()).isEqualTo(Channel.SMTP));
    assertThat(recorder.attempts().toString()).doesNotContain("someone@example.test");
  }

  @Autowired app.crm.common.crypto.DocKeyCheck docKeyCheck;
  @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

  @Test
  @DisplayName("B7-6 证件密钥自检失败（Amos 12-23 定发高级提醒）：演练模式下提醒只记录（SMTP / ALERT），不写提醒行、不排邮件，发出 0 次")
  void docKeyAlertRecordedNotSent() {
    long alerts = jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE category = 'MON_DOC_KEY'", Long.class);
    long mails = jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'MONITOR_ALERT'", Long.class);
    byte[] k = new byte[32];
    new java.security.SecureRandom().nextBytes(k);
    // 仅测试：现生成的随机密钥，配置里只有 v99（表里没有样本）→ 演练模式不补样本 → 失败
    String b64 = java.util.Base64.getEncoder().encodeToString(k);
    var typo = new app.crm.common.crypto.DocCrypto("v99:" + b64, 99, b64);
    var rs = docKeyCheck.check(typo, false);
    assertThat(rs).anySatisfy(r -> assertThat(r.version()).isEqualTo(99)).noneMatch(app.crm.common.crypto.DocKeyCheck.Result::pass);
    assertThat(recorder.attempts()).hasSize(rs.size()).allSatisfy(a -> {
      assertThat(a.channel()).isEqualTo(Channel.SMTP);
      assertThat(a.method()).isEqualTo("ALERT");
      assertThat(a.path()).isEqualTo("MON_DOC_KEY");
    });
    assertThat(recorder.attempts()).extracting(RecordOnlyOutbound.Attempt::ref).contains("v99:NO_SAMPLE");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE category = 'MON_DOC_KEY'", Long.class)).as("不写提醒行").isEqualTo(alerts);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'MONITOR_ALERT'", Long.class)).as("不排邮件").isEqualTo(mails);
    assertThat(HITS.get()).isZero();
  }
}
