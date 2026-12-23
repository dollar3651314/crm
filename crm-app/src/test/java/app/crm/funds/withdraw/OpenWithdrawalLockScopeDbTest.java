package app.crm.funds.withdraw;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.customer.api.Customers;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * B-0（#177 方向 B，V62）：{@link WithdrawalRepo#lockOpenByCustomer} 只锁这位客户未完成（PENDING / WAIT_PAYMENT）的出金单，
 * 不再锁他的已退回出金单、划转单（以前走客户号索引全锁上，扣回监听器、导入加限制因此和改判、回调互等，#177 复审 E1～E5）。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-open-withdrawal-lock")
@ActiveProfiles("test")
class OpenWithdrawalLockScopeDbTest {
  @Autowired
  WithdrawalRepo repo;
  @Autowired
  Customers customers;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  Environment env;
  @Autowired
  PlatformTransactionManager txm;

  long customer() {
    String email = "b0-" + System.nanoTime() + "@example.test";
    return customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "B0 客户", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 23, 2, 0)));
  }

  long fundTx(long customerId, String type, String status) {
    String no = "B0" + System.nanoTime();
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, created_at, updated_at) VALUES (?,?,?,?,10.00,NOW(3),NOW(3))",
        no, type, status, customerId);
    return jdbc.queryForObject("SELECT id FROM fund_tx WHERE tx_no=?", Long.class, no);
  }

  Connection migrate() throws SQLException {
    return DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
        env.getProperty("spring.flyway.password", ""));
  }

  /** 另一条连接上不等锁地锁一行：锁得到返回 true，被别人锁着返回 false */
  boolean lockable(Connection c, long id) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement("SELECT id FROM fund_tx WHERE id=? FOR UPDATE NOWAIT")) {
      ps.setLong(1, id);
      ps.executeQuery().close();
      return true;
    } catch (SQLException e) {
      if (e.getErrorCode() == 3572) return false; // ER_LOCK_NOWAIT
      throw e;
    }
  }

  /** 只插资金单本身（不建钱包、不建审批）；用例结束删掉，不留给扫全表的定时任务 */
  @Test
  @DisplayName("V62 后锁未完成出金单：只锁这位客户 PENDING / WAIT_PAYMENT 的出金单；他的已退回出金单、划转单、入金单，别的客户的出金单都锁得到")
  void locksOnlyOpenWithdrawals() throws Exception {
    long c = customer();
    long other = customer();
    long pending = fundTx(c, "WITHDRAW", "PENDING");
    long waiting = fundTx(c, "WITHDRAW", "WAIT_PAYMENT");
    long refunded = fundTx(c, "WITHDRAW", "REFUNDED");
    long done = fundTx(c, "WITHDRAW", "DONE");
    long transfer = fundTx(c, "WALLET_TO_MT5", "FAILED");
    long deposit = fundTx(c, "DEPOSIT", "DONE");
    long otherPending = fundTx(other, "WITHDRAW", "PENDING");

    CountDownLatch locked = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<List<Long>> holder = pool.submit(() -> new TransactionTemplate(txm).execute(s -> {
        List<Long> ids = repo.lockOpenByCustomer(c).stream().map(WithdrawalRepo.Row::id).toList();
        locked.countDown();
        try {
          release.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return ids;
      }));
      assertThat(locked.await(30, TimeUnit.SECONDS)).isTrue();
      try (Connection probe = migrate()) {
        probe.setAutoCommit(false);
        for (Map.Entry<String, Long> e : Map.of("已退回出金单", refunded, "已完成出金单", done, "划转单", transfer, "入金单", deposit, "别的客户的出金单", otherPending)
            .entrySet()) {
          assertThat(lockable(probe, e.getValue())).as(e.getKey() + " 不该被锁").isTrue();
        }
        assertThat(lockable(probe, pending)).as("待审出金单被锁着（证明确实在锁）").isFalse();
        assertThat(lockable(probe, waiting)).as("待付款出金单被锁着").isFalse();
        probe.rollback();
      }
      release.countDown();
      assertThat(holder.get(30, TimeUnit.SECONDS)).containsExactly(pending, waiting);
    } finally {
      release.countDown();
      pool.shutdownNow();
      cleanup(c, other);
    }
  }

  /**
   * 删掉这次造的资金单和客户（#181 审查 🟡3）：资金单的客户没有钱包，留着的话别的用例跑重发待付款（resendRound 扫全表）会锁不到钱包而失败
   *（B-0 第一次 CI 实测）；客户注册时写的子表（外键指向客户）先删
   */
  void cleanup(long... ids) {
    // 用迁移账号删：运行账号对客户子表没有 DELETE 权限（customer_note 等，最小权限）
    try (Connection c = migrate()) {
      List<String[]> fks = new java.util.ArrayList<>();
      try (var rs = c.createStatement().executeQuery("SELECT TABLE_NAME, COLUMN_NAME FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA=DATABASE()"
          + " AND REFERENCED_TABLE_NAME='customer' AND TABLE_NAME<>'customer'")) {
        while (rs.next()) fks.add(new String[] {rs.getString(1), rs.getString(2)});
      }
      for (long id : ids) {
        exec(c, "DELETE FROM fund_tx WHERE customer_id=?", id);
        for (String[] fk : fks) exec(c, "DELETE FROM " + fk[0] + " WHERE " + fk[1] + "=?", id);
        exec(c, "DELETE FROM customer WHERE id=?", id);
      }
    } catch (SQLException e) {
      throw new IllegalStateException("清理造数失败", e);
    }
  }

  static void exec(Connection c, String sql, long id) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      ps.setLong(1, id);
      ps.executeUpdate();
    }
  }


  @Test
  @DisplayName("V62：WithdrawalRepo 里锁未完成出金单的那一句（不是测试里抄的）EXPLAIN 走 idx_fund_tx_customer_type_status，按范围扫（type=range）")
  void usesIndex() {
    // 指定索引写在语句里（#181 审查 🟡2：行多时优化器自己也可能选它，只看 EXPLAIN 抓不到"去掉 FORCE INDEX"；小表上不指定会选客户号索引）
    assertThat(WithdrawalRepo.LOCK_OPEN_SQL).contains("FORCE INDEX (idx_fund_tx_customer_type_status)");
    // 造够行（#181 审查 🟡2：两行的小表就算指定索引也是 type=index 全索引扫描，看不出走没走范围）
    long c = customer();
    long other = customer();
    try {
      for (int i = 0; i < 40; i++) {
        fundTx(c, "WITHDRAW", i % 2 == 0 ? "REFUNDED" : "DONE");
        fundTx(c, "DEPOSIT", "DONE");
        fundTx(other, "WITHDRAW", "PENDING");
      }
      fundTx(c, "WITHDRAW", "PENDING");
      jdbc.execute("ANALYZE TABLE fund_tx");
      List<Map<String, Object>> plan = jdbc.queryForList("EXPLAIN " + WithdrawalRepo.LOCK_OPEN_SQL, c);
      assertThat(plan).singleElement().satisfies(r -> {
        assertThat(r.get("key")).isEqualTo("idx_fund_tx_customer_type_status");
        assertThat(r.get("type")).isEqualTo("range");
      });
    } finally {
      cleanup(c, other);
    }
  }
}
