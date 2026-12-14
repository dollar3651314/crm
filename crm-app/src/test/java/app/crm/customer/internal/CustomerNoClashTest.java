package app.crm.customer.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.customer.api.CustomerNo;
import app.crm.customer.api.Customers;
import app.crm.portal.PortalTestSupport;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 客户号撞号（PR-③ 方案 6.3.1，B0）。连真 MySQL：撞了客户号唯一键换号重插、同一个事务接着用；连撞 5 次回 500（不是 409 EMAIL_TAKEN），
 * 日志里有固定关键字；撞邮箱唯一键照旧是 EMAIL_TAKEN。
 * <p>PR #31 审查 🟢2：撞的是哪个键按库判断（先查邮箱、再查客户号，都是加锁读），不再看 MySQL 错误消息的英文结尾；
 * 原来测消息格式的两个类（CustomerNoDbTest 改名来的旧版、CustomerRepoClashTest）换成下面同场景的库测试，外加"快照之后别人提交"两条。
 * <p>🟢3：用 {@link CustomerNoGenerator#overrideForTest} 换号（只对当前线程），不再用反射改 final 字段。
 * 不用 @MockitoSpyBean：那会另起一套 Spring 上下文、多一个连接池，整套跑时 MySQL 报 Too many connections（本机实测）。
 * 并发注册不重号由 PortalHttpTest 的 12 个并发注册证明。
 */
@ExtendWith(OutputCaptureExtension.class)
class CustomerNoClashTest extends PortalTestSupport {
  static final java.security.SecureRandom RNG = new java.security.SecureRandom();

  /** 换号期间要一个真随机的号：不能调生成器（它在这个线程上已被换掉，会调回自己） */
  static String fresh() {
    return CustomerNo.generate(RNG);
  }
  @Autowired
  PlatformTransactionManager txm;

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

  static Customers.NewCustomer newCustomer(String email) {
    return new Customers.NewCustomer(email, email.toLowerCase(Locale.ROOT), "x", "TH", null, null, null, "NATURAL", null, "127.0.0.1",
        LocalDateTime.parse("2026-01-01T00:00:00"));
  }

  int customersWith(String email) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE email_lc = ?", Integer.class, email.toLowerCase(Locale.ROOT));
  }

  @Test
  @DisplayName("B0 撞号重试：第一次给一个已存在的号，换号重插成功；同一个事务后面的写（钱包、协议、站内信）都提交了")
  void 撞一次换号成功() throws Exception {
    String taken = existingNo();
    AtomicInteger calls = new AtomicInteger();
    String email = uniqueEmail("clash-once");
    String code = code(email);
    org.springframework.test.web.servlet.ResultActions r;
    try (var o = CustomerNoGenerator.overrideForTest(() -> calls.incrementAndGet() == 1 ? taken : fresh())) {
      r = postJson("/api/portal/auth/register", reg(email, code)).andExpect(status().isOk());
    }
    String no = body(r).get("customerNo").asString();
    assertThat(no).isNotEqualTo(taken).satisfies(n -> assertThat(CustomerNo.isNew(n)).isTrue());
    assertThat(calls.get()).isEqualTo(2);
    long id = jdbc.queryForObject("SELECT id FROM customer WHERE email_lc = ?", Long.class, email.toLowerCase(Locale.ROOT));
    assertThat(jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, id)).isEqualTo(no);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM wallet WHERE customer_id = ?", Integer.class, id)).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ?", Integer.class, id)).isEqualTo(1);
  }

  @Test
  @DisplayName("B0 连撞 5 次：回 500 INTERNAL（不是 409 EMAIL_TAKEN）、没建客户、日志有 CUSTOMER_NO_EXHAUSTED")
  void 连撞五次回500(CapturedOutput out) throws Exception {
    String taken = existingNo();
    AtomicInteger calls = new AtomicInteger();
    String email = uniqueEmail("clash-all");
    String code = code(email);
    org.springframework.test.web.servlet.ResultActions r;
    try (var o = CustomerNoGenerator.overrideForTest(() -> {
      calls.incrementAndGet();
      return taken;
    })) {
      r = postJson("/api/portal/auth/register", reg(email, code)).andExpect(status().isInternalServerError());
    }
    assertThat(body(r).get("code").asString()).isEqualTo("INTERNAL");
    assertThat(calls.get()).isEqualTo(5);
    assertThat(customersWith(email)).isZero();
    assertThat(out.getAll()).contains("CUSTOMER_NO_EXHAUSTED").contains("CustomerNoExhaustedException");
  }

  @Test
  @DisplayName("B0 撞邮箱唯一键不重试：照旧抛 DuplicateKeyException（注册流程翻成 409 EMAIL_TAKEN），只生成了 1 个号（给的号恰好也是别人的，也先认邮箱）")
  void 撞邮箱不重试() {
    String email = uniqueEmail("clash-email");
    seedVerifiedCustomer(email, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    String taken = existingNo();
    AtomicInteger calls = new AtomicInteger();
    try (var o = CustomerNoGenerator.overrideForTest(() -> calls.incrementAndGet() == 1 ? taken : fresh())) {
      assertThatThrownBy(() -> customers.create(newCustomer(email))).isInstanceOf(DuplicateKeyException.class);
    }
    assertThat(calls.get()).isEqualTo(1);
    assertThat(customersWith(email)).isEqualTo(1);
  }

  @Test
  @DisplayName("B0 邮箱里写上 \"for key 'customer.uk_customer_no'\" 撞邮箱：照旧是撞邮箱（不重试、只生成 1 个号），不会变成重试 5 次回 500")
  void 邮箱里写键名也是撞邮箱() {
    String email = "x-for-key-'customer.uk_customer_no'-" + System.nanoTime() + "@b.test";
    customers.create(newCustomer(email));
    AtomicInteger calls = new AtomicInteger();
    try (var o = CustomerNoGenerator.overrideForTest(() -> {
      calls.incrementAndGet();
      return fresh();
    })) {
      assertThatThrownBy(() -> customers.create(newCustomer(email))).isInstanceOf(DuplicateKeyException.class);
    }
    assertThat(calls.get()).isEqualTo(1);
  }

  /** 在另一个线程（另一个连接，自动提交）建一个客户，返回它的客户号 */
  String committedElsewhere(String email) {
    return CompletableFuture.supplyAsync(() -> {
      long id = customers.create(newCustomer(email));
      return jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, id);
    }).join();
  }

  @Test
  @DisplayName("B0 实测（真 MySQL、可重复读）：本事务已读过一次（快照已建），别人随后提交了一个同号客户——仍判成撞号、换号重插成功（判断用的是当前读）")
  void 快照之后别人提交的撞号() {
    String email = uniqueEmail("clash-snap");
    AtomicInteger calls = new AtomicInteger();
    long id = new TransactionTemplate(txm).execute(st -> {
      jdbc.queryForObject("SELECT COUNT(*) FROM customer", Integer.class);
      String taken = committedElsewhere(uniqueEmail("clash-snap-other"));
      try (var o = CustomerNoGenerator.overrideForTest(() -> calls.incrementAndGet() == 1 ? taken : fresh())) {
        return customers.create(newCustomer(email));
      }
    });
    assertThat(calls.get()).isEqualTo(2);
    assertThat(id).isPositive();
    assertThat(customersWith(email)).isEqualTo(1);
  }

  @Test
  @DisplayName("B0 实测（真 MySQL、可重复读）：快照之后别人提交了同一个邮箱（给的号恰好也是别人的）——判成撞邮箱，照旧抛、不重试")
  void 快照之后别人提交的同邮箱() {
    String email = uniqueEmail("clash-snap-email");
    String taken = existingNo();
    AtomicInteger calls = new AtomicInteger();
    assertThatThrownBy(() -> new TransactionTemplate(txm).execute(st -> {
      jdbc.queryForObject("SELECT COUNT(*) FROM customer", Integer.class);
      committedElsewhere(email);
      try (var o = CustomerNoGenerator.overrideForTest(() -> calls.incrementAndGet() == 1 ? taken : fresh())) {
        return customers.create(newCustomer(email));
      }
    })).isInstanceOf(DuplicateKeyException.class);
    assertThat(calls.get()).isEqualTo(1);
    assertThat(customersWith(email)).isEqualTo(1);
  }
}
