package app.crm.tradeacct;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.springframework.core.env.Environment;

/**
 * 真并发用例的闸门（做法同 admin.auth.ConcurrencySupport，不靠睡）：另开一条数据库连接（不占应用的连接池）先锁住客户行，
 * 等应用里的请求都排到这一行的锁上（performance_schema.data_lock_waits 里"被闸门挡住"的事务数），再放开。
 * 少加锁的写法这时不排队、直接做完，判重 / 计数就会同时看到 0——每次都暴露，不碰运气。
 * 用迁移账号连（只有它有 data_lock_waits 的 SELECT，scripts/ci-db-accounts.sh）。
 */
final class RowGate implements AutoCloseable {
  private final Environment env;
  private final Connection conn;
  private final long threadId;

  private RowGate(Environment env, Connection conn, long threadId) {
    this.env = env;
    this.conn = conn;
    this.threadId = threadId;
  }

  private static Connection connect(Environment env) throws SQLException {
    return DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
        env.getProperty("spring.flyway.password", ""));
  }

  /** 锁住这个客户行，直到 {@link #close} */
  static RowGate customer(Environment env, long customerId) throws SQLException {
    Connection c = connect(env);
    c.setAutoCommit(false);
    try (PreparedStatement ps = c.prepareStatement("SELECT id FROM customer WHERE id = ? FOR UPDATE")) {
      ps.setLong(1, customerId);
      ps.executeQuery().close();
    }
    long tid;
    try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT PS_CURRENT_THREAD_ID()")) {
      rs.next();
      tid = rs.getLong(1);
    }
    return new RowGate(env, c, tid);
  }

  /** 现在有几个事务在等闸门拿着的锁 */
  long waiting() throws SQLException {
    try (Connection c = connect(env);
        PreparedStatement ps = c.prepareStatement(
            "SELECT COUNT(DISTINCT REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits WHERE BLOCKING_THREAD_ID = ?")) {
      ps.setLong(1, threadId);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  /** 等到"在等闸门的事务 + 已经做完的任务"至少 n 个；20 秒没到位就失败（没排上队就测不出锁） */
  void await(int n, List<? extends Future<?>> tasks) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (true) {
      long w = waiting();
      long done = tasks.stream().filter(Future::isDone).count();
      if (w + done >= n) return;
      if (System.nanoTime() > end) throw new AssertionError("20 秒内没排上队：等闸门的事务 " + w + " 个，做完的 " + done + " 个，要 " + n + " 个");
      Thread.sleep(20);
    }
  }

  @Override
  public void close() throws SQLException {
    try {
      conn.rollback();
    } finally {
      conn.close();
    }
  }
}
