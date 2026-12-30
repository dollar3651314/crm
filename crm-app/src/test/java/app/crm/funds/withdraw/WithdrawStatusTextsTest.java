package app.crm.funds.withdraw;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** crm-regression-fix-a#1 🟡14：门户出金页的状态文字和资金记录同一个说法 */
class WithdrawStatusTextsTest {
  @Test
  @DisplayName("🟡14 出金页：驳回写\"已驳回\"、付款失败写\"付款失败，已退回钱包\"（以前分别是\"已拒绝\"\"已退回钱包\"）")
  void withdrawPageTexts() {
    assertThat(WithdrawStatusTexts.of("REJECTED")).isEqualTo("已驳回");
    assertThat(WithdrawStatusTexts.of("REFUNDED")).isEqualTo("付款失败，已退回钱包");
    assertThat(WithdrawStatusTexts.of("WITHDRAWN")).isEqualTo("已撤回");
    assertThat(WithdrawStatusTexts.of("PENDING_FIN_CONFIRM")).isEqualTo("付款处理中");
  }
}
