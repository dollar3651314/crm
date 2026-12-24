package app.crm.ib.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.common.error.BizException;
import app.crm.customer.api.Customers;
import app.crm.ib.api.ReviewScopeOps;
import app.crm.ib.api.ReviewScopeOps.Kind;
import app.crm.ib.api.ReviewScopeOps.Order;
import app.crm.ib.api.ReviewScopeOps.Scope;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import app.crm.arch.LeftoverRowsGuard;
import app.crm.arch.TestRows;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;

/**
 * 契约 H 的公共部分（第 5 批 B5-1 派工前，我方写，外包原样放进仓库、不许改）。
 *
 * <p>每个用例自己造一片新的 IB 树（客户经 {@code Customers.create}，IB 节点直接插 {@code ib_node}：V9 的表，B5-1 只加列不改已有列），
 * 链号、方案号、单号都用新的（登记只增不删，不能清表）。只经 {@link ReviewScopeOps} 读写在审登记，不碰 {@code review_scope} 的表结构。
 *
 * <p>树（{@link Tree}）：
 * <pre>
 *   T（顶级）─ A ─ B        链 c1 = T、A、B
 *          └ A2            链 c2 = T、A2
 *   U（顶级）─ C            链 c3 = U、C
 * </pre>
 * 并发用例的闸门（{@link Gate}）：用迁移账号另开连接先锁住顶级 IB 行，等应用里的请求都排到这一行上
 * （{@code performance_schema.data_lock_waits}），再放开，不靠睡固定时间（同契约 A 的 WalletGate）。
 */
abstract class ReviewScopeContractSupport {

  /**
   * 本类写的返佣在审登记（review_scope）类结束删掉（arch/LeftoverRowsGuard，#130 ②，crm-leftover-rows#2）：并发用例每次留的行数不一样
   * （CI 两次 70 / 72），留着名单对不上；在审的行还会挡住后面用例按 IB 的互斥检查。客户、员工不删（有的连着只增的钱包流水），照旧按存量名单。
   */
  static LeftoverRowsGuard.Marks reviewScopeMarks;

  @BeforeAll
  static void markReviewScope() {
    reviewScopeMarks = TestRows.mark();
  }

  @AfterAll
  static void deleteReviewScope() {
    assertThat(TestRows.deleteReviewScopeSince(reviewScopeMarks)).as("清理后本类在 review_scope 一行不留").isZero();
  }
  static final AtomicLong SEQ = new AtomicLong(System.currentTimeMillis() % 1_000_000_000L * 1000);

  @Autowired
  ReviewScopeOps ops;
  @Autowired
  Customers customers;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PlatformTransactionManager txm;
  @Autowired
  Environment env;

  static long next() {
    return SEQ.incrementAndGet();
  }

  /** 新单（单类型固定、单号唯一） */
  static Order order(String type) {
    return new Order(type, "H-" + next());
  }

  <T> T tx(Supplier<T> body) {
    return new TransactionTemplate(txm).execute(s -> body.get());
  }

  void txRun(Runnable body) {
    tx(() -> {
      body.run();
      return null;
    });
  }

  /** 在事务里调一次：成功返回 "OK"，业务拒绝返回错误码 */
  String call(Runnable body) {
    try {
      txRun(body);
      return "OK";
    } catch (BizException e) {
      return e.code();
    }
  }

