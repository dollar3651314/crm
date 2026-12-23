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
  /** WithdrawalRepo#lockOpenByCustomer 的 FROM / WHERE 原样（EXPLAIN 用；改了那边这里同步） */
  static final String OPEN_SQL = "SELECT f.id FROM fund_tx f FORCE INDEX (idx_fund_tx_customer_type_status) WHERE f.customer_id=? AND f.type='WITHDRAW' AND f.status IN ('PENDING','WAIT_PAYMENT') ORDER BY f.id FOR UPDATE OF f";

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
      // 这些单的客户没有钱包：留着的话，别的用例跑重发待付款（resendRound 扫全表）会锁不到钱包而失败（B-0 第一次 CI 实测）
      jdbc.update("DELETE FROM fund_tx WHERE customer_id IN (?,?)", c, other);
    }
  }

  @Test
  @DisplayName("V62：锁未完成出金单那句 EXPLAIN 走 idx_fund_tx_customer_type_status")
  void usesIndex() {
    List<Map<String, Object>> plan = jdbc.queryForList("EXPLAIN " + OPEN_SQL, 1L);
    assertThat(plan).singleElement().satisfies(r -> assertThat(r.get("key")).isEqualTo("idx_fund_tx_customer_type_status"));
  }
}
