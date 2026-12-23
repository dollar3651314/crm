package app.crm.admin.auth;

import app.crm.common.error.BizException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真并发用例的共用件（从 StaffConcurrencyTest 抽出来，第 1 批 D2 审批中心的并发用例也用）：闸门 + performance_schema.data_lock_waits，不靠睡。
 * 用另一条数据库连接先锁住两个请求都要锁的那一行（"闸门"），第一个请求排上队后再发第二个，两个都在等锁（或第二个根本不用等锁、已做完）才放开。
 * 少加锁、锁顺序不对的写法每次都暴露（第一个请求没排上队会直接失败），而不是碰运气。运行账号没有 data_lock_waits 的权限，用迁移账号读
 * （scripts/ci-db-accounts.sh 只给了它这张表的 SELECT；只在 CI 和本机测试库这样建）。
 */
abstract class ConcurrencySupport extends AdminTestSupport {
  @Autowired
  DataSource dataSource;
  @Autowired
  org.springframework.core.env.Environment env;

  final ExecutorService pool = Executors.newFixedThreadPool(2);

  long count(String sql, Object... args) {
    return jdbc.queryForObject(sql, Long.class, args);
  }

  Map<String, Object> req(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
    m.putIfAbsent("reason", "并发测试");
    m.putIfAbsent("confirm", true);
    return m;
  }

  /** 现在有几个事务在等行锁 */
  long lockWaits() throws java.sql.SQLException {
    try (Connection c = java.sql.DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
        env.getProperty("spring.flyway.password", ""));
        java.sql.Statement st = c.createStatement();
        java.sql.ResultSet rs = st.executeQuery("SELECT COUNT(DISTINCT REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits")) {
      rs.next();
      return rs.getLong(1);
    }
  }

  /**
   * 现在有几个连接在等 MySQL 命名锁（邮箱全系统唯一的邮箱锁 {@code EmailOwners.claim}，Amos 2026-12-18）：data_lock_waits 只有行锁，看不到命名锁；
   * 等命名锁的连接在 PROCESSLIST 里 STATE = 'User lock'（运行账号看得到自己账号的连接，请求都用运行账号）
   */
  long userLockWaits() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.PROCESSLIST WHERE STATE = 'User lock'", Long.class);
  }

  /**
   * 在等这个邮箱的邮箱锁（{@code EmailOwners.claim}）的连接数：按锁名数 performance_schema.metadata_locks 里 PENDING 的用户级锁
   * （crm-rule15-legacy-review#1 🟡1：不按锁名数的话，别的用例、别的邮箱在等命名锁也会算进来）。迁移账号连（有 metadata_locks 的 SELECT，scripts/ci-db-accounts.sh）
   */
  long emailLockWaits(String emailLc) throws java.sql.SQLException {
    try (java.sql.Connection c = app.crm.testsupport.LockWaits.connect(env);
        java.sql.PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM performance_schema.metadata_locks WHERE OBJECT_TYPE = 'USER LEVEL LOCK'"
            + " AND LOCK_STATUS = 'PENDING' AND OBJECT_NAME = " + EMAIL_LOCK_NAME)) {
      ps.setString(1, emailLc);
      try (java.sql.ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  /** 邮箱锁的锁名（和 EmailOwners.LOCK_NAME 同一个式子；迁移账号连的是同一个库，DATABASE() 一样） */
  static final String EMAIL_LOCK_NAME = "CONCAT('crm-email:', LEFT(SHA2(CONCAT(DATABASE(), '/', ?), 256), 48))";

  /**
   * 等到"在等锁的事务 + done 里已经做完的任务"至少 n 个（第二个请求不用等锁就做完了也算到位：那说明它根本不和第一个争锁）。
   * 20 秒没到位就失败：没排上队就不是真并发，测不出锁顺序。
   */
  void awaitQueued(int n, String what, Future<?>... done) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (true) {
      long waiting = lockWaits() + userLockWaits();
      long finished = java.util.Arrays.stream(done).filter(Future::isDone).count();
      if (waiting + finished >= n) return;
      if (System.nanoTime() > end) throw new AssertionError(what + "：20 秒内没排上队（在等锁的事务 " + waiting + " 个，做完的 " + finished + " 个）");
      Thread.sleep(20);
    }
  }

  /** 闸门：用另一条连接先拿住两个请求都要的锁 */
  interface Gate {
    void hold(Connection c) throws Exception;
  }

  /** 一个请求的结果：状态码 + 错误码（成功时是 OK） */
  record Res(int status, String code) {
    @Override
    public String toString() {
      return status + " " + code;
    }
  }

  /** 直接调服务层的任务（例如定时释放）正常做完算 OK；接口请求看状态码 */
  static Res res(Object o) throws Exception {
    if (!(o instanceof MvcResult r)) return new Res(200, "OK");
    int st = r.getResponse().getStatus();
    if (st == 200) return new Res(200, "OK");
    JsonNode b = body(r);
    return new Res(st, b.path("code").asString());
  }

  /**
   * 用另一条连接锁住 gateSql 选中的行（闸门），同时发出两个请求；first 先发、等它排上队再发 second（两个请求的入队顺序固定），
   * 都排上队后放开闸门，返回两个结果（按 first、second 的顺序）。
   */
  List<Res> race(String gateSql, Object gateArg, Callable<?> first, Callable<?> second) throws Exception {
    return race(gateSql, List.of(gateArg), first, second);
  }

  List<Res> race(String gateSql, List<?> gateArgs, Callable<?> first, Callable<?> second) throws Exception {
    return race(c -> {
      try (PreparedStatement ps = c.prepareStatement(gateSql)) {
        for (int i = 0; i < gateArgs.size(); i++) ps.setObject(i + 1, gateArgs.get(i));
        ps.execute();
      }
    }, first, second);
  }

  /** 闸门是任意语句（例如插一行占住唯一键）；放开时回滚，闸门做的事不留下 */
  List<Res> race(Gate g, Callable<?> first, Callable<?> second) throws Exception {
    try (Connection gate = dataSource.getConnection()) {
      gate.setAutoCommit(false);
      g.hold(gate);
      Future<?> f1 = pool.submit(first);
      awaitQueued(1, "第一个请求等闸门");
      assertThat(f1.isDone()).as("闸门没放开时第一个请求应该在排队等锁").isFalse();
      Future<?> f2 = pool.submit(second);
      awaitQueued(2, "第二个请求排在第一个后面（或不用等锁已经做完）", f2);
      assertThat(f1.isDone()).as("闸门没放开时第一个请求应该还在排队").isFalse();
      gate.rollback();
      return List.of(res(f1.get(30, TimeUnit.SECONDS)), res(f2.get(30, TimeUnit.SECONDS)));
    }
  }

  /** 直接调服务层（不经过接口）：返回成功 OK、业务拒绝的错误码，或别的异常的类名 */
  static String outcome(Future<?> f) throws Exception {
    try {
      f.get(30, TimeUnit.SECONDS);
      return "OK";
    } catch (java.util.concurrent.ExecutionException e) {
      return e.getCause() instanceof BizException b ? b.code() : e.getCause().getClass().getSimpleName();
    }
  }
}
