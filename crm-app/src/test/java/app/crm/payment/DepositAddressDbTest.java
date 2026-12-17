package app.crm.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.error.BizException;
import app.crm.payment.deposit.DepositAddressService;
import app.crm.payment.fake.FakeTopUp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** B3-1：入金地址、认证门槛、开关、TopUP 出错、8 线程同链只取一次。 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-dep")
@ActiveProfiles("test")
class DepositAddressDbTest {
  static final FakeTopUp TOPUP = new FakeTopUp("test-key", "test-secret");

  static {
    TOPUP.start();
  }

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    r.add("crm.payment.topup.url", () -> TOPUP.baseUrl());
    r.add("crm.payment.topup.key", () -> "test-key");
    r.add("crm.payment.topup.secret", () -> "test-secret");
  }

  @Autowired
  DepositAddressService service;
  @Autowired
  JdbcTemplate jdbc;

  long customerId;

  @BeforeEach
  void setUp() {
    clean();
    TOPUP.reset();
    TOPUP.down = false;
    jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, ref_source, created_at, updated_at)"
        + " VALUES ('KH-DEP-0001','dep@example.test','dep@example.test','入金客户','x','CN','ACTIVE','自然流量',?,?)", LocalDateTime.now(), LocalDateTime.now());
    customerId = jdbc.queryForObject("SELECT id FROM customer WHERE customer_no='KH-DEP-0001'", Long.class);
    service.setEnabled(1, "tester", null, true, "");
  }

  @AfterEach
  void tearDown() {
    clean();
  }

  private void clean() {
    jdbc.update("DELETE FROM deposit_address WHERE customer_id IN (SELECT id FROM customer WHERE customer_no LIKE 'KH-DEP-%')");
    jdbc.update("DELETE FROM customer WHERE customer_no LIKE 'KH-DEP-%'");
    jdbc.update("DELETE FROM sys_param WHERE param_key IN ('DEPOSIT_ENABLED','DEPOSIT_PAUSE_REASON')");
  }

  @Test
  @DisplayName("第一次取地址落库，第二次不变")
  void addressIsStable() {
    String a1 = service.address(customerId, "TRC20");
    String a2 = service.address(customerId, "TRC20");
    assertThat(a1).startsWith("T").hasSize(34);
    assertThat(a2).isEqualTo(a1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM deposit_address WHERE customer_id=?", Integer.class, customerId)).isEqualTo(1);
  }

  @Test
  @Tag("AC-04-02")
  @DisplayName("AC-04-02 未认证不给地址，也不落库")
  void kycRequired() {
    jdbc.update("UPDATE customer SET status='PENDING' WHERE id=?", customerId);
    assertThatThrownBy(() -> service.address(customerId, "ERC20"))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("KYC_REQUIRED"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM deposit_address WHERE customer_id=?", Integer.class, customerId)).isZero();
  }

  @Test
  @Tag("AC-04-03")
  @DisplayName("AC-04-03 开关关：不给地址并给原因；开回来还能取")
  void switchHidesAddress() {
    service.setEnabled(1, "tester", null, false, "维护");
    assertThat(service.enabled()).isFalse();
    assertThat(service.pauseReason()).isEqualTo("维护");
    assertThatThrownBy(() -> service.setEnabled(1, "tester", null, false, " "))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("REASON_REQUIRED"));
    var audit = jdbc.queryForMap("SELECT object_type, object_id, action, reason, high_risk FROM audit_log"
        + " WHERE object_type = 'sys_param' AND object_id = 'DEPOSIT_ENABLED' AND action = '关入金' ORDER BY id DESC LIMIT 1");
    assertThat(audit.get("object_type")).isEqualTo("sys_param");
    assertThat(audit.get("object_id")).isEqualTo("DEPOSIT_ENABLED");
    assertThat(audit.get("action")).isEqualTo("关入金");
    assertThat(audit.get("reason")).isEqualTo("维护");
    assertThat(audit.get("high_risk")).isIn(true, 1, 1L);
    service.setEnabled(1, "tester", null, true, "");
    assertThat(service.address(customerId, "BSC")).isNotBlank();
  }

  @Test
  @Tag("AC-04-04")
  @DisplayName("AC-04-04 TopUP 出错：502、稍后重试、不建地址；恢复后能取且之后相同")
  void providerErrorThenRecover() {
    TOPUP.down = true;
    assertThatThrownBy(() -> service.address(customerId, "TRC20"))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(502);
          assertThat(e.code()).isEqualTo("ADDRESS_TEMPORARY");
        });
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM deposit_address WHERE customer_id=?", Integer.class, customerId)).isZero();
    TOPUP.reset();
    TOPUP.down = false;
    String a = service.address(customerId, "TRC20");
    assertThat(service.address(customerId, "TRC20")).isEqualTo(a);
  }

  @Test
  @DisplayName("同一客户同链 8 线程只向 TopUP 取一次、只落一行")
  void concurrentOnlyOne() throws Exception {
    long before = TOPUP.requests.stream().filter(r -> r.equals("POST /api/v1/orders")).count();
    ExecutorService pool = Executors.newFixedThreadPool(8);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<String>> fs = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      fs.add(pool.submit((Callable<String>) () -> {
        start.await();
        return service.address(customerId, "TRC20");
      }));
    }
    start.countDown();
    List<String> got = new ArrayList<>();
    for (Future<String> f : fs) got.add(f.get());
    pool.shutdown();
    assertThat(got).containsOnly(got.get(0));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM deposit_address WHERE customer_id=? AND chain='TRC20'", Integer.class, customerId)).isEqualTo(1);
    long after = TOPUP.requests.stream().filter(r -> r.equals("POST /api/v1/orders")).count();
    assertThat(after - before).isEqualTo(1);
  }
}
