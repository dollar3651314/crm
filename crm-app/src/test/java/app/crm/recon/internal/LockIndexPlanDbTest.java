package app.crm.recon.internal;

import app.crm.recon.api.ReconDiffs;
import app.crm.testsupport.LockPlans;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * crm-lock-index-check#1：这个包里按非唯一列加锁读、表上又有两个以上能用的二级索引的语句都钉死了索引（同 #223），
 * 这里逐句 EXPLAIN 核对钉的索引在真库上生效（{@link LockPlans}）。孤儿导入那一条另有两会话用例（自己造两行差异、用完删掉）。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-lock-plan-recon")
@ActiveProfiles("test")
class LockIndexPlanDbTest {
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  DataSource dataSource;

  @Test
  @DisplayName("按客户、类型、单号锁没处理完的差异走 idx_recon_diff_customer")
  void openDiffLocked() {
    LockPlans.assertUses(jdbc, ReconDiffRepo.OPEN_DIFF_LOCKED_SQL, "d", "idx_recon_diff_customer", 1L, "X", "R", "DONE");
  }

  @Test
  @DisplayName("导入加限制 / 撤限制前数孤儿差异的两句都走 idx_recon_diff_customer")
  void openOrphans() {
    LockPlans.assertUses(jdbc, RestoreOrphanService.OPEN_ORPHAN_SQL, "d", "idx_recon_diff_customer", 1L, "X", "DONE");
    LockPlans.assertUses(jdbc, RestoreOrphanService.OPEN_ORPHANS_SQL, "d", "idx_recon_diff_customer", 1L, "X", "Y", "Z", "DONE");
  }

  @Test
  @DisplayName("crm-a-batch#3#3（#291 审查 🟡1）：孤儿导入事务里的两条 UPDATE 按唯一键找行——EXPLAIN 走 uk_recon_diff；两会话：导入那一半没提交时，"
      + "另一个会话改一条无关的差异行不等锁（以前走不上索引，整张表的行都被锁住，等锁超时 1205）")
  void orphanImportUpdatesLockOneRow() throws Exception {
    LocalDate day = LocalDate.of(2026, 12, 30);
    String tag = UUID.randomUUID().toString().substring(0, 8);
    String ref = "W-A33-" + tag;
    String other = "W-A33-OTHER-" + tag;
    Object[] keys = {day, ReconDiffs.PARTY_TOPUP, ReconDiffs.RESTORE_ORPHAN_PAYOUT, ref};
    for (Map<String, Object> row : jdbc.queryForList("EXPLAIN " + RestoreOrphanService.RECORDED_BY_SQL, 1L, day, ReconDiffs.PARTY_TOPUP,
        ReconDiffs.RESTORE_ORPHAN_PAYOUT, ref)) {
      assertThat(row.get("key")).as("记下第一次记差异的人：%s", row).isEqualTo("uk_recon_diff");
    }
    for (Map<String, Object> row : jdbc.queryForList("EXPLAIN " + RestoreOrphanService.PARTY_STATUS_SQL, "closed", 1L, "closed", day,
        ReconDiffs.PARTY_TOPUP, ReconDiffs.RESTORE_ORPHAN_PAYOUT, ref, ReconDiffs.DONE)) {
      assertThat(row.get("key")).as("写 TopUP 状态：%s", row).isEqualTo("uk_recon_diff");
    }
    String ins = "INSERT INTO recon_diff (server_day, party, diff_type, ref_no, status, found_at_utc, last_seen_at_utc)"
        + " VALUES (?, ?, ?, ?, 'OPEN', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))";
    jdbc.update(ins, keys);
    // 无关的差异：别的服务器日、别的类型（夜间对账、财务处理会改的那种）
    jdbc.update(ins, day.minusDays(3), ReconDiffs.PARTY_TOPUP, "TOPUP_MISSING", other);
    long otherId = jdbc.queryForObject("SELECT id FROM recon_diff WHERE ref_no = ?", Long.class, other);
    try (Connection a = dataSource.getConnection(); Connection b = dataSource.getConnection()) {
      a.setAutoCommit(false);
      try (PreparedStatement ps = a.prepareStatement(RestoreOrphanService.PARTY_STATUS_SQL)) {
        Object[] v = {"closed", 1L, "closed", day, ReconDiffs.PARTY_TOPUP, ReconDiffs.RESTORE_ORPHAN_PAYOUT, ref, ReconDiffs.DONE};
        for (int i = 0; i < v.length; i++) ps.setObject(i + 1, v[i]);
        assertThat(ps.executeUpdate()).isEqualTo(1);
      }
      try (PreparedStatement ps = a.prepareStatement(RestoreOrphanService.RECORDED_BY_SQL)) {
        Object[] v = {1L, day, ReconDiffs.PARTY_TOPUP, ReconDiffs.RESTORE_ORPHAN_PAYOUT, ref};
        for (int i = 0; i < v.length; i++) ps.setObject(i + 1, v[i]);
        assertThat(ps.executeUpdate()).isEqualTo(1);
      }
      // 另一个会话：等锁最多 1 秒；改无关的那一行要马上成功
      try (var st = b.createStatement()) {
        st.execute("SET SESSION innodb_lock_wait_timeout = 1");
      }
      try (PreparedStatement ps = b.prepareStatement("UPDATE recon_diff SET detail = 'crm-a-batch#3#3' WHERE id = ?")) {
        ps.setLong(1, otherId);
        assertThat(ps.executeUpdate()).as("导入事务没提交时改无关的差异行，不等锁").isEqualTo(1);
      }
      a.rollback();
    } finally {
      jdbc.update("DELETE FROM recon_diff WHERE ref_no IN (?, ?)", ref, other);
    }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM recon_diff WHERE ref_no IN (?, ?)", Integer.class, ref, other)).isZero();
  }
}
