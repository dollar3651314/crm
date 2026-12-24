package app.crm.testsupport;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.springframework.core.env.Environment;

/**
 * 并发用例的闸门共用工具（crm-restore-flaky#1）：数"有几个事务在等某条连接拿着的锁"，并在没排上队时打诊断。
 * 用迁移账号连（测试库专门给了 performance_schema 几张表的 SELECT，scripts/ci-db-accounts.sh）。
 *
 * <p><b>按阻塞事务认，不按阻塞线程号认。</b>等待者先改了同一页上别的行、让行变长时，InnoDB 重组 / 分裂这一页、把页上的行锁搬到新位置，
 * MySQL 8.4 给搬过去的锁记的 THREAD_ID 是"做搬动的线程"（就是在等的那个），于是闸门的行锁在 performance_schema 里挂到了等待者名下：
 * {@code data_lock_waits.BLOCKING_THREAD_ID} 等于等待者自己，按闸门线程号数到 0（CI 上 {@code RestoreGateWithdrawDbTest} 偶发
 * "20 秒内没排上队"的根因，诊断和本机复现见 {@code LockWaitsDbTest}）。搬过去的锁 ENGINE_TRANSACTION_ID 不变；表级意向锁从不搬，
 * 线程号一直对。所以先用"这条线程名下的表锁"认出它的事务，再按 {@code BLOCKING_ENGINE_TRANSACTION_ID} 数等它的事务。
 */
public final class LockWaits {
  private LockWaits() {}

