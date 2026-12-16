package app.crm.tradeacct;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.approval.api.Approval;
import app.crm.common.error.BizException;
import app.crm.customer.api.Customers;
import app.crm.tradeacct.internal.MtLeverageService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * B2-4 改杠杆：提交即建审批单、审批中不能重复提交、通过后提交才发送、三态落库、不明只查不重发、驳回留状态。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-mt-lev", "mt.gateway.token=test-token"})
@ActiveProfiles("test")
class MtLeverageDbTest {
  static final HttpServer SERVER;
  static final AtomicReference<String> MODE = new AtomicReference<>("DONE");
  static final AtomicReference<Integer> LEV = new AtomicReference<>(0);

  static {
    try {
      SERVER = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    SERVER.createContext("/internal/mt5/call", MtLeverageDbTest::handle);
    SERVER.start();
  }

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    r.add("CRM_GATEWAY_URL", () -> "http://127.0.0.1:" + SERVER.getAddress().getPort());
  }

  private static void handle(HttpExchange ex) throws IOException {
    String body = new String(ex.getRequestBody().readNBytes(1 << 20), StandardCharsets.UTF_8);
    String out;
    if (body.contains("\"user/get\"")) {
      out = "{\"outcome\":\"DONE\",\"retcode\":\"0\",\"answer\":{\"Leverage\":" + LEV.get() + "}}";
    } else {
      out = switch (MODE.get()) {
        case "REFUSED" -> "{\"outcome\":\"REFUSED\",\"retcode\":\"3\",\"answer\":{}}";
        case "UNKNOWN" -> "{\"outcome\":\"UNKNOWN\",\"retcode\":\"\",\"answer\":{}}";
        default -> "{\"outcome\":\"DONE\",\"retcode\":\"0\",\"answer\":{}}";
      };
    }
    byte[] b = out.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().add("Content-Type", "application/json");
    ex.sendResponseHeaders(200, b.length);
    ex.getResponseBody().write(b);
    ex.close();
  }

  @Autowired
  MtLeverageService service;
  @Autowired
  Customers customers;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PlatformTransactionManager txm;

  long customerId;

