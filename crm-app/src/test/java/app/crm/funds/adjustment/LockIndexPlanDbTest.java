package app.crm.funds.adjustment;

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
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-lock-plan-adjustment")
@ActiveProfiles("test")
class LockIndexPlanDbTest {
  @Autowired
  JdbcTemplate jdbc;

  @Test
  @DisplayName("扣回监听器数没扣回完的冲正差异走 idx_recon_diff_customer")
  void openReversal() {
    LockPlans.assertUses(jdbc, AdjustmentReversalListener.OPEN_REVERSAL_SQL, "d", "idx_recon_diff_customer", 1L, "X", "DONE");
  }
}
