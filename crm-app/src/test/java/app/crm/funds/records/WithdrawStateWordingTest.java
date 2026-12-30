package app.crm.funds.records;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * crm-regression-fix-a#1 🟡14：同一笔出金在门户资金记录和出金页是同一个说法。审批驳回 = "已驳回"，
 * 付款失败退回钱包 = "付款失败，已退回钱包"，"失败"只留给划转。
 */
class WithdrawStateWordingTest {
  @Test
  @DisplayName("🟡14 资金记录：驳回 → REJECTED、付款失败退回 → PAY_FAILED、撤回 → CANCELLED；划转失败仍是 FAILED")
  void fundRecordStates() {
    assertThat(FundRecordsService.withdrawState("REJECTED")).isEqualTo("REJECTED");
    assertThat(FundRecordsService.withdrawState("REFUNDED")).isEqualTo("PAY_FAILED");
    assertThat(FundRecordsService.withdrawState("WITHDRAWN")).isEqualTo("CANCELLED");
    assertThat(FundRecordsService.withdrawState("DONE")).isEqualTo("DONE");
    assertThat(FundRecordsService.withdrawState("PAYING")).isEqualTo("IN_PROGRESS");
    assertThat(FundRecordsService.transferState("FAILED")).isEqualTo("FAILED");
    assertThat(FundRecordsService.STATES).contains("REJECTED", "PAY_FAILED", "FAILED");
  }
}
