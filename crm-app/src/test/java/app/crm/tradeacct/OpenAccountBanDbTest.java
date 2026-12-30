package app.crm.tradeacct;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.admin.api.AdminContext;
import app.crm.arch.TestRows;
import app.crm.common.error.BizException;
import app.crm.customer.api.Customers;
import app.crm.funds.api.Wallets;
import app.crm.risk.api.Restrictions;
import app.crm.risk.internal.RiskRestrictionService;
import app.crm.tradeacct.internal.MtOpenService;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * crm-regression-fix-a#1 风控"禁开新账号"（验收清单 N1.8；以前加这一种回 400 RESTRICTION_TYPE_UNSUPPORTED）：
 * 加了开户被拒、不建单不占号不调 MT5；不挂出金、不影响出金；解除后能开；和开户并发时在客户行上排队，先加的禁开一定拦住后来的开户。
 * 开户成功会写只增的业绩事件（客户删不掉），所以"解除后能开"用 MT5 明确拒绝来证明请求到了 MT5（单子 REFUSED、不生成账号）。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-open-ban", "mt.gateway.token=test-token"})
@ActiveProfiles("test")
@ExtendWith(TestRows.CleanupAfterClass.class)
class OpenAccountBanDbTest {
  static final FakeGateway GW = FakeGateway.start("test-token");

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    r.add("CRM_GATEWAY_URL", GW::url);
  }

  @Autowired MtOpenService open;
  @Autowired RiskRestrictionService risk;
  @Autowired Restrictions restrictions;
  @Autowired Customers customers;
  @Autowired Wallets wallets;
  @Autowired JdbcTemplate jdbc;
  @Autowired Environment env;

  long customerId;
  String customerNo;

  @BeforeEach
  void setUp() {
    GW.reset();
    GW.addMode.set("REFUSED");
    open.setPaused(false, 0);
    String email = "openban-" + System.nanoTime() + "@example.test";
    customerId = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "禁开用例",
        null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 30, 1, 0)));
    customers.setStatus(customerId, Customers.ACTIVE, "STAFF", 1L, LocalDateTime.now());
    customerNo = customers.get(customerId).no();
    wallets.createBoth(customerId);
  }

  @AfterEach
  void tearDown() {
    assertThat(GW.badParams).isEmpty();
    // 被 MT5 拒的号作废了，放回号池（同 MtOpenDbTest 的清理）
    jdbc.update("UPDATE mt_login_pool SET status='FREE', reserved_at=NULL, sent_at=NULL, used_at=NULL, void_reason=NULL, opened_order_id=NULL"
        + " WHERE opened_order_id IN (SELECT id FROM mt_open_order WHERE customer_id=?) OR status='VOID'", customerId);
  }

  private AdminContext ctx(String... perms) {
    return new AdminContext(1L, "风控 R9", "risk-r9@example.test", "rk", Set.of(perms), "127.0.0.1", "x", false, "ALL");
  }

  private long orders() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mt_open_order WHERE customer_id=?", Long.class, customerId);
  }

  private long audits() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type='restriction'", Long.class);
  }

  private long nonFreePool() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mt_login_pool WHERE status <> 'FREE'", Long.class);
  }

  @Test
  @DisplayName("N1.8 加禁开新账号：开户 409 MT_OPEN_BANNED，不建单、不占号、不调 MT5；出金不受影响；重复加 409；解除后开户请求到了 MT5")
  void banBlocksOpenUntilReleased() {
    long a0 = audits();
    long id = ((Number) risk.add(ctx("FK-01", "FK-02"), customerNo, Restrictions.OPEN_ACCOUNT_BAN, "可疑多开", true).get("id")).longValue();
    assertThat(jdbc.queryForObject("SELECT CONCAT(type, '/', status) FROM restriction WHERE id=?", String.class, id)).isEqualTo("OPEN_ACCOUNT_BAN/ACTIVE");
    assertThat(audits()).as("加限制记一条审计").isEqualTo(a0 + 1);
    assertThat(restrictions.canWithdraw(customerId)).as("禁开不限制出金").isTrue();
    assertThat(jdbc.queryForObject("SELECT suspended_pairs FROM restriction WHERE id=?", String.class, id)).as("不挂任何单").isNull();

    long pool0 = nonFreePool();
    assertThatThrownBy(() -> open.open(customerId, "real\\standard", 100, "127.0.0.1"))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("MT_OPEN_BANNED"));
    assertThat(orders()).isZero();
    assertThat(nonFreePool()).as("没占号").isEqualTo(pool0);
    assertThat(GW.params("user/add")).as("没调 MT5").isEmpty();

    long a1 = audits();
    assertThatThrownBy(() -> risk.add(ctx("FK-01", "FK-02"), customerNo, Restrictions.OPEN_ACCOUNT_BAN, "再加一次", true))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("ALREADY_RESTRICTED"));
    assertThat(audits()).isEqualTo(a1);

    // #269 审查 🟡3：从冻结佣金的解除路径去解禁开 → 409，提示按实际种类说"禁开新账号"（以前说成"限制出金"），不改状态、不写审计
    assertThatThrownBy(() -> risk.release(ctx("FK-01", "FK-02", "FY-06"), id, Restrictions.COMMISSION_FREEZE, "走错入口", true))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.code()).isEqualTo("RESTRICTION_TYPE_MISMATCH");
          assertThat(e.getMessage()).isEqualTo("这条是禁开新账号，请在客户限制里解除（和限制出金同一个入口）");
        });
    assertThat(jdbc.queryForObject("SELECT status FROM restriction WHERE id=?", String.class, id)).isEqualTo("ACTIVE");
    assertThat(audits()).isEqualTo(a1);
    // 解除走限制出金同一个路径（/api/admin/risk/restrictions/{id}/release）
    risk.release(ctx("FK-01", "FK-02"), id, Restrictions.WITHDRAWAL, "核查完毕", true);
    assertThat(jdbc.queryForObject("SELECT status FROM restriction WHERE id=?", String.class, id)).isEqualTo("RELEASED");
    assertThat(audits()).as("解除记一条审计").isEqualTo(a1 + 1);
    String like = "%解除禁开新账号：客户 " + app.crm.customer.api.CustomerNo.display(customerNo) + "%";
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind='N13_ALERT' AND subject LIKE ?", Integer.class, like))
        .as("解除发 E-48 安全提醒").isPositive();
    MtOpenService.Result r = open.open(customerId, "real\\standard", 100, "127.0.0.1");
    assertThat(r.status()).as("解除后开户请求到了 MT5（这里 MT5 明确拒绝）").isEqualTo("REFUSED");
    assertThat(GW.params("user/add")).hasSize(1);
  }

  @Test
  @DisplayName("N1.8 反向：只有限制出金（没有禁开）的客户照常能开户，请求到了 MT5")
  void withdrawalRestrictionDoesNotBlockOpen() {
    long id = ((Number) risk.add(ctx("FK-01", "FK-02"), customerNo, Restrictions.WITHDRAWAL, "核查资金来源", true).get("id")).longValue();
    try {
      assertThat(open.open(customerId, "real\\standard", 100, "127.0.0.1").status()).isEqualTo("REFUSED");
      assertThat(GW.params("user/add")).hasSize(1);
    } finally {
      risk.release(ctx("FK-01", "FK-02"), id, Restrictions.WITHDRAWAL, "用例结束", true);
    }
  }

  @Test
  @DisplayName("N1.8 权限：没有 FK-01 加禁开 403，不写限制；类型不认识 400")
  void permissionAndType() {
    long a0 = jdbc.queryForObject("SELECT COUNT(*) FROM restriction WHERE customer_id=?", Long.class, customerId);
    assertThatThrownBy(() -> risk.add(ctx("FK-02"), customerNo, Restrictions.OPEN_ACCOUNT_BAN, "可疑多开", true))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.status()).isEqualTo(403));
    assertThatThrownBy(() -> risk.add(ctx("FK-01", "FK-02"), customerNo, "NO_SUCH", "可疑多开", true))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("RESTRICTION_TYPE_UNSUPPORTED"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM restriction WHERE customer_id=?", Long.class, customerId)).isEqualTo(a0);
  }

  @Test
  @DisplayName("N1.8 并发：禁开先排上客户行、开户后到（开户已过了事务外的预检），放开后开户在事务里看到禁开 → 409，不建单不占号")
  void banQueuedBeforeOpenWins() throws Exception {
    ExecutorService ex = Executors.newFixedThreadPool(2);
    try {
      List<Future<String>> fs = new ArrayList<>();
      long pool0 = nonFreePool();
      try (RowGate gate = RowGate.customer(env, customerId)) {
        fs.add(ex.submit(() -> {
          risk.add(ctx("FK-01", "FK-02"), customerNo, Restrictions.OPEN_ACCOUNT_BAN, "并发禁开", true);
          return "BANNED_ADDED";
        }));
        gate.await(1, fs);
        fs.add(ex.submit(() -> {
          try {
            return open.open(customerId, "real\\standard", 100, null).status();
          } catch (BizException e) {
            return e.code();
          }
        }));
        gate.await(2, fs);
      }
      assertThat(fs.get(0).get(60, TimeUnit.SECONDS)).isEqualTo("BANNED_ADDED");
      assertThat(fs.get(1).get(60, TimeUnit.SECONDS)).isEqualTo("MT_OPEN_BANNED");
      assertThat(orders()).isZero();
      assertThat(nonFreePool()).isEqualTo(pool0);
      assertThat(GW.params("user/add")).isEmpty();
    } finally {
      ex.shutdownNow();
    }
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> cards(AdminContext c) {
    return (Map<String, Object>) restrictionsList(c).get("cards");
  }

  private Map<String, Object> restrictionsList(AdminContext c) {
    return risk.list(c, 20, null, "ACTIVE", "30d", null, null).stats();
  }

  private static long n(Map<String, Object> m, String k) {
    return ((Number) m.get(k)).longValue();
  }

  @Test
  @DisplayName("N1.8 / N3.9 风控页统计卡（#269 审查 🟡5）：生效中、限制出金、冻结佣金、禁开新账号；加禁开只有\"禁开\"和\"生效中\"各 +1，解除后回原数；只有 FY-06 的只算冻结佣金；看不到这个客户的不算")
  void statCards() {
    AdminContext all = ctx("FK-01", "FK-02");
    Map<String, Object> before = cards(all);
    assertThat(before).containsOnlyKeys("active", Restrictions.WITHDRAWAL, Restrictions.COMMISSION_FREEZE, Restrictions.OPEN_ACCOUNT_BAN);
    assertThat(n(before, "active")).isEqualTo(n(before, Restrictions.WITHDRAWAL) + n(before, Restrictions.COMMISSION_FREEZE) + n(before, Restrictions.OPEN_ACCOUNT_BAN));
    AdminContext own = new AdminContext(1L, "风控 R9", "risk-r9@example.test", "rk", Set.of("FK-01", "FK-02"), "127.0.0.1", "x", false, "OWN");
    Map<String, Object> ownBefore = cards(own);
    Map<String, Object> finBefore = cards(ctx("FY-06"));

    long id = ((Number) risk.add(all, customerNo, Restrictions.OPEN_ACCOUNT_BAN, "可疑多开", true).get("id")).longValue();
    Map<String, Object> after = cards(all);
    assertThat(n(after, Restrictions.OPEN_ACCOUNT_BAN)).isEqualTo(n(before, Restrictions.OPEN_ACCOUNT_BAN) + 1);
    assertThat(n(after, "active")).isEqualTo(n(before, "active") + 1);
    assertThat(n(after, Restrictions.WITHDRAWAL)).isEqualTo(n(before, Restrictions.WITHDRAWAL));
    assertThat(n(after, Restrictions.COMMISSION_FREEZE)).isEqualTo(n(before, Restrictions.COMMISSION_FREEZE));
    assertThat(cards(own)).as("客户不归这位员工：不算").isEqualTo(ownBefore);
    Map<String, Object> fin = cards(ctx("FY-06"));
    assertThat(fin).as("只有 FY-06：只算冻结佣金").isEqualTo(finBefore);
    assertThat(n(fin, Restrictions.OPEN_ACCOUNT_BAN)).isZero();
    assertThat(n(fin, Restrictions.WITHDRAWAL)).isZero();

    risk.release(all, id, Restrictions.WITHDRAWAL, "核查完毕", true);
    assertThat(cards(all)).isEqualTo(before);
  }
}
