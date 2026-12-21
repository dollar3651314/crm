package app.crm.rebate.contract;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.springframework.core.env.Environment;

/**
 * 真并发用例的等待（B5-5，做法同 tradeacct.RowGate，不用固定 sleep）：轮询 {@code performance_schema.data_lock_waits}，
 * 等到"在等某张表上的锁的事务 + 已经做完的任务"至少 n 个。用迁移账号连（只有它能读 data_lock_waits，scripts/ci-db-accounts.sh）。
 */
public final class LockWaits {
  private LockWaits() {}

  static Connection connect(Environment env) throws Exception {
    return DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
        env.getProperty("spring.flyway.password", ""));
  }

  /** 现在有几个事务在等 table 上的行锁 */
  public static long waitingOn(Environment env, String table) throws Exception {
    try (Connection c = connect(env);
        PreparedStatement ps = c.prepareStatement("SELECT COUNT(DISTINCT w.REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits w"
            + " JOIN performance_schema.data_locks l ON l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID WHERE l.OBJECT_SCHEMA = DATABASE() AND l.OBJECT_NAME = ?")) {
      ps.setString(1, table);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  /** 等到"在等 table 上的锁的事务 + 做完的任务"至少 n 个；20 秒没到位就失败（没排上队就测不出锁） */
  public static void await(Environment env, String table, int n, List<? extends Future<?>> tasks) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (true) {
      long w = waitingOn(env, table);
      long done = tasks.stream().filter(Future::isDone).count();
      if (w + done >= n) return;
      if (System.nanoTime() > end) throw new AssertionError("20 秒内没排上队：等 " + table + " 锁的事务 " + w + " 个，做完的 " + done + " 个，要 " + n + " 个");
      Thread.sleep(20);
    }
  }
}
