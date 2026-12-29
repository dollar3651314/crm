package app.crm.funds.withdraw;

import app.crm.testsupport.LockPlans;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * crm-lock-index-check#1：这个包里按非唯一列加锁读、表上又有两个以上能用的二级索引的语句都钉死了索引（同 #223），
 * 这里逐句 EXPLAIN 核对钉的索引在真库上生效（{@link LockPlans}）。只 EXPLAIN，不写数据。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-lock-plan-withdraw")
@ActiveProfiles("test")
class LockIndexPlanDbTest {
  @Autowired
  JdbcTemplate jdbc;

  @Test
  @DisplayName("发出金前数没扣回完的冲正差异走 idx_recon_diff_customer（和扣回监听器同一个）")
  void openReversal() {
    LockPlans.assertUses(jdbc, WithdrawalPayoutService.OPEN_REVERSAL_SQL, "d", "idx_recon_diff_customer", 1L, "X", "DONE");
  }

  @Test
  @DisplayName("按客户锁挂起行：先按 idx_fund_tx_customer 找出金单，再按 idx_payout_suspend_active 锁挂起行（和 lockActive 同一个索引），连接顺序固定")
  void activeByCustomer() {
    String sql = WithdrawalSuspendRepo.ACTIVE_BY_CUSTOMER_SQL;
    LockPlans.assertUses(jdbc, sql, "s", "idx_payout_suspend_active", 1L, "RISK");
    LockPlans.assertUses(jdbc, sql, "f", "idx_fund_tx_customer", 1L, "RISK");
    var plan = jdbc.queryForList("EXPLAIN " + sql, 1L, "RISK");
    assertThat(plan.get(0).get("table")).as("先读出金单（STRAIGHT_JOIN）").isEqualTo("f");
  }
}
