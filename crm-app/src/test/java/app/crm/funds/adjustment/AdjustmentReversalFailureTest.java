package app.crm.funds.adjustment;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import app.crm.funds.withdraw.WithdrawalPayoutService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/** B4-6 Q-D6：调账提交后撤原因失败，不能把调账本身带红；监听器只记日志、保持挂起。 */
class AdjustmentReversalFailureTest {
  @Test
  @DisplayName("Q-D6 扣回调账已提交，撤 REVERSAL 抛错：监听器吞掉异常、保持挂起、不抛出")
  void qd6ClearFailureIsLoggedAndSuspended() {
    long customerId = 42L;
    AdjustmentRepo repo = mock(AdjustmentRepo.class);
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WithdrawalPayoutService payouts = mock(WithdrawalPayoutService.class);
    when(jdbc.queryForObject(anyString(), eq(Long.class), any(), any(), any())).thenReturn(0L);
    doThrow(new IllegalStateException("simulated clear failure")).when(payouts).clearReversalForCustomer(customerId);

    app.crm.customer.api.Customers customers = mock(app.crm.customer.api.Customers.class);
    AdjustmentReversalListener listener = new AdjustmentReversalListener(repo, jdbc, payouts, customers);
    assertThatCode(() -> listener.on(new AdjustmentCommitted(customerId))).doesNotThrowAnyException();
    verify(customers).lockForUpdate(customerId);
    verify(repo).lockWallet(customerId, app.crm.funds.api.Wallets.MAIN);
    verify(payouts).clearReversalForCustomer(customerId);
  }
}
