package app.crm.tradeacct;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.error.BizException;
import app.crm.customer.api.Customers;
import app.crm.tradeacct.internal.MtOpenService;
import java.time.LocalDateTime;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
 * 网关用本机 HttpServer 假实现（真 HTTP、真 MySQL、核对参数名，{@link FakeGateway}），不连真实 MT5；对着真 mt5-sim 的开户在 e2e（mt-open.spec.ts）。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-mt-open", "mt.gateway.token=test-token"})
@ActiveProfiles("test")
class MtOpenDbTest {
  /** 假网关：核对参数名（user/add 的 pass_main / pass_investor，改密码的 login / type / password），见 {@link FakeGateway} */
  static final FakeGateway GW = FakeGateway.start("test-token");

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    r.add("CRM_GATEWAY_URL", GW::url);
  }

  @Autowired
  MtOpenService open;
  @Autowired
  Customers customers;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  org.springframework.core.env.Environment env;

  long customerId;

  @BeforeEach
  void setUp() {
    clean();
    GW.reset();
    open.setPaused(false, 0);
    String email = "open" + System.nanoTime() + "@example.test";
    customerId = customers.create(new Customers.NewCustomer(email, email.toLowerCase(),
        "$2a$10$abcdefghijklmnopqrstuv", "CN", "开户用例", null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 13, 1, 0)));
  }

  @AfterEach
  void tearDown() {
    assertThat(GW.badParams).as("发给网关的参数名 / 取值都要是模拟器认的").isEmpty();
    clean();
  }

  private void clean() {
    jdbc.update("DELETE FROM account_attr_log WHERE login >= 8000000 AND login < 9000000");
    jdbc.update("UPDATE customer SET parent_ib_id = NULL WHERE email_lc LIKE 'openib%@example.test' OR parent_ib_id IN"
        + " (SELECT id FROM (SELECT n.id FROM ib_node n JOIN customer c ON c.id = n.customer_id WHERE c.email_lc LIKE 'openib%@example.test') x)");
    jdbc.update("DELETE FROM ib_node WHERE customer_id IN (SELECT id FROM customer WHERE email_lc LIKE 'openib%@example.test')");
    jdbc.update("DELETE FROM mt_change");
    jdbc.update("DELETE FROM mt_open_order");
    jdbc.update("DELETE FROM mt_account WHERE customer_id IS NOT NULL AND customer_id > 0");
    jdbc.update("UPDATE mt_login_pool SET status='FREE', reserved_at=NULL, sent_at=NULL, used_at=NULL, void_reason=NULL, opened_order_id=NULL WHERE status <> 'FREE'");
    jdbc.update("DELETE FROM customer_notice WHERE customer_id IN (SELECT id FROM customer WHERE email_lc LIKE 'openkh-%@example.test' OR email LIKE 'openKH-%@example.test')");
    // B5-9：开过户的客户有"首个真实账号"业绩事件（perf_event 只增、带外键），删不掉，留着（邮箱每次不同）
    jdbc.update("DELETE FROM customer WHERE (email_lc LIKE 'openkh-%@example.test' OR email LIKE 'openKH-%@example.test')"
        + " AND id NOT IN (SELECT customer_id FROM perf_event)");
  }

  private void activate() {
    customers.setStatus(customerId, Customers.ACTIVE, "STAFF", 1L, LocalDateTime.now());
  }

  @Test
  @DisplayName("AC-03-03 成功：单据 DONE、号 USED、账号快照落库、密码只给一次")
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
    // B5-9 业绩"首个真实账号"：开户完成同一事务写一条，source_id = 客户 id；再开第二个账号不再记（一个客户只算一次，FL-Q13）
    String src = String.valueOf(customerId);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM perf_event WHERE event_type='FIRST_ACCOUNT' AND source_id=? AND customer_id=? AND amount=1",
        Long.class, src, customerId)).isEqualTo(1);
    MtOpenService.Result second = open.open(customerId, "real\\standard", 100, "127.0.0.1");
    assertThat(second.status()).isEqualTo("DONE");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM perf_event WHERE event_type='FIRST_ACCOUNT' AND source_id=?", Long.class, src)).isEqualTo(1);
    // 响应里没有密码字段以外的敏感信息；审计有开户一条
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type='mt_open_order' AND object_id=?", Long.class,
        String.valueOf(r.orderId()))).isGreaterThanOrEqualTo(1);
  }

  @Test
  @DisplayName("AC-03-02 明确拒绝：单据 REFUSED、号 VOID，不产生账号")
  void refused() {
    activate();
    GW.addMode.set("REFUSED");
    MtOpenService.Result r = open.open(customerId, "real\\standard", 100, null);
    assertThat(r.status()).isEqualTo("REFUSED");
    assertThat(r.password()).isNull();
    assertThat(jdbc.queryForObject("SELECT status FROM mt_open_order WHERE id=?", String.class, r.orderId())).isEqualTo("REFUSED");
    assertThat(jdbc.queryForObject("SELECT status FROM mt_login_pool WHERE login=?", String.class, r.login())).isEqualTo("VOID");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_account WHERE login=?", Long.class, r.login())).isZero();
  }

  @Test
  @DisplayName("AC-03-08 结果不明：单据 UNKNOWN、号 UNKNOWN；人工核对查到就转成功，不重发")
  void unknownThenChecked() {
    activate();
    GW.addMode.set("UNKNOWN");
    MtOpenService.Result r = open.open(customerId, "real\\standard", 100, null);
    assertThat(r.status()).isEqualTo("UNKNOWN");
    assertThat(r.password()).isNull();
    assertThat(jdbc.queryForObject("SELECT status FROM mt_login_pool WHERE login=?", String.class, r.login())).isEqualTo("UNKNOWN");
    // 第一次核对：MT5 查不到，仍不明
    Map<String, Object> first = open.check(r.orderId());
    assertThat(first.get("status")).isEqualTo("UNKNOWN");
    // 第二次：查到了 → 成功，号改已用
    GW.exists.set(true);
    Map<String, Object> second = open.check(r.orderId());
    assertThat(second.get("status")).isEqualTo("DONE");
    assertThat(jdbc.queryForObject("SELECT status FROM mt_login_pool WHERE login=?", String.class, r.login())).isEqualTo("USED");
  }

  @Test
  @DisplayName("AC-03-53 发的太久没结果：扫描转不明")
  void staleBecomesUnknown() {
    activate();
    GW.addMode.set("UNKNOWN");
    MtOpenService.Result r = open.open(customerId, "real\\standard", 100, null);
    jdbc.update("UPDATE mt_open_order SET status='SENDING', sent_at=? WHERE id=?", LocalDateTime.now().minusMinutes(5), r.orderId());
    int n = open.markStale();
    assertThat(n).isGreaterThanOrEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT status FROM mt_open_order WHERE id=?", String.class, r.orderId())).isEqualTo("UNKNOWN");
  }

  @Test
  @DisplayName("AC-03-06 暂停开户：409 MT_OPEN_PAUSED，不占号")
  void paused() {
    activate();
    open.setPaused(true, 1);
    long usedBefore = jdbc.queryForObject("SELECT COUNT(*) FROM mt_login_pool WHERE status <> 'FREE'", Long.class);
    assertThatThrownBy(() -> open.open(customerId, "real\\standard", 100, null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("MT_OPEN_PAUSED"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_login_pool WHERE status <> 'FREE'", Long.class)).isEqualTo(usedBefore);
  }

  @Test
  @DisplayName("B7-2 恢复数据待确认：开户开关开着也 409 RESTORE_PENDING，不建单、不占号、网关 0 次、审计不变")
  void restorePending() {
    activate();
    jdbc.update("DELETE FROM restore_state");
    jdbc.update("INSERT INTO restore_state (id, pending, restored_at_utc) VALUES (1, 1, UTC_TIMESTAMP(3))");
    try {
      long usedBefore = jdbc.queryForObject("SELECT COUNT(*) FROM mt_login_pool WHERE status <> 'FREE'", Long.class);
      long audits = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Long.class);
      int calls = GW.calls.size();
      assertThatThrownBy(() -> open.open(customerId, "real\\standard", 100, null))
          .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("RESTORE_PENDING"));
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_open_order WHERE customer_id = ?", Long.class, customerId)).isZero();
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_login_pool WHERE status <> 'FREE'", Long.class)).isEqualTo(usedBefore);
      assertThat(GW.calls).as("网关 0 次").hasSize(calls);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Long.class)).isEqualTo(audits);
    } finally {
      jdbc.update("DELETE FROM restore_state");
    }
  }

  @Test
  @DisplayName("AC-03-04 未认证客户不能开户：403 KYC_REQUIRED")
  void kycRequired() {
    assertThatThrownBy(() -> open.open(customerId, "real\\standard", 100, null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("KYC_REQUIRED"));
  }

  @Test
  @DisplayName("AC-03-01 人工标结果：不明单可标成功 / 作废，其它状态不许再标")
  void manualOnlyFromUnknown() {
    activate();
    GW.addMode.set("UNKNOWN");
    MtOpenService.Result r = open.open(customerId, "real\\standard", 100, null);
    open.manual(r.orderId(), "DONE");
    assertThat(jdbc.queryForObject("SELECT status FROM mt_open_order WHERE id=?", String.class, r.orderId())).isEqualTo("DONE");
    assertThat(jdbc.queryForObject("SELECT status FROM mt_login_pool WHERE login=?", String.class, r.login())).isEqualTo("USED");
    assertThatThrownBy(() -> open.manual(r.orderId(), "REFUSED"))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("ORDER_STATE"));
  }


  @Test
  @DisplayName("🔴A / CU-08：网关收到 pass_main / pass_investor，两个 12 位口令都有字母和数字、而且不一样")
  void passwordParamsAndComplexity() {
    activate();
    MtOpenService.Result r = open.open(customerId, "real\\standard", 100, null);
    assertThat(r.status()).isEqualTo("DONE");
    assertThat(r.password()).matches(".*[A-Za-z].*").matches(".*[0-9].*");
    Map<String, Object> p = GW.params("user/add").get(0);
    assertThat(p).containsKeys("pass_main", "pass_investor").doesNotContainKey("password");
    String main = String.valueOf(p.get("pass_main"));
    String investor = String.valueOf(p.get("pass_investor"));
    assertThat(main).isEqualTo(r.password()).hasSize(12);
    assertThat(investor).hasSize(12).matches(".*[A-Za-z].*").matches(".*[0-9].*");
    assertThat(investor).as("主密码和投资者密码不能是同一个").isNotEqualTo(main);
  }

  @Test
  @DisplayName("AC-03-05 🟡3：已有 5 个账号时第 6 个拒绝，错误码 ACCOUNT_LIMIT")
  void sixthAccountRejected() {
    activate();
    for (int i = 0; i < 5; i++) {
      jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at) VALUES (?,?,?,?,0,0,'ACTIVE',?)",
          8_500_000L + i, customerId, "real\\standard", 100, LocalDateTime.now());
    }
    assertThatThrownBy(() -> open.open(customerId, "real\\standard", 100, null))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.code()).isEqualTo("ACCOUNT_LIMIT");
          // crm-proto-gap#1 第 4 项：上限可在后台改，错误里带当前上限给门户文案用
          assertThat(e.extra()).containsEntry("limit", 5);
        });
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
    jdbc.update("DELETE FROM customer_notice WHERE customer_id=?", id);
    jdbc.update("DELETE FROM customer WHERE id=? AND id NOT IN (SELECT customer_id FROM perf_event)", id);
  }

  // ------------------------------------------------------------------ 第 2 轮复审后补

  private long otherCustomer(String tag) {
    String email = tag + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email.toLowerCase(), "$2a$10$abcdefghijklmnopqrstuv", "CN", tag,
        null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 13, 4, 0)));
    customers.setStatus(id, Customers.ACTIVE, "STAFF", 1L, LocalDateTime.now());
    return id;
  }

  @Test
  @DisplayName("CU-08：客户改自己账号的主密码 / 只读密码，经网关 user/change_password（login、type、password），记审计、不记密码")
  void changeOwnPassword() {
    activate();
    MtOpenService.Result r = open.openByType(customerId, "STANDARD", 100, null);
    assertThat(r.status()).isEqualTo("DONE");
    open.changePassword(customerId, r.login(), "main", "Abc12345", "127.0.0.1");
    open.changePassword(customerId, r.login(), "investor", "Read0nly9", "127.0.0.1");
    List<Map<String, Object>> sent = GW.params("user/change_password");
    assertThat(sent).hasSize(2);
    assertThat(sent.get(0)).isEqualTo(Map.of("login", r.login(), "type", "main", "password", "Abc12345"));
    assertThat(sent.get(1)).isEqualTo(Map.of("login", r.login(), "type", "investor", "password", "Read0nly9"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type='mt_account' AND object_id=? AND action IN ('改 MT5 主密码','改 MT5 只读密码')"
        + " AND actor_type='CUSTOMER' AND actor_id=?", Long.class, String.valueOf(r.login()), customerId)).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE CONCAT_WS('|', before_json, after_json, extra_json, reason) LIKE '%Abc12345%'"
        + " OR CONCAT_WS('|', before_json, after_json, extra_json, reason) LIKE '%Read0nly9%'", Long.class)).as("审计里没有密码").isZero();
  }

  @Test
  @DisplayName("AC-03-09 CU-08：别人的账号、不存在的账号一律 404（不调网关）；密码不合策略 400 不调网关；MT5 拒绝 400 PASSWORD_REJECTED；不明 502")
  void changePasswordRefusals() {
    activate();
    MtOpenService.Result mine = open.openByType(customerId, "STANDARD", 100, null);
    long other = otherCustomer("pwdother");
    MtOpenService.Result theirs = open.openByType(other, "STANDARD", 100, null);
    GW.calls.clear();
    assertThatThrownBy(() -> open.changePassword(customerId, theirs.login(), "main", "Abc12345", null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.status()).isEqualTo(404));
    assertThatThrownBy(() -> open.changePassword(customerId, 8_999_998L, "main", "Abc12345", null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.status()).isEqualTo(404));
    assertThatThrownBy(() -> open.changePassword(customerId, mine.login(), "main", "abc12", null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("PASSWORD_WEAK"));
    assertThatThrownBy(() -> open.changePassword(customerId, mine.login(), "main", "abcdefghij", null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("PASSWORD_WEAK"));
    assertThatThrownBy(() -> open.changePassword(customerId, mine.login(), "master", "Abc12345", null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("PASSWORD_TYPE_INVALID"));
    assertThat(GW.params("user/change_password")).as("被拒的都没调网关（AC-03-09）").isEmpty();
    GW.passwordMode.set("REJECTED");
    assertThatThrownBy(() -> open.changePassword(customerId, mine.login(), "main", "Abc12345", null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("PASSWORD_REJECTED"));
    GW.passwordMode.set("UNKNOWN");
    assertThatThrownBy(() -> open.changePassword(customerId, mine.login(), "main", "Abc12345", null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.status()).isEqualTo(502));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type='mt_account' AND object_id=?", Long.class,
        String.valueOf(theirs.login()))).as("别人的号：没有我的审计").isZero();
  }

  @Test
  @DisplayName("🔴B：按类型开户，账号快照写 account_type_code；档外杠杆 / 2000 拒")
  void openByTypeWritesTypeCode() {
    activate();
    MtOpenService.Result r = open.openByType(customerId, "STANDARD", 500, null);
    assertThat(r.status()).isEqualTo("DONE");
    assertThat(jdbc.queryForObject("SELECT account_type_code FROM mt_account WHERE login=?", String.class, r.login())).isEqualTo("STANDARD");
    assertThat(GW.params("user/add").get(0)).containsEntry("group", "real\\standard").containsEntry("leverage", 500L);
    assertThatThrownBy(() -> open.openByType(customerId, "STANDARD", 2000, null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isIn("LEVERAGE_TIER", "LEVERAGE_INVALID"));
    assertThatThrownBy(() -> open.open(customerId, "real\\standard", 2000, null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("LEVERAGE_INVALID"));
  }

  @Test
  @DisplayName("🟡3：正常账号 + 发送中 / 不明 / 待人工的开户单一起算 5 个")
  void pendingOrdersCountTowardsLimit() {
    activate();
    for (int i = 0; i < 2; i++) {
      jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at) VALUES (?,?,?,?,0,0,'ACTIVE',?)",
          8_500_010L + i, customerId, "real\\standard", 100, LocalDateTime.now());
    }
    int k = 0;
    for (String st : List.of("SENDING", "UNKNOWN", "MANUAL")) {
      jdbc.update("INSERT INTO mt_open_order (order_no, customer_id, group_name, leverage, status, login, created_at, sent_at) VALUES (?,?,?,?,?,?,?,?)",
          "OPN-T-LIM-" + k, customerId, "real\\standard", 100, st, 8_500_100L + k, LocalDateTime.now(), LocalDateTime.now());
      k++;
    }
    assertThatThrownBy(() -> open.open(customerId, "real\\standard", 100, null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("ACCOUNT_LIMIT"));
    jdbc.update("UPDATE mt_open_order SET status='REFUSED' WHERE order_no='OPN-T-LIM-0'");
    assertThat(open.open(customerId, "real\\standard", 100, null).status()).as("拒掉的单不算，空出一个").isEqualTo("DONE");
    jdbc.update("DELETE FROM mt_account WHERE login >= 8500000 AND login < 8600000");
  }

  @Test
  @DisplayName("🟡3 真并发：已有 4 个账号，4 个请求同时开第 5 个，在客户行上排队，只有 1 个成功（闸门 + data_lock_waits）")
  void concurrentOpensRespectLimit() throws Exception {
    activate();
    for (int i = 0; i < 4; i++) {
      jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at) VALUES (?,?,?,?,0,0,'ACTIVE',?)",
          8_500_020L + i, customerId, "real\\standard", 100, LocalDateTime.now());
    }
    int n = 4;
    ExecutorService ex = Executors.newFixedThreadPool(n);
    List<Future<String>> fs = new ArrayList<>();
    try (RowGate gate = RowGate.customer(env, customerId)) {
      for (int i = 0; i < n; i++) {
        fs.add(ex.submit(() -> {
          try {
            return open.open(customerId, "real\\standard", 100, null).status();
          } catch (BizException e) {
            return e.code();
          }
        }));
      }
      gate.await(n, fs);
    }
    List<String> out = new ArrayList<>();
    for (Future<String> f : fs) out.add(f.get(60, java.util.concurrent.TimeUnit.SECONDS));
    ex.shutdownNow();
    assertThat(out).as("结果：" + out).containsOnlyOnce("DONE");
    assertThat(out.stream().filter("ACCOUNT_LIMIT"::equals).count()).isEqualTo(n - 1L);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_open_order WHERE customer_id=?", Long.class, customerId)).isEqualTo(1);
    jdbc.update("DELETE FROM mt_account WHERE login >= 8500000 AND login < 8600000");
  }

  @Test
  @DisplayName("AC-03-01 R-03-09：不明的单每 5 分钟按登录号查，查不到保持不明；发出 30 分钟还查不到转待人工；待人工可以人工标结果")
  void unknownRecheckThenManual() {
    activate();
    GW.addMode.set("UNKNOWN");
    MtOpenService.Result r = open.openByType(customerId, "STANDARD", 100, null);
    assertThat(r.status()).isEqualTo("UNKNOWN");
    // 刚核对过：这一轮不查
    assertThat(open.recheckUnknown()).isZero();
    assertThat(GW.params("user/get")).isEmpty();
    // 5 分钟前核对过、刚发 10 分钟：查一次，查不到，仍不明
    jdbc.update("UPDATE mt_open_order SET checked_at=UTC_TIMESTAMP(3) - INTERVAL 6 MINUTE, sent_at=UTC_TIMESTAMP(3) - INTERVAL 10 MINUTE WHERE id=?", r.orderId());
    assertThat(open.recheckUnknown()).isZero();
    assertThat(GW.params("user/get")).hasSize(1);
    assertThat(GW.params("user/get").get(0)).isEqualTo(Map.of("login", r.login()));
    assertThat(jdbc.queryForObject("SELECT status FROM mt_open_order WHERE id=?", String.class, r.orderId())).isEqualTo("UNKNOWN");
    // 发出 31 分钟：还查不到 → 待人工
    jdbc.update("UPDATE mt_open_order SET checked_at=UTC_TIMESTAMP(3) - INTERVAL 6 MINUTE, sent_at=UTC_TIMESTAMP(3) - INTERVAL 31 MINUTE WHERE id=?", r.orderId());
    assertThat(open.recheckUnknown()).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT status FROM mt_open_order WHERE id=?", String.class, r.orderId())).isEqualTo("MANUAL");
    assertThat(GW.params("user/add")).as("只查不重发").hasSize(1);
    // 待人工的单人工标作废
    open.manual(r.orderId(), "REFUSED");
    assertThat(jdbc.queryForObject("SELECT status FROM mt_login_pool WHERE login=?", String.class, r.login())).isEqualTo("VOID");
  }

  /**
   * #177 方向 B 复审 ①（P3，两位客户）：开户成功的事务要给上级 IB 写站内信（customer_notice 外键给上级的客户行加共享锁）。
   * 上级 IB 的客户号比客户小；另一个事务按升序"先锁上级、再锁客户"（闸门模拟）。以前开户事务"先锁客户、写信时才碰上级" → 和闸门互等，1213；
   * 现在第一步按升序把客户和上级一起锁上（lockWithParent），只是排在闸门后面等，闸门接着锁客户能拿到。
   */
  @Test
  @DisplayName("#177 方向 B P3：开户通知上级 IB 和\"先锁上级再锁客户\"的事务只排队、不死锁")
  void p3OpenNotifiesParentWithoutDeadlock() throws Exception {
    // #145 残留行（主会话授权改别人用例）：上级 IB 用每个用例开始时建的那位客户（比 kh 先建，号更小），不再另建；开户写只增的业绩事件，客户删不掉
    long ibCustomer = customerId;
    customers.setStatus(ibCustomer, Customers.ACTIVE, "STAFF", 1L, LocalDateTime.now());
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (?,NULL,1,NULL,'ACTIVE',?,?)",
        ibCustomer, LocalDateTime.now(), LocalDateTime.now());
    long kh = otherCustomer("openKH-p3");
    jdbc.update("UPDATE customer SET parent_ib_id=? WHERE id=?", ibCustomer, kh);
    assertThat(ibCustomer).as("上级的客户号比客户小（升序才是先锁上级）").isLessThan(kh);
    ExecutorService ex = Executors.newSingleThreadExecutor();
    try (java.sql.Connection gate = app.crm.testsupport.LockWaits.connect(env)) {
      gate.setAutoCommit(false);
      long gateThread = app.crm.testsupport.LockWaits.threadId(gate);
      try (var ps = gate.prepareStatement("SELECT id FROM customer WHERE id=? FOR UPDATE")) {
        ps.setLong(1, ibCustomer);
        ps.executeQuery().close();
      }
      Future<MtOpenService.Result> f = ex.submit(() -> open.openByType(kh, "STANDARD", 200, null));
      app.crm.testsupport.LockWaits.await(env, gateThread, () -> app.crm.testsupport.LockWaits.waitingFor(env, gateThread), 1, List.of(f), "开户事务等上级 IB 的客户行");
      // 闸门按升序接着锁客户：现在开户事务还没锁客户（排在上级那把锁上），马上拿到；以前它已锁着客户、在等上级 → 死锁
      try (var ps = gate.prepareStatement("SELECT id FROM customer WHERE id=? FOR UPDATE")) {
        ps.setLong(1, kh);
        ps.executeQuery().close();
      }
      gate.commit();
      MtOpenService.Result r = f.get(30, java.util.concurrent.TimeUnit.SECONDS);
      assertThat(r.status()).isEqualTo("DONE");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id=? AND event='E-08'", Long.class, ibCustomer)).isEqualTo(1);
    } finally {
      ex.shutdownNow();
    }
  }

  /** 给客户挂一个上级 IB（ib_node），返回 ib_node.id */
  private long withParentIb() {
    long ibCustomer = otherCustomer("openib");
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (?,NULL,1,NULL,'ACTIVE',?,?)",
        ibCustomer, LocalDateTime.now(), LocalDateTime.now());
    long node = jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id=?", Long.class, ibCustomer);
    jdbc.update("UPDATE customer SET parent_ib_id=? WHERE id=?", ibCustomer, customerId); // 存的是上级的客户 id
    return node;
  }

  @Test
  @DisplayName("AC-03-52 R-03-09 / 🟡3：自动复查查到了 = 已开户：号已用、快照带类型码、写上级 IB 归属段")
  void recheckFoundWritesSnapshotAndOwner() {
    activate();
    long ib = withParentIb();
    GW.addMode.set("UNKNOWN");
    MtOpenService.Result r = open.openByType(customerId, "STANDARD", 200, null);
    jdbc.update("UPDATE mt_open_order SET checked_at=UTC_TIMESTAMP(3) - INTERVAL 6 MINUTE WHERE id=?", r.orderId());
    GW.exists.set(true);
    assertThat(open.recheckUnknown()).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT status FROM mt_open_order WHERE id=?", String.class, r.orderId())).isEqualTo("DONE");
    assertThat(jdbc.queryForObject("SELECT status FROM mt_login_pool WHERE login=?", String.class, r.login())).isEqualTo("USED");
    assertThat(jdbc.queryForObject("SELECT account_type_code FROM mt_account WHERE login=?", String.class, r.login())).isEqualTo("STANDARD");
    assertThat(jdbc.queryForObject("SELECT ib_id FROM account_attr_log WHERE login=? AND effective_to_mt5_utc IS NULL", Long.class, r.login())).isEqualTo(ib);
  }

  @Test
  @DisplayName("🟡3：人工核对查到、人工标成功，两条成功路径都写归属段和类型码")
  void manualAndCheckWriteOwnerSegment() {
    activate();
    long ib = withParentIb();
    GW.addMode.set("UNKNOWN");
    MtOpenService.Result a = open.openByType(customerId, "STANDARD", 100, null);
    MtOpenService.Result b = open.openByType(customerId, "STANDARD", 100, null);
    GW.exists.set(true);
    assertThat(open.check(a.orderId()).get("status")).isEqualTo("DONE");
    open.manual(b.orderId(), "DONE");
    for (long login : List.of(a.login(), b.login())) {
      assertThat(jdbc.queryForObject("SELECT ib_id FROM account_attr_log WHERE login=? AND effective_to_mt5_utc IS NULL", Long.class, login)).isEqualTo(ib);
      assertThat(jdbc.queryForObject("SELECT account_type_code FROM mt_account WHERE login=?", String.class, login)).isEqualTo("STANDARD");
    }
  }
}
