package app.crm.approval.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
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
 * #183 审查 🟡4（V64）：{@link ApprovalRepo#lockForUpdate(String, String)} 只锁这一张审批单。以前没有 (type, ref_id) 索引、走 PRIMARY 全索引扫描，
 * 按 (WITHDRAW, 某出金单) 加锁会锁到单号更小的别的审批单（审查实测另一事务 FOR UPDATE NOWAIT 被挡 3572），不同客户的审批互相排队。
 * 造的审批单用例结束用迁移账号删掉。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-approval-ref-lock")
@ActiveProfiles("test")
class ApprovalRefLockScopeDbTest {
  @Autowired
  ApprovalRepo repo;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  Environment env;
  @Autowired
  PlatformTransactionManager txm;

  Connection migrate() throws SQLException {
    return DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
        env.getProperty("spring.flyway.password", ""));
  }

  /** 造一张待领取的审批单，返回 id */
  long approval(String type, String ref) {
    String no = "APR-T-" + (System.nanoTime() % 1_000_000_000_000L);
    jdbc.update("INSERT INTO approval (approval_no, type, ref_id, summary, initiator_type, initiator_id, initiator_name, status, deadline_at_utc, created_at)"
        + " VALUES (?, ?, ?, '锁范围', 'SYSTEM', NULL, '系统', 'PENDING', NOW(3) + INTERVAL 1 DAY, NOW(3))", no, type, ref);
    return jdbc.queryForObject("SELECT id FROM approval WHERE approval_no = ?", Long.class, no);
  }

  /** 另一条连接上不等锁地锁一张审批单：锁得到 true，被别人锁着 false */
  boolean lockable(Connection c, long id) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement("SELECT id FROM approval WHERE id = ? FOR UPDATE NOWAIT")) {
      ps.setLong(1, id);
      ps.executeQuery().close();
      return true;
    } catch (SQLException e) {
      if (e.getErrorCode() == 3572) return false; // ER_LOCK_NOWAIT
      throw e;
    } finally {
      c.rollback();
    }
  }

  void cleanup(long... ids) throws SQLException {
    try (Connection c = migrate(); PreparedStatement ps = c.prepareStatement("DELETE FROM approval WHERE id = ?")) {
      for (long id : ids) {
        ps.setLong(1, id);
        ps.executeUpdate();
      }
    }
  }

  @Test
  @DisplayName("V64 后按 (类型, 关联对象) 加锁：只锁这一张；单号更小的别的类型审批单、同类型别的关联对象都锁得到")
  void locksOnlyThatApproval() throws Exception {
    String tag = String.valueOf(System.nanoTime());
    long otherType = approval("TEST", "r-" + tag + "-a");
    long sameTypeOtherRef = approval("WITHDRAW", "r-" + tag + "-b");
    long target = approval("WITHDRAW", "r-" + tag + "-c");
    try (Connection probe = migrate()) {
      probe.setAutoCommit(false);
      new TransactionTemplate(txm).executeWithoutResult(s -> {
        assertThat(repo.lockForUpdate("WITHDRAW", "r-" + tag + "-c").id()).isEqualTo(target);
        try {
          assertThat(lockable(probe, target)).as("这一张锁住了").isFalse();
          assertThat(lockable(probe, otherType)).as("单号更小的别的类型审批单不锁").isTrue();
          assertThat(lockable(probe, sameTypeOtherRef)).as("同类型别的关联对象不锁").isTrue();
        } catch (SQLException e) {
          throw new IllegalStateException(e);
        }
      });
    } finally {
      cleanup(otherType, sameTypeOtherRef, target);
    }
  }

  @Test
  @DisplayName("V64：ApprovalRepo 里按 (类型, 关联对象) 加锁的那一句 EXPLAIN 走 idx_approval_type_ref（type=ref），不走 PRIMARY")
  void usesIndex() throws Exception {
    // 指定索引写在语句里：小表上不指定优化器会为了 ORDER BY id 选 PRIMARY，只看 EXPLAIN 抓不到"去掉 FORCE INDEX"
    assertThat(ApprovalRepo.LOCK_BY_REF_SQL).contains("FORCE INDEX (idx_approval_type_ref)");
    String tag = String.valueOf(System.nanoTime());
    long[] ids = new long[40];
    for (int i = 0; i < ids.length; i++) ids[i] = approval(i % 2 == 0 ? "TEST" : "WITHDRAW", "e-" + tag + "-" + i);
    try {
      jdbc.execute("ANALYZE TABLE approval");
      List<Map<String, Object>> plan = jdbc.queryForList("EXPLAIN " + ApprovalRepo.LOCK_BY_REF_SQL, "WITHDRAW", "e-" + tag + "-1");
      assertThat(plan).hasSize(1);
      assertThat(plan.get(0).get("key")).isEqualTo("idx_approval_type_ref");
      assertThat(plan.get(0).get("type")).isEqualTo("ref");
    } finally {
      cleanup(ids);
    }
  }
}
