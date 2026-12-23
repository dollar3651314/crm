package app.crm.customer;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.admin.api.AdminContext;
import app.crm.customer.internal.CustomerProfileService;
import app.crm.testsupport.LockWaits;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * crm-rule15-legacy#1（LockOrder 规则 15 存量 #22、#23，"RR 快照早于加锁"）：分配销售、离职交接以前"事务里先普通读（销售在职 / 名下客户列表）、再逐个锁客户行"，
 * 改成"事务第一句就加锁读客户行"。每条造"等锁期间别人提交了一笔"：闸门（迁移账号另一条连接）先锁住客户行，请求排上队（{@link LockWaits#await}）后，
 * 闸门在同一个事务里改销售并提交；改前的写法读的是排队前定下的旧快照，结果错（每条用例的说明里写了改前的结果）。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-rule15-customer")
@ActiveProfiles("test")
class CustomerRule15DbTest {
  @Autowired
  CustomerProfileService service;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  Environment env;

  final ExecutorService pool = Executors.newFixedThreadPool(2);
  long roleAll;
  long allStaff;
  long ownStaff;
  long otherStaff;
  long c1;
  long c2;

  @BeforeEach
  void setUp() {
    clean();
    jdbc.update("INSERT INTO role (name, data_scope, builtin, status, version, created_at) VALUES ('R15 范围全部','ALL',0,'ACTIVE',0,?)", LocalDateTime.now());
    roleAll = jdbc.queryForObject("SELECT id FROM role WHERE name = 'R15 范围全部'", Long.class);
    allStaff = staff("r15-all@example.test");
    ownStaff = staff("r15-own@example.test");
    otherStaff = staff("r15-other@example.test");
    c1 = customer("KH-R15-0001", ownStaff);
    c2 = customer("KH-R15-0002", otherStaff);
  }

  @AfterEach
  void tearDown() {
    pool.shutdownNow();
    clean();
  }

  private void clean() {
    jdbc.update("DELETE FROM sales_assignment_log WHERE customer_id IN (SELECT id FROM customer WHERE customer_no LIKE 'KH-R15-%')");
    jdbc.update("DELETE FROM customer_handover WHERE to_staff IN (SELECT id FROM staff WHERE email LIKE 'r15-%@example.test')"
        + " OR from_staff IN (SELECT id FROM staff WHERE email LIKE 'r15-%@example.test')");
    jdbc.update("DELETE FROM customer WHERE customer_no LIKE 'KH-R15-%'");
    jdbc.update("DELETE FROM staff WHERE email LIKE 'r15-%@example.test'");
    jdbc.update("DELETE FROM role WHERE name = 'R15 范围全部'");
  }

  private long staff(String email) {
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at) VALUES (?,?,?,?,'ACTIVE','x',?)",
        email, email, email.split("@")[0], roleAll, LocalDateTime.now());
    return jdbc.queryForObject("SELECT id FROM staff WHERE email = ?", Long.class, email);
  }

  private long customer(String no, Long salesId) {
    jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, sales_id, ref_source, created_at, updated_at)"
        + " VALUES (?,?,?,?, 'x', 'CN', 'ACTIVE', ?, '自然流量', ?, ?)", no, no.toLowerCase() + "@example.test", no.toLowerCase() + "@example.test", no, salesId,
        LocalDateTime.now(), LocalDateTime.now());
    return jdbc.queryForObject("SELECT id FROM customer WHERE customer_no = ?", Long.class, no);
  }

  private AdminContext ctx() {
    return new AdminContext(allStaff, "r15-all", "r15-all@example.test", null, Set.of("XS-04", "XS-07"), "127.0.0.1", "hash", false, "ALL");
  }

  private Long salesOf(long customerId) {
    return jdbc.queryForObject("SELECT sales_id FROM customer WHERE id = ?", Long.class, customerId);
  }

  /** 闸门：迁移账号另开连接、开事务、锁住客户行 */
  private Connection gate(long customerId) throws Exception {
    Connection g = LockWaits.connect(env);
    g.setAutoCommit(false);
    exec(g, "SELECT id FROM customer WHERE id = ? FOR UPDATE", customerId);
    return g;
  }

  private static void exec(Connection g, String sql, Object... args) throws Exception {
    try (PreparedStatement ps = g.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
      ps.execute();
    }
  }

  private void await(Connection g, Future<?> f, String what) throws Exception {
    long t = LockWaits.threadId(g);
    LockWaits.await(env, t, () -> LockWaits.waitingFor(env, t), 1, List.of(f), what);
    assertThat(f.isDone()).as("闸门没放开时 " + what + " 应该还在排队").isFalse();
  }

  @Test
  @DisplayName("#22 分配销售排在客户行的锁后面时，别人刚把客户改给了另一位销售：锁上后按现在的销售改，分配成功。改前：先普通读销售在职定了快照，"
      + "锁上后读到的是改前的销售，按旧值条件更新改不到，整批 409 SALES_CHANGED")
  void assignSeesSalesChangedWhileQueued() throws Exception {
    try (Connection g = gate(c1)) {
      Future<Map<String, Object>> a = pool.submit(() -> service.assign(ctx(), List.of(c1), otherStaff, "R15 分配"));
      await(g, a, "分配销售");
      // 闸门这边（同一个事务）把 c1 改给 allStaff 并提交，等同别人先做完一笔分配
      exec(g, "UPDATE customer SET sales_id = ? WHERE id = ?", allStaff, c1);
      g.commit();
      assertThat(a.get()).containsEntry("changed", 1);
    }
    assertThat(salesOf(c1)).isEqualTo(otherStaff);
  }

  @Test
  @DisplayName("#23 离职交接排在客户行的锁后面时，别人刚把另一个客户分给了离职的人：锁上后按现在名下的客户交接，两个都交走。改前：先普通读名下客户列表，"
      + "等锁期间刚分过来的客户不在列表里，交接完还挂在离职的人名下（customers=1）")
  void handoverSeesCustomerAssignedWhileQueued() throws Exception {
    try (Connection g = gate(c1)) {
      Future<Map<String, Object>> a = pool.submit(() -> service.handover(ctx(), ownStaff, allStaff, "R15 离职"));
      await(g, a, "离职交接");
      // 闸门这边把 c2 分给离职的 ownStaff 并提交
      exec(g, "UPDATE customer SET sales_id = ? WHERE id = ?", ownStaff, c2);
      g.commit();
      assertThat(a.get()).containsEntry("customers", 2);
    }
    assertThat(salesOf(c1)).isEqualTo(allStaff);
    assertThat(salesOf(c2)).as("等锁期间分给离职的人的客户也交走").isEqualTo(allStaff);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE sales_id = ? AND customer_no LIKE 'KH-R15-%'", Integer.class, ownStaff)).isZero();
  }
}
