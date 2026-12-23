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

  /** 闸门连接里要做的事（加锁、写行）；做完不提交，等 {@link #commit} */
  interface Work {
    void run(Connection c) throws SQLException;
  }

  /**
   * rule15-fix：另开连接按 work 加锁、写行（例如模拟入金冲正：锁客户行和钱包行、插对账差异和"冲正"挂起原因），不提交；
   * 等应用里的事务排上队后 {@link #commit} 提交并放开，看对方锁后读到的是不是提交后的新状态。
   */
  static WalletGate open(Environment env, Work work) throws SQLException {
    Connection c = connect(env);
    c.setAutoCommit(false);
    work.run(c);
    long tid;
    try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT PS_CURRENT_THREAD_ID()")) {
      rs.next();
      tid = rs.getLong(1);
    }
    return new WalletGate(env, c, tid);
  }

  /** 提交闸门连接里写的东西并放开（之后 close 什么都不做） */
  void commit() throws SQLException {
    try {
      conn.commit();
    } finally {
      conn.close();
    }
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
      if (System.nanoTime() > end) throw new AssertionError("20 秒内没排上队：等闸门的事务 " + w + " 个，做完的 " + done + " 个，要 " + n + " 个");
      Thread.sleep(20);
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
