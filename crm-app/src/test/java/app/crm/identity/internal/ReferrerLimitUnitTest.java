package app.crm.identity.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import app.crm.common.error.BizException;
import app.crm.common.guard.ExcludedCountries;
import app.crm.common.ratelimit.FixedWindowLimiter;
import app.crm.customer.api.Customers;
import app.crm.funds.api.Wallets;
import app.crm.ib.api.PromoCodes;
import app.crm.notify.api.TemplateMailer;
import app.crm.sales.api.SalesRules;
import java.time.Clock;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/** G1 /referrer 的限次（B1 攻击面表"限流 429 / 503"）：限次在查库之前；Redis 不可用 503、超了 429，都不查推广记录。不起 Spring。 */
class ReferrerLimitUnitTest {
  final FixedWindowLimiter limiter = mock(FixedWindowLimiter.class);
  final PromoCodes promos = mock(PromoCodes.class);
  final PortalAuthService svc = new PortalAuthService(mock(Customers.class), mock(Wallets.class), promos, mock(SalesRules.class), mock(EmailCodes.class),
      mock(PortalSessions.class), mock(TemplateMailer.class), limiter, mock(LoginFailures.class), mock(JdbcTemplate.class),
      mock(PlatformTransactionManager.class), Clock.systemUTC(), mock(ExcludedCountries.class), mock(app.crm.common.param.SysParams.class), mock(app.crm.common.email.EmailOwners.class), "", mock(app.crm.ib.api.IbInvites.class), mock(app.crm.common.audit.Audit.class));

  @Test
  @DisplayName("Redis 不可用：503 LIMITER_UNAVAILABLE，不查推广记录")
  void redis挂了() {
    when(limiter.hit(anyString(), anyLong(), any())).thenThrow(new FixedWindowLimiter.Unavailable(new RuntimeException("down")));
    assertThatThrownBy(() -> svc.referrer("t".repeat(64), "198.51.100.7")).isInstanceOfSatisfying(BizException.class, e -> {
      assertThat(e.status()).isEqualTo(503);
      assertThat(e.code()).isEqualTo("LIMITER_UNAVAILABLE");
    });
    verify(promos, never()).fromToken(anyString());
  }

  @Test
  @DisplayName("超了：429 TOO_FREQUENT 带 retryAfter，不查推广记录；没带 Cookie 不计数、不查")
  void 超了() {
    when(limiter.hit(anyString(), anyLong(), any())).thenReturn(new FixedWindowLimiter.Result(false, 31, 42));
    assertThatThrownBy(() -> svc.referrer("t".repeat(64), "198.51.100.7")).isInstanceOfSatisfying(BizException.class, e -> {
      assertThat(e.status()).isEqualTo(429);
      assertThat(e.extra()).containsEntry("retryAfter", 42L);
    });
    verify(promos, never()).fromToken(anyString());
    assertThat(svc.referrer(null, "198.51.100.7")).isEqualTo(Optional.empty());
    assertThat(svc.referrer(" ", "198.51.100.7")).isEqualTo(Optional.empty());
  }
}
