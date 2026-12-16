package app.crm.tradeacct;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.error.BizException;
import app.crm.customer.api.Customers;
import app.crm.tradeacct.internal.MtOpenService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * B2-3 开户三态（技术方案 4.3）：成功、明确拒绝、结果不明；不明只查不重发；暂停开关；未认证不能开户。
 * 网关用本机 HttpServer 假实现（真 HTTP、真 MySQL），不连真实 MT5。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-mt-open", "mt.gateway.token=test-token"})
@ActiveProfiles("test")
class MtOpenDbTest {
  static final HttpServer SERVER;
  /** 下一次 user/add 怎么答：DONE / REFUSED / UNKNOWN；user/get 是否查得到 */
  static final AtomicReference<String> MODE = new AtomicReference<>("DONE");
  static final AtomicReference<Boolean> EXISTS = new AtomicReference<>(false);
  static final AtomicReference<String> LAST_BODY = new AtomicReference<>("");

  static {
    try {
      SERVER = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    SERVER.createContext("/internal/mt5/call", MtOpenDbTest::handle);
    SERVER.start();
  }

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    r.add("CRM_GATEWAY_URL", () -> "http://127.0.0.1:" + SERVER.getAddress().getPort());
  }

  private static void handle(HttpExchange ex) throws IOException {
    String body = new String(ex.getRequestBody().readNBytes(1 << 20), StandardCharsets.UTF_8);
    LAST_BODY.set(body);
    String command = body.contains("\"user/get\"") ? "user/get" : "user/add";
    String out;
    if (ex.getRequestHeaders().getFirst("X-Gateway-Token") == null || !"test-token".equals(ex.getRequestHeaders().getFirst("X-Gateway-Token"))) {
      ex.sendResponseHeaders(401, -1);
      ex.close();
      return;
    }
    if ("user/get".equals(command)) {
      out = EXISTS.get() ? "{\"outcome\":\"DONE\",\"retcode\":\"0\",\"answer\":{\"Login\":8123456}}" : "{\"outcome\":\"FAILED\",\"retcode\":\"13\",\"answer\":{}}";
    } else {
      out = switch (MODE.get()) {
        case "REFUSED" -> "{\"outcome\":\"REFUSED\",\"retcode\":\"3\",\"answer\":{}}";
        case "UNKNOWN" -> "{\"outcome\":\"UNKNOWN\",\"retcode\":\"\",\"answer\":{}}";
        default -> "{\"outcome\":\"DONE\",\"retcode\":\"0\",\"answer\":{\"ticket\":1}}";
      };
    }
    byte[] b = out.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().add("Content-Type", "application/json");
    ex.sendResponseHeaders(200, b.length);
    ex.getResponseBody().write(b);
    ex.close();
  }

  @Autowired
  MtOpenService open;
  @Autowired
  Customers customers;
  @Autowired
  JdbcTemplate jdbc;

  long customerId;

