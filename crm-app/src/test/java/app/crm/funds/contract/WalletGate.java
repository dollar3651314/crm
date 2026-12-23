package app.crm.funds.contract;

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
 * 契约 A 的并发闸门（做法同 tradeacct.RowGate）：另开一条连接先锁住钱包行，等应用里的请求都排到这一行上
 * （performance_schema.data_lock_waits），再放开。没锁就读、读完再写的实现这时会读到同一个旧值，丢更新每次都暴露。
 * 用迁移账号连（只有它能读 data_lock_waits，scripts/ci-db-accounts.sh）。
 */
final class WalletGate implements AutoCloseable {
  private final Environment env;
  private final Connection conn;
  private final long threadId;

  private WalletGate(Environment env, Connection conn, long threadId) {
    this.env = env;
    this.conn = conn;
    this.threadId = threadId;
  }

  private static Connection connect(Environment env) throws SQLException {
    return DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
        env.getProperty("spring.flyway.password", ""));
  }

  /**
   * 按 (customer_id, kind) 锁：这样唯一索引那一条和主键那一条都在闸门手里，不管实现按哪条路锁，都直接排在闸门后面
   * （只锁主键的话，第一个请求拿到唯一索引那条后卡在主键上，其余请求排在它后面，数不到）。
   */
  static WalletGate lock(Environment env, long customerId, String kind) throws SQLException {
    Connection c = connect(env);
    c.setAutoCommit(false);
    try (PreparedStatement ps = c.prepareStatement("SELECT id FROM wallet WHERE customer_id = ? AND kind = ? FOR UPDATE")) {
      ps.setLong(1, customerId);
      ps.setString(2, kind);
      ps.executeQuery().close();
    }
    long tid;
    try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT PS_CURRENT_THREAD_ID()")) {
      rs.next();
      tid = rs.getLong(1);
    }
    return new WalletGate(env, c, tid);
  }

  /** B6-10（E-47）：锁住某审批人某服务器日的累计行（主键），并发通过的两张都排在它后面 */
  static WalletGate dayTotal(Environment env, long reviewerId, java.time.LocalDate day) throws SQLException {
    Connection c = connect(env);
    c.setAutoCommit(false);
    try (PreparedStatement ps = c.prepareStatement("SELECT total FROM approval_day_total WHERE reviewer_id = ? AND server_day = ? FOR UPDATE")) {
      ps.setLong(1, reviewerId);
      ps.setObject(2, day);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) throw new IllegalStateException("累计行还不存在：先通过一张建出来");
      }
    }
    long tid;
    try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT PS_CURRENT_THREAD_ID()")) {
      rs.next();
      tid = rs.getLong(1);
    }
    return new WalletGate(env, c, tid);
  }

  /** 第 7 批 B7-2 ⑦：锁住一张资金单（主键），审批通过和启动转换都排在它后面 */
  static WalletGate fundTx(Environment env, long fundTxId) throws SQLException {
    Connection c = connect(env);
    c.setAutoCommit(false);
    try (PreparedStatement ps = c.prepareStatement("SELECT id FROM fund_tx WHERE id = ? FOR UPDATE")) {
      ps.setLong(1, fundTxId);
      ps.executeQuery().close();
    }
    long tid;
    try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT PS_CURRENT_THREAD_ID()")) {
      rs.next();
      tid = rs.getLong(1);
    }
    return new WalletGate(env, c, tid);
  }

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

  /** 等到"在等闸门的事务 + 已经做完的任务"至少 n 个；20 秒没到位就失败 */
  void await(int n, List<? extends Future<?>> tasks) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (true) {
      long w = waiting();
      long done = tasks.stream().filter(Future::isDone).count();
      if (w + done >= n) return;
      if (System.nanoTime() > end) {
        throw new AssertionError("20 秒内没排上队：等闸门的事务 " + w + " 个，做完的 " + done + " 个，要 " + n + " 个（闸门线程 " + threadId + "）\n" + diagnose());
      }
      Thread.sleep(20);
    }
  }

  /**
   * 没排上队时把"任务卡在哪"打出来（crm-restore-flaky#1：CI 上转换明明排在闸门后面、闸门一放就做完，data_lock_waits 却数到 0）：
   * 数据库里所有在等的锁、等的是谁（data_locks / data_lock_waits）、在等的元数据锁、各连接在做什么（threads），
   * 以及 JVM 里业务线程的调用栈（在等连接池、等数据库回包，还是别处）。读不到的项写原因，不影响断言本身。
   */
  String diagnose() {
    StringBuilder b = new StringBuilder("—— 诊断 ——\n");
    dump(b, "在等的行锁（data_locks WAITING）",
        "SELECT THREAD_ID, ENGINE_TRANSACTION_ID, OBJECT_NAME, INDEX_NAME, LOCK_MODE, LOCK_DATA FROM performance_schema.data_locks WHERE LOCK_STATUS = 'WAITING'");
    dump(b, "锁等待（data_lock_waits）",
        "SELECT REQUESTING_THREAD_ID, BLOCKING_THREAD_ID, REQUESTING_ENGINE_LOCK_ID, BLOCKING_ENGINE_LOCK_ID FROM performance_schema.data_lock_waits");
    dump(b, "闸门线程拿着的锁",
        "SELECT OBJECT_NAME, INDEX_NAME, LOCK_TYPE, LOCK_MODE, LOCK_STATUS, LOCK_DATA FROM performance_schema.data_locks WHERE THREAD_ID = " + threadId);
    dump(b, "在等的元数据锁（metadata_locks PENDING）",
        "SELECT OWNER_THREAD_ID, OBJECT_TYPE, OBJECT_SCHEMA, OBJECT_NAME, LOCK_TYPE FROM performance_schema.metadata_locks WHERE LOCK_STATUS = 'PENDING'");
    dump(b, "各连接在做什么（threads，有语句或在等的）",
        "SELECT THREAD_ID, PROCESSLIST_ID, PROCESSLIST_USER, PROCESSLIST_COMMAND, PROCESSLIST_TIME, PROCESSLIST_STATE, LEFT(PROCESSLIST_INFO, 160)"
            + " FROM performance_schema.threads WHERE TYPE = 'FOREGROUND' AND (PROCESSLIST_INFO IS NOT NULL OR PROCESSLIST_STATE IS NOT NULL)");
    b.append("[JVM 业务线程调用栈]\n");
    Thread.getAllStackTraces().forEach((t, st) -> {
      if (t == Thread.currentThread() || !java.util.Arrays.stream(st).anyMatch(f -> f.getClassName().startsWith("app.crm."))) return;
      b.append("  ").append(t.getName()).append(" ").append(t.getState()).append('\n');
      // 栈顶 4 帧（卡在哪：等数据库回包 / 等连接池 / 别处）+ 连接池和本项目的帧（谁调的）
      int shown = 0;
      for (int i = 0; i < st.length && shown < 16; i++) {
        String c = st[i].getClassName();
        if (i < 4 || c.startsWith("app.crm.") || c.startsWith("com.zaxxer.")) {
          b.append("    at ").append(st[i]).append('\n');
          shown++;
        }
      }
    });
    return b.toString();
  }

  private void dump(StringBuilder b, String title, String sql) {
    b.append('[').append(title).append("]\n");
    try (Connection c = connect(env); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      int cols = rs.getMetaData().getColumnCount();
      int rows = 0;
      while (rs.next() && rows++ < 40) {
        b.append("  ");
        for (int i = 1; i <= cols; i++) b.append(i > 1 ? " | " : "").append(rs.getString(i));
        b.append('\n');
      }
      if (rows == 0) b.append("  （没有）\n");
    } catch (SQLException e) {
      b.append("  读不到：").append(e.getMessage()).append('\n');
    }
  }

  @Override
  public void close() throws SQLException {
    if (conn.isClosed()) return; // 用例里先手动放开、try-with-resources 再关一次
    try {
      conn.rollback();
    } finally {
      conn.close();
    }
  }
}
