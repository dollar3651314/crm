package app.crm.rebate.internal;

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
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-lock-plan-rebate")
@ActiveProfiles("test")
class LockIndexPlanDbTest {
  @Autowired
  JdbcTemplate jdbc;

  @Test
  @DisplayName("锁 IB 待审的提佣单走 idx_fund_tx_customer_type_status")
  void pendingWithdrawals() {
    LockPlans.assertUses(jdbc, CommissionWithdrawalRepo.PENDING_SQL, "f", "idx_fund_tx_customer_type_status", 1L);
  }

  @Test
  @DisplayName("按方案锁生效中的方案版本走 uk_plan_version_no")
  void planVersions() {
    LockPlans.assertUses(jdbc, ReviewRepo.V_COLS_BY_PLAN + ReviewRepo.BY_PLAN + "?,?" + ReviewRepo.ACTIVE + ReviewRepo.LOCK, "v", "uk_plan_version_no", 1L, 2L);
  }

  @Test
  @DisplayName("按链锁链路额度版本（生效中的、全部的）都走 uk_chain_quota_version_no")
  void chainVersions() {
    LockPlans.assertUses(jdbc, ReviewRepo.C_COLS_BY_BOTTOM + ReviewRepo.BY_BOTTOM + "?,?" + ReviewRepo.ACTIVE + ReviewRepo.LOCK, "v", "uk_chain_quota_version_no", 1L, 2L);
    LockPlans.assertUses(jdbc, ReviewRepo.C_COLS_BY_BOTTOM + ReviewRepo.BY_BOTTOM + "?" + ")" + ReviewRepo.LOCK, "v", "uk_chain_quota_version_no", 1L);
  }
}