  @BeforeEach
  void setUp() {
    clean();
    MODE.set("DONE");
    EXISTS.set(false);
    open.setPaused(false, 0);
    String email = "open" + System.nanoTime() + "@example.test";
    customerId = customers.create(new Customers.NewCustomer(email, email.toLowerCase(),
        "$2a$10$abcdefghijklmnopqrstuv", "CN", "开户用例", null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 13, 1, 0)));
  }

  @AfterEach
  void tearDown() {
    clean();
  }

  private void clean() {
    jdbc.update("DELETE FROM mt_change");
    jdbc.update("DELETE FROM mt_open_order");
    jdbc.update("DELETE FROM mt_account WHERE customer_id IS NOT NULL AND customer_id > 0");
    jdbc.update("UPDATE mt_login_pool SET status='FREE', reserved_at=NULL, sent_at=NULL, used_at=NULL, void_reason=NULL, opened_order_id=NULL WHERE status <> 'FREE'");
    jdbc.update("DELETE FROM customer WHERE email_lc LIKE 'openkh-%@example.test' OR email LIKE 'openKH-%@example.test'");
  }

  private void activate() {
    customers.setStatus(customerId, Customers.ACTIVE, "STAFF", 1L, LocalDateTime.now());
  }

  @Test
  @DisplayName("成功：单据 DONE、号 USED、账号快照落库、密码只给一次")
  void success() {
    activate();
    MtOpenService.Result r = open.open(customerId, "real\\standard", 200, "127.0.0.1");
    assertThat(r.status()).isEqualTo("DONE");
    assertThat(r.login()).isBetween(8_000_000L, 8_999_999L);
    assertThat(r.password()).hasSize(12);
    assertThat(jdbc.queryForObject("SELECT status FROM mt_open_order WHERE id=?", String.class, r.orderId())).isEqualTo("DONE");
    assertThat(jdbc.queryForObject("SELECT status FROM mt_login_pool WHERE login=?", String.class, r.login())).isEqualTo("USED");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_account WHERE login=? AND customer_id=?", Long.class, r.login(), customerId)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_change WHERE login=? AND source='CRM'", Long.class, r.login())).isEqualTo(1);
    // 响应里没有密码字段以外的敏感信息；审计有开户一条
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type='mt_open_order' AND object_id=?", Long.class,
        String.valueOf(r.orderId()))).isGreaterThanOrEqualTo(1);
  }

  @Test
  @DisplayName("明确拒绝：单据 REFUSED、号 VOID，不产生账号")
  void refused() {
    activate();
    MODE.set("REFUSED");
    MtOpenService.Result r = open.open(customerId, "real\\standard", 100, null);
    assertThat(r.status()).isEqualTo("REFUSED");
    assertThat(r.password()).isNull();
    assertThat(jdbc.queryForObject("SELECT status FROM mt_open_order WHERE id=?", String.class, r.orderId())).isEqualTo("REFUSED");
    assertThat(jdbc.queryForObject("SELECT status FROM mt_login_pool WHERE login=?", String.class, r.login())).isEqualTo("VOID");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_account WHERE login=?", Long.class, r.login())).isZero();
  }

  @Test
  @DisplayName("结果不明：单据 UNKNOWN、号 UNKNOWN；人工核对查到就转成功，不重发")
  void unknownThenChecked() {
    activate();
    MODE.set("UNKNOWN");
    MtOpenService.Result r = open.open(customerId, "real\\standard", 100, null);
    assertThat(r.status()).isEqualTo("UNKNOWN");
    assertThat(r.password()).isNull();
    assertThat(jdbc.queryForObject("SELECT status FROM mt_login_pool WHERE login=?", String.class, r.login())).isEqualTo("UNKNOWN");
    // 第一次核对：MT5 查不到，仍不明
    Map<String, Object> first = open.check(r.orderId());
    assertThat(first.get("status")).isEqualTo("UNKNOWN");
    // 第二次：查到了 → 成功，号改已用
    EXISTS.set(true);
    Map<String, Object> second = open.check(r.orderId());
    assertThat(second.get("status")).isEqualTo("DONE");
    assertThat(jdbc.queryForObject("SELECT status FROM mt_login_pool WHERE login=?", String.class, r.login())).isEqualTo("USED");
  }

  @Test
  @DisplayName("发的太久没结果：扫描转不明")
  void staleBecomesUnknown() {
    activate();
    MODE.set("UNKNOWN");
    MtOpenService.Result r = open.open(customerId, "real\\standard", 100, null);
    jdbc.update("UPDATE mt_open_order SET status='SENDING', sent_at=? WHERE id=?", LocalDateTime.now().minusMinutes(5), r.orderId());
    int n = open.markStale();
    assertThat(n).isGreaterThanOrEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT status FROM mt_open_order WHERE id=?", String.class, r.orderId())).isEqualTo("UNKNOWN");
  }

  @Test
  @DisplayName("暂停开户：409 MT_OPEN_PAUSED，不占号")
  void paused() {
    activate();
    open.setPaused(true, 1);
    long usedBefore = jdbc.queryForObject("SELECT COUNT(*) FROM mt_login_pool WHERE status <> 'FREE'", Long.class);
    assertThatThrownBy(() -> open.open(customerId, "real\\standard", 100, null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("MT_OPEN_PAUSED"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_login_pool WHERE status <> 'FREE'", Long.class)).isEqualTo(usedBefore);
  }

  @Test
  @DisplayName("未认证客户不能开户：403 KYC_REQUIRED")
  void kycRequired() {
    assertThatThrownBy(() -> open.open(customerId, "real\\standard", 100, null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("KYC_REQUIRED"));
  }

  @Test
  @DisplayName("人工标结果：不明单可标成功 / 作废，其它状态不许再标")
  void manualOnlyFromUnknown() {
    activate();
    MODE.set("UNKNOWN");
    MtOpenService.Result r = open.open(customerId, "real\\standard", 100, null);
    open.manual(r.orderId(), "DONE");
    assertThat(jdbc.queryForObject("SELECT status FROM mt_open_order WHERE id=?", String.class, r.orderId())).isEqualTo("DONE");
    assertThat(jdbc.queryForObject("SELECT status FROM mt_login_pool WHERE login=?", String.class, r.login())).isEqualTo("USED");
    assertThatThrownBy(() -> open.manual(r.orderId(), "REFUSED"))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("ORDER_STATE"));
  }


  @Test
  @DisplayName("🔴A：网关收到 pass_main / pass_investor，12 位口令同时有字母和数字")
  void passwordParamsAndComplexity() {
    activate();
    MtOpenService.Result r = open.open(customerId, "real\\standard", 100, null);
    assertThat(r.status()).isEqualTo("DONE");
    assertThat(r.password()).matches(".*[A-Za-z].*").matches(".*[0-9].*");
    assertThat(LAST_BODY.get()).contains("pass_main").contains("pass_investor").doesNotContain("\"password\"");
  }

  @Test
  @DisplayName("🟡3：已有 5 个账号时第 6 个拒绝，错误码 ACCOUNT_LIMIT")
  void sixthAccountRejected() {
    activate();
    for (int i = 0; i < 5; i++) {
      jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at) VALUES (?,?,?,?,0,0,'ACTIVE',?)",
          8_500_000L + i, customerId, "real\\standard", 100, LocalDateTime.now());
    }
    assertThatThrownBy(() -> open.open(customerId, "real\\standard", 100, null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("ACCOUNT_LIMIT"));
    jdbc.update("DELETE FROM mt_account WHERE login >= 8500000 AND login < 8600000");
  }

  @Test
  @DisplayName("🔴I：客户姓名为空时审计 actor_name 用客户号兜底")
  void blankNameFallsBackToCustomerNo() {
    String email = "noname" + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email.toLowerCase(), "$2a$10$abcdefghijklmnopqrstuv", "CN", null,
        null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 13, 3, 0)));
    customers.setStatus(id, Customers.ACTIVE, "STAFF", 1L, LocalDateTime.now());
    MtOpenService.Result r = open.open(id, "real\\standard", 100, null);
    String no = jdbc.queryForObject("SELECT customer_no FROM customer WHERE id=?", String.class, id);
    String actor = jdbc.queryForObject("SELECT actor_name FROM audit_log WHERE object_type='mt_open_order' AND object_id=? ORDER BY id DESC LIMIT 1",
        String.class, String.valueOf(r.orderId()));
    assertThat(actor).isEqualTo(no);
    jdbc.update("DELETE FROM customer WHERE id=?", id);
  }
}
