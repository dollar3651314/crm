package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import app.crm.common.error.BizException;
import app.crm.common.ratelimit.FixedWindowLimiter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** AC-05-73：限流服务不可用时提交被拒、没有建单 / 冻结，并发给安全提醒邮箱一封告警。 */
@TestPropertySource(properties = {
    "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-withdrawal-b44-limiter",
    "crm.security-alert-emails=ops-b44@example.test"})
class WithdrawalLimiterDownTest extends WithdrawalPayoutContractSupport {
  @MockitoBean FixedWindowLimiter limiter;

  @BeforeEach
  void down() {
    when(limiter.hit(anyString(), anyLong(), any())).thenThrow(new FixedWindowLimiter.Unavailable(new RuntimeException("down")));
  }

  @Test
  @DisplayName("AC-05-73 限流服务故障：503 系统繁忙，不建单不冻结，发限流告警")
  void limiterDown() {
    long c = customer("100.00");
    assertThatThrownBy(() -> ops.submit(c, "TRC20", TRON_ADDRESS, m("10.00"), rid()))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(503);
          assertThat(e.code()).isEqualTo("LIMITER_UNAVAILABLE");
          assertThat(e.getMessage()).isEqualTo("系统繁忙，请稍后再试");
        });
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE type='WITHDRAW' AND customer_id=?", Integer.class, c)).isZero();
    assertThat(jdbc.queryForObject("SELECT frozen FROM wallet WHERE customer_id=? AND kind='MAIN'", java.math.BigDecimal.class, c))
        .isEqualByComparingTo("0.00");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind='LIMITER_DOWN' AND to_addr=?", Integer.class,
        "ops-b44@example.test")).isGreaterThanOrEqualTo(1);
  }
}