  long newCustomer() {
    String email = "reviewH" + next() + "@example.test";
    return customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "在审互斥契约", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 20, 2, 0)));
  }

  /** 新 IB 节点：parent 为空 = 顶级 */
  long newIb(Long parent) {
    long c = newCustomer();
    int level = parent == null ? 1 : jdbc.queryForObject("SELECT level FROM ib_node WHERE id = ?", Integer.class, parent) + 1;
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (?, ?, ?, NULL, 'ACTIVE', ?, ?)", c,
        parent, level, LocalDateTime.of(2026, 12, 20, 2, 0), LocalDateTime.of(2026, 12, 20, 2, 0));
    return jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id = ?", Long.class, c);
  }

  /** 一片新树和新的链号、方案号（见类注释） */
  final class Tree {
    final long t = newIb(null);
    final long a = newIb(t);
    final long b = newIb(a);
    final long a2 = newIb(t);
    final long u = newIb(null);
    final long c = newIb(u);
    final long c1 = next();
    final long c2 = next();
    final long c3 = next();
    final long p1 = next();
    final long p2 = next();
    final long p9 = next();
    final Map<String, Long> names = new LinkedHashMap<>();

    Tree() {
      names.put("T", t);
      names.put("A", a);
      names.put("B", b);
      names.put("A2", a2);
      names.put("U", u);
      names.put("C", c);
      names.put("c1", c1);
      names.put("c2", c2);
      names.put("c3", c3);
      names.put("p1", p1);
      names.put("p2", p2);
      names.put("p9", p9);
    }

    /** 按名字造范围："T A B" / "c1" / "p1"，空串 = 空集合 */
    Scope scope(String ibs, String chains, String plans) {
      return new Scope(ids(ibs), ids(chains), ids(plans));
    }

    Set<Long> ids(String s) {
      Set<Long> out = new LinkedHashSet<>();
      for (String n : s.trim().split("\\s+")) {
        if (n.isEmpty()) continue;
        Long id = names.get(n);
        if (id == null) throw new IllegalArgumentException("没有这个名字：" + n);
        out.add(id);
      }
      return out;
    }

    Scope chain1() {
      return scope("T A B", "c1", "");
    }

    Scope chain2() {
      return scope("T A2", "c2", "");
    }

    Scope subtreeT() {
      return scope("T A B A2", "", "p1 p2");
    }
  }

  /** 登记（在一个事务里），返回 "OK" 或错误码 */
  String register(Order o, Kind k, Scope s) {
    return call(() -> ops.register(o, k, s));
  }

  /** 这些 IB 上压着的在审单号 */
  List<String> activeNos(Set<Long> ibIds) {
    List<String> out = new ArrayList<>();
    for (ReviewScopeOps.Conflict c : ops.activeOn(ibIds)) out.add(c.order().no());
    return out;
  }

  void assertConflictWith(BizException e, Order with) {
    assertThat(e.status()).isEqualTo(409);
    assertThat(e.code()).isEqualTo(ReviewScopeOps.CONFLICT);
    assertThat(e.extra()).as("extra 带冲突单的单类型、单号").containsEntry("orderType", with.type()).containsEntry("orderNo", with.no());
  }

  // ------------------------------------------------------------------ 闸门

  /** 另开一条连接（迁移账号：只有它能读 data_lock_waits）先锁住一行 ib_node，等应用里的事务排上再放开或改它 */
  static final class Gate implements AutoCloseable {
    private final Environment env;
    private final Connection conn;
    private final long threadId;

    private Gate(Environment env, Connection conn, long threadId) {
      this.env = env;
      this.conn = conn;
      this.threadId = threadId;
    }

    private static Connection connect(Environment env) throws SQLException {
      return DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
          env.getProperty("spring.flyway.password", ""));
    }

    static Gate lockIb(Environment env, long ibId) throws SQLException {
      Connection c = connect(env);
      c.setAutoCommit(false);
      try (PreparedStatement ps = c.prepareStatement("SELECT id FROM ib_node WHERE id = ? FOR UPDATE")) {
        ps.setLong(1, ibId);
        ps.executeQuery().close();
      }
      long tid;
      try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT PS_CURRENT_THREAD_ID()")) {
        rs.next();
        tid = rs.getLong(1);
      }
      return new Gate(env, c, tid);
    }

    /** 在等闸门的事务数（按阻塞事务认，不按线程号：页重组会把闸门的行锁挂到等待者名下，见 {@link app.crm.testsupport.LockWaits}） */
    long waiting() throws SQLException {
      return app.crm.testsupport.LockWaits.waitingFor(env, threadId);
    }

    /** 等到"在等闸门的事务 + 已经做完的任务"至少 n 个；20 秒没到位就失败 */
    void await(int n, List<? extends Future<?>> tasks) throws Exception {
      app.crm.testsupport.LockWaits.await(env, threadId, this::waiting, n, tasks, "等闸门的事务");
    }

    /** 在闸门的事务里执行一条写语句（例如把顶级 IB 挂到别人下面），close 时提交 */
    void update(String sql, Object... args) throws SQLException {
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
        ps.executeUpdate();
      }
    }

    boolean commitOnClose;

    @Override
    public void close() throws SQLException {
      try {
        if (commitOnClose) conn.commit();
        else conn.rollback();
      } finally {
        conn.close();
      }
    }
  }

  /** 另开一条连接试着马上锁一行 ib_node（NOWAIT）：锁得到返回 true（随即放开），被别的事务锁着返回 false */
  boolean ibRowFree(long ibId) throws SQLException {
    try (Connection c = DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
        env.getProperty("spring.flyway.password", ""))) {
      c.setAutoCommit(false);
      try (PreparedStatement ps = c.prepareStatement("SELECT id FROM ib_node WHERE id = ? FOR UPDATE NOWAIT")) {
        ps.setLong(1, ibId);
        ps.executeQuery().close();
        c.rollback();
        return true;
      } catch (SQLException e) {
        c.rollback();
        if (e.getErrorCode() == 3572) return false; // ER_LOCK_NOWAIT
        throw e;
      }
    }
  }
}
