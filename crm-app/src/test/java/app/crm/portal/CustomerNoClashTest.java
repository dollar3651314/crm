package app.crm.portal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.customer.api.CustomerNo;
import app.crm.customer.internal.CustomerNoGenerator;
import app.crm.customer.internal.CustomerRepo;
import java.util.function.Supplier;
import java.sql.SQLIntegrityConstraintViolationException;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 客户号撞号（PR-③ 方案 6.3.1，B0）。连真 MySQL：撞了客户号唯一键换号重插、同一个事务接着用；连撞 5 次回 500（不是 409 EMAIL_TAKEN），
 * 日志里有固定关键字；撞邮箱唯一键照旧是 EMAIL_TAKEN。
 */
// 不用 @MockitoSpyBean：那会另起一套 Spring 上下文、多一个连接池，整套跑时 MySQL 报 Too many connections（本机实测）。
// 改成在共用的上下文里临时换掉 CustomerRepo 的生成器，用完换回（surefire 不并行跑用例）
@ExtendWith(OutputCaptureExtension.class)
class CustomerNoClashTest extends PortalTestSupport {
  @Autowired
  CustomerRepo repo;
  @Autowired
  CustomerNoGenerator realNumbers;

  /** 临时让生成器按 {@code next} 出号 */
  void numbers(Supplier<String> next) {
    ReflectionTestUtils.setField(repo, "numbers", new CustomerNoGenerator() {
      @Override
      public String next() {
        return next.get();
      }
    });
  }

  @AfterEach
  void restore() {
    ReflectionTestUtils.setField(repo, "numbers", realNumbers);
  }

  Map<String, Object> reg(String email, String code) {
    Map<String, Object> m = new HashMap<>();
    m.put("email", email);
    m.put("code", code);
    m.put("password", PASSWORD);
    m.put("country", "TH");
    m.put("name", "撞号");
    m.put("terms", true);
    m.put("risk", true);
    return m;
  }

  String code(String email) throws Exception {
    postJson("/api/portal/auth/code", Map.of("email", email, "purpose", "register")).andExpect(status().isOk());
    return codeSentTo(email);
  }

  String existingNo() {
    long id = seedVerifiedCustomer(uniqueEmail("clash-old"), PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    return jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, id);
  }

  @Test
  @DisplayName("实测 MySQL 8.4：撞客户号唯一键的消息以 for key 'customer.uk_customer_no' 结尾（撞号判断靠这个）")
  void MySQL的消息格式() {
    String no = existingNo();
    assertThatThrownBy(() -> jdbc.update("INSERT INTO customer (customer_no, email, email_lc, password_hash, country_code, status, ref_source, created_at,"
        + " updated_by_type, updated_at) VALUES (?, 'x@x.test', ?, 'x', 'TH', 'REGISTERED', 'NATURAL', UTC_TIMESTAMP(3), 'CUSTOMER', UTC_TIMESTAMP(3))", no,
        "dup-" + System.nanoTime() + "@x.test"))
        .isInstanceOf(DuplicateKeyException.class)
        .satisfies(e -> {
          Throwable t = e;
          while (t != null && !(t instanceof SQLIntegrityConstraintViolationException)) t = t.getCause();
          assertThat(t).isNotNull();
          assertThat(t.getMessage()).endsWith("for key 'customer.uk_customer_no'");
        });
  }

  @Test
  @DisplayName("B0 撞号重试：第一次给一个已存在的号，换号重插成功；同一个事务后面的写（钱包、协议、站内信）都提交了")
  void 撞一次换号成功() throws Exception {
    String taken = existingNo();
    AtomicInteger calls = new AtomicInteger();
    numbers(() -> calls.incrementAndGet() == 1 ? taken : realNumbers.next());
    String email = uniqueEmail("clash-once");
    var r = postJson("/api/portal/auth/register", reg(email, code(email))).andExpect(status().isOk());
    String no = body(r).get("customerNo").asString();
    assertThat(no).isNotEqualTo(taken).satisfies(n -> assertThat(CustomerNo.isNew(n)).isTrue());
    assertThat(calls.get()).isEqualTo(2);
    long id = jdbc.queryForObject("SELECT id FROM customer WHERE email_lc = ?", Long.class, email.toLowerCase());
    assertThat(jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, id)).isEqualTo(no);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM wallet WHERE customer_id = ?", Integer.class, id)).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ?", Integer.class, id)).isEqualTo(1);
  }

  @Test
  @DisplayName("B0 连撞 5 次：回 500 INTERNAL（不是 409 EMAIL_TAKEN）、没建客户、日志有 CUSTOMER_NO_EXHAUSTED")
  void 连撞五次回500(CapturedOutput out) throws Exception {
    String taken = existingNo();
    AtomicInteger calls = new AtomicInteger();
    numbers(() -> {
      calls.incrementAndGet();
      return taken;
    });
    String email = uniqueEmail("clash-all");
    var r = postJson("/api/portal/auth/register", reg(email, code(email))).andExpect(status().isInternalServerError());
    assertThat(body(r).get("code").asString()).isEqualTo("INTERNAL");
    assertThat(calls.get()).isEqualTo(5);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE email_lc = ?", Integer.class, email.toLowerCase())).isZero();
    assertThat(out.getAll()).contains("CUSTOMER_NO_EXHAUSTED").contains("CustomerNoExhaustedException");
  }

  @Test
  @DisplayName("B0 撞邮箱唯一键不重试：照旧抛 DuplicateKeyException（注册流程翻成 409 EMAIL_TAKEN），只生成了 1 个号")
  void 撞邮箱不重试() {
    String email = uniqueEmail("clash-email");
    seedVerifiedCustomer(email, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    AtomicInteger calls = new AtomicInteger();
    numbers(() -> {
      calls.incrementAndGet();
      return realNumbers.next();
    });
    String lc = email.toLowerCase();
    assertThatThrownBy(() -> customers.create(new app.crm.customer.api.Customers.NewCustomer(email, lc, "x", "TH", null, null, null, "NATURAL", null,
        "127.0.0.1", LocalDateTime.parse("2026-01-01T00:00:00")))).isInstanceOf(DuplicateKeyException.class);
    assertThat(calls.get()).isEqualTo(1);
  }
}