  /** 迁移账号连接（不占应用的连接池） */
  public static Connection connect(Environment env) throws SQLException {
    return DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
        env.getProperty("spring.flyway.password", ""));
  }

  /** 这条连接在 performance_schema 里的线程号 */
  public static long threadId(Connection c) throws SQLException {
    try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT PS_CURRENT_THREAD_ID()")) {
      rs.next();
      return rs.getLong(1);
    }
  }

  /** 在等 blockingThread 那条连接的事务所拿的锁的事务数（按阻塞事务认，见类注释） */
  public static long waitingFor(Environment env, long blockingThread) throws SQLException {
    return count(env, "SELECT COUNT(DISTINCT w.REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits w"
        + " WHERE w.BLOCKING_ENGINE_TRANSACTION_ID IN (SELECT l.ENGINE_TRANSACTION_ID FROM performance_schema.data_locks l"
        + " WHERE l.THREAD_ID = ? AND l.LOCK_TYPE = 'TABLE')", blockingThread);
  }

  /** 所有在等行锁的事务数（排在闸门后面、又被前一个排队的挡住的也算） */
  public static long waitingAny(Environment env) throws SQLException {
    return count(env, "SELECT COUNT(DISTINCT REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits");
  }

  /** 旧数法（按 data_lock_waits 的阻塞线程号）。只给 {@code LockWaitsDbTest} 证明"锁被搬过"的场景真造出来了，别的地方不许用 */
  public static long waitingByBlockingThreadLegacy(Environment env, long blockingThread) throws SQLException {
    return count(env, "SELECT COUNT(DISTINCT REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits WHERE BLOCKING_THREAD_ID = ?",
        blockingThread);
  }

  private static long count(Environment env, String sql, long... args) throws SQLException {
    try (Connection c = connect(env); PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) ps.setLong(i + 1, args[i]);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  /**
   * 等到"在等的事务 + 已经做完的任务"至少 n 个；20 秒没到位就失败，失败信息带 {@link #diagnose}。
   * @param what 失败信息里怎么称呼在等的事务（例如"等闸门的事务"）
   */
  public static void await(Environment env, long blockingThread, LongSupplierEx waiting, int n, List<? extends Future<?>> tasks, String what)
      throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (true) {
      long w = waiting.get();
      long done = tasks.stream().filter(Future::isDone).count();
      if (w + done >= n) return;
      if (System.nanoTime() > end) {
        throw new AssertionError("20 秒内没排上队：" + what + " " + w + " 个，做完的 " + done + " 个，要 " + n + " 个（闸门线程 " + blockingThread + "）\n"
            + diagnose(env, blockingThread));
      }
      Thread.sleep(20);
    }
  }

  /** 会抛 SQLException 的计数 */
  @FunctionalInterface
  public interface LongSupplierEx {
    long get() throws SQLException;
  }

  /**
   * 没排上队时把"卡在哪"打出来：在等的行锁、锁等待、闸门线程名下的锁、在等的元数据锁、各连接在做什么，以及 JVM 里业务线程的调用栈
   * （等数据库回包 / 等连接池 / 别处）。读不到的项写原因，不影响断言本身。
   */
  public static String diagnose(Environment env, long gateThread) {
    StringBuilder b = new StringBuilder("—— 诊断 ——\n");
    dump(env, b, "在等的行锁（data_locks WAITING）",
        "SELECT THREAD_ID, ENGINE_TRANSACTION_ID, OBJECT_NAME, INDEX_NAME, LOCK_MODE, LOCK_DATA FROM performance_schema.data_locks WHERE LOCK_STATUS = 'WAITING'");
    dump(env, b, "锁等待（data_lock_waits）", "SELECT REQUESTING_THREAD_ID, BLOCKING_THREAD_ID, REQUESTING_ENGINE_TRANSACTION_ID, BLOCKING_ENGINE_TRANSACTION_ID"
        + " FROM performance_schema.data_lock_waits");
    dump(env, b, "闸门线程名下的锁", "SELECT ENGINE_TRANSACTION_ID, OBJECT_NAME, INDEX_NAME, LOCK_TYPE, LOCK_MODE, LOCK_STATUS, LOCK_DATA"
        + " FROM performance_schema.data_locks WHERE THREAD_ID = " + gateThread);
    dump(env, b, "在等的元数据锁（metadata_locks PENDING）",
        "SELECT OWNER_THREAD_ID, OBJECT_TYPE, OBJECT_SCHEMA, OBJECT_NAME, LOCK_TYPE FROM performance_schema.metadata_locks WHERE LOCK_STATUS = 'PENDING'");
    dump(env, b, "各连接在做什么（threads，有语句或在等的）",
        "SELECT THREAD_ID, PROCESSLIST_ID, PROCESSLIST_USER, PROCESSLIST_COMMAND, PROCESSLIST_TIME, PROCESSLIST_STATE, LEFT(PROCESSLIST_INFO, 160)"
            + " FROM performance_schema.threads WHERE TYPE = 'FOREGROUND' AND (PROCESSLIST_INFO IS NOT NULL OR PROCESSLIST_STATE IS NOT NULL)");
    dump(env, b, "数据库连接数（库的上限、现在、开机以来峰值、因上限被拒次数）",
        "SELECT VARIABLE_NAME, VARIABLE_VALUE FROM performance_schema.global_variables WHERE VARIABLE_NAME = 'max_connections'"
            + " UNION ALL SELECT VARIABLE_NAME, VARIABLE_VALUE FROM performance_schema.global_status"
            + " WHERE VARIABLE_NAME IN ('Threads_connected', 'Max_used_connections', 'Connection_errors_max_connections')");
    dump(env, b, "各账号连接数（按在做什么分）",
        "SELECT PROCESSLIST_USER, PROCESSLIST_COMMAND, COUNT(*) FROM performance_schema.threads WHERE TYPE = 'FOREGROUND'"
            + " GROUP BY PROCESSLIST_USER, PROCESSLIST_COMMAND ORDER BY 1, 2");
    dump(env, b, "各账号空闲连接（Sleep）数 / 连接总数（#190 审查 🟡2：空闲多、借的人还在等 = 池没去借空闲的，不是库不给）",
        "SELECT PROCESSLIST_USER, SUM(PROCESSLIST_COMMAND = 'Sleep'), COUNT(*) FROM performance_schema.threads WHERE TYPE = 'FOREGROUND'"
            + " GROUP BY PROCESSLIST_USER ORDER BY 1");
    hikari(b);
    b.append("[JVM 业务线程调用栈]\n");
    Thread.getAllStackTraces().forEach((t, st) -> {
      if (t == Thread.currentThread() || Arrays.stream(st).noneMatch(f -> f.getClassName().startsWith("app.crm."))) return;
      b.append("  ").append(t.getName()).append(' ').append(t.getState()).append('\n');
      // 栈顶 4 帧（卡在哪）+ 连接池和本项目的帧（谁调的）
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

  /**
   * 本 JVM 里每个连接池借出 / 空闲 / 总数 / 在等连接的线程数（application-test.yml 开了 register-mbeans）；
   * 用来区分"连接池满了"（借出 = 上限）和"库不给新连接"（借出 < 上限、总数也 < 上限，还有线程在等）。
   */
  private static void hikari(StringBuilder b) {
    b.append("[本 JVM 的连接池（借出 / 空闲 / 总数 / 在等的线程）]\n");
    try {
      javax.management.MBeanServer mbs = java.lang.management.ManagementFactory.getPlatformMBeanServer();
      var names = new java.util.TreeSet<>(mbs.queryNames(new javax.management.ObjectName("com.zaxxer.hikari:type=Pool (*"), null));
      int busy = 0;
      int sumActive = 0, sumIdle = 0, sumTotal = 0, sumWaiting = 0;
      for (javax.management.ObjectName n : names) {
        int active = (Integer) mbs.getAttribute(n, "ActiveConnections");
        int waiting = (Integer) mbs.getAttribute(n, "ThreadsAwaitingConnection");
        int total = (Integer) mbs.getAttribute(n, "TotalConnections");
        int idle = (Integer) mbs.getAttribute(n, "IdleConnections");
        sumActive += active;
        sumIdle += idle;
        sumTotal += total;
        sumWaiting += waiting;
        if (active == 0 && waiting == 0 && total == 0) continue;
        busy++;
        b.append("  ").append(n.getKeyProperty("type")).append(" | ").append(active).append(" / ").append(idle)
            .append(" / ").append(total).append(" / ").append(waiting).append('\n');
      }
      b.append("  （共 ").append(names.size()).append(" 个池，上面只列有连接或有人在等的 ").append(busy).append(" 个）\n");
      b.append("  所有池合计 | ").append(sumActive).append(" / ").append(sumIdle).append(" / ").append(sumTotal).append(" / ").append(sumWaiting)
          .append("（池总数和上面库里本账号连接数对得上 = 没有漏掉的池）\n");
    } catch (Exception e) {
      b.append("  读不到：").append(e).append('\n');
    }
  }

  private static void dump(Environment env, StringBuilder b, String title, String sql) {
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
}