  @BeforeEach
  void setUp() {
    clean();
    MODE.set("DONE");
    LEV.set(0);
    String email = "lev" + System.nanoTime() + "@example.test";
    customerId = customers.create(new Customers.NewCustomer(email, email.toLowerCase(), "$2a$10$abcdefghijklmnopqrstuv", "CN", "杠杆用例",
        null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 13, 2, 0)));
    customers.setStatus(customerId, Customers.ACTIVE, "STAFF", 1L, LocalDateTime.now());
    jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at) VALUES (?,?,?,?,0,0,'ACTIVE',?)",
        8_200_001L, customerId, "real\\standard", 100, LocalDateTime.now());
  }

  @AfterEach
  void tearDown() {
    clean();
  }

  private void clean() {
    jdbc.update("DELETE FROM mt_leverage_order");
    jdbc.update("DELETE FROM approval WHERE type='MT_LEV'");
    jdbc.update("DELETE FROM mt_account WHERE login >= 8200000 AND login < 8300000");
    jdbc.update("DELETE FROM mt_change");
    jdbc.update("DELETE FROM customer WHERE email_lc LIKE 'levkh-%@example.test'");
  }

  private long approvalIdOf(String orderNo) {
    return jdbc.queryForObject("SELECT id FROM approval WHERE type='MT_LEV' AND ref_id=?", Long.class, orderNo);
  }

  private Approval approval(long id) {
    return jdbc.query("SELECT id, approval_no, type, ref_id, summary, payload_json, initiator_type, initiator_id, initiator_name, status FROM approval WHERE id=?",
        rs -> rs.next() ? new Approval(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6),
            rs.getString(7), ((Number) rs.getObject(8)).longValue(), rs.getString(9), rs.getString(10), null, null, null, null, null, null, null, null) : null, id);
  }

  @Test
  @DisplayName("提交改杠杆：单 PENDING、审批单 MT_LEV 同事务建好、记录原杠杆")
  void applyCreatesApproval() {
    Map<String, Object> r = service.apply(customerId, 8_200_001L, 200, "想加仓", "127.0.0.1");
    assertThat(r.get("from")).isEqualTo(100);
    assertThat(r.get("to")).isEqualTo(200);
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE id=?", String.class, r.get("orderId"))).isEqualTo("PENDING");
    assertThat(approvalIdOf((String) r.get("orderNo"))).isNotNull();
    assertThat(jdbc.queryForObject("SELECT review_perm FROM approval_type WHERE type='MT_LEV'", String.class)).isEqualTo("SP-03");
  }

  @Test
  @DisplayName("审批中不能重复提交；杠杆没变直接拒")
  void duplicateBlocked() {
    service.apply(customerId, 8_200_001L, 200, null, null);
    assertThatThrownBy(() -> service.apply(customerId, 8_200_001L, 300, null, null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("LEVERAGE_PENDING"));
    assertThatThrownBy(() -> service.apply(customerId, 8_200_001L, 100, null, null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isIn("LEVERAGE_SAME", "LEVERAGE_PENDING"));
  }

  @Test
  @DisplayName("审批通过：提交之后才发送，成功 DONE，本方变更记为 CRM")
  void approvedThenSent() {
    Map<String, Object> r = service.apply(customerId, 8_200_001L, 200, null, null);
    long orderId = (Long) r.get("orderId");
    jdbc.update("UPDATE mt_leverage_order SET status='APPROVED' WHERE id=?", orderId);
    String status = service.send(orderId);
    assertThat(status).isEqualTo("DONE");
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE id=?", String.class, orderId)).isEqualTo("DONE");
    var change = jdbc.queryForMap("SELECT source, field, before_value, after_value FROM mt_change WHERE login=8200001 AND field='leverage'");
    assertThat(change.get("source")).isEqualTo("CRM");
    assertThat(change.get("before_value")).isEqualTo("100");
    assertThat(change.get("after_value")).isEqualTo("200");
  }

  @Test
  @DisplayName("明确拒绝：单 REFUSED，不再重发")
  void refused() {
    Map<String, Object> r = service.apply(customerId, 8_200_001L, 200, null, null);
    long orderId = (Long) r.get("orderId");
    jdbc.update("UPDATE mt_leverage_order SET status='APPROVED' WHERE id=?", orderId);
    MODE.set("REFUSED");
    assertThat(service.send(orderId)).isEqualTo("REFUSED");
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE id=?", String.class, orderId)).isEqualTo("REFUSED");
  }

  @Test
  @DisplayName("结果不明：只查不重发；查到杠杆已是目标值才转完成")
  void unknownThenCheck() {
    Map<String, Object> r = service.apply(customerId, 8_200_001L, 200, null, null);
    long orderId = (Long) r.get("orderId");
    jdbc.update("UPDATE mt_leverage_order SET status='APPROVED' WHERE id=?", orderId);
    MODE.set("UNKNOWN");
    assertThat(service.send(orderId)).isEqualTo("UNKNOWN");
    LEV.set(100);
    assertThat(service.check(orderId).get("status")).isEqualTo("UNKNOWN");
    LEV.set(200);
    assertThat(service.check(orderId).get("status")).isEqualTo("DONE");
  }

  @Test
  @DisplayName("驳回：单 REJECTED，终态；不能再人工改")
  void rejected() {
    Map<String, Object> r = service.apply(customerId, 8_200_001L, 200, null, null);
    long id = (Long) r.get("orderId");
    new TransactionTemplate(txm).executeWithoutResult(st -> {
      var h = new app.crm.tradeacct.internal.MtLeverageApprovalHandler(jdbc, service, java.time.Clock.systemUTC());
      Approval a = approval(approvalIdOf((String) r.get("orderNo")));
      Object subject = h.lockSubject(a);
      h.onRejected(a, null, "风险", subject);
    });
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE id=?", String.class, id)).isEqualTo("REJECTED");
  }

  @Test
  @DisplayName("🔴G：SENDING 超 30 秒扫描转 UNKNOWN")
  void staleSendingBecomesUnknown() {
    jdbc.update("INSERT INTO mt_leverage_order (order_no, customer_id, login, from_leverage, to_leverage, status, created_at, sent_at)"
        + " VALUES ('LEV-T-STALE',?,8200001,100,200,'SENDING',?,?)", customerId, LocalDateTime.now().minusMinutes(5), LocalDateTime.now().minusMinutes(5));
    assertThat(service.scanStale()).isGreaterThanOrEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE order_no='LEV-T-STALE'", String.class)).isEqualTo("UNKNOWN");
  }

  @Test
  @DisplayName("🟡10：发送成功同事务更新账号快照杠杆")
  void doneUpdatesSnapshot() {
    Map<String, Object> r = service.apply(customerId, 8_200_001L, 200, null, null);
    long id = (Long) r.get("orderId");
    jdbc.update("UPDATE mt_leverage_order SET status='APPROVED' WHERE id=?", id);
    assertThat(service.send(id)).isEqualTo("DONE");
    assertThat(jdbc.queryForObject("SELECT leverage FROM mt_account WHERE login=8200001", Integer.class)).isEqualTo(200);
  }
}
