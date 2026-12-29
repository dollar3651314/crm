package app.crm.approval.internal;

import app.crm.testsupport.LockPlans;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * crm-lock-index-check#1：这个包里按非唯一列加锁读、表上又有两个以上能用的二级索引的语句都钉死了索引（同 #223），
 * 这里逐句 EXPLAIN 核对钉的索引在真库上生效（{@link LockPlans}）。只 EXPLAIN，不写数据。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-lock-plan-approval")
@ActiveProfiles("test")
class LockIndexPlanDbTest {
  @Autowired
  JdbcTemplate jdbc;

  @Test
  @DisplayName("按领取人锁审核中的单走 idx_approval_claimed")
  void claimedBy() {
    LockPlans.assertUses(jdbc, ApprovalRepo.CLAIMED_BY_SQL + "?,?" + ApprovalRepo.CLAIMED_BY_END, "a", "idx_approval_claimed", 1L, 2L);
  }

  @Test
  @DisplayName("锁还挂着的原因走 idx_approval_suspend")
  void activeSuspends() {
    LockPlans.assertUses(jdbc, ApprovalRepo.ACTIVE_SUSPENDS_SQL, "s", "idx_approval_suspend", 1L);
  }
}
