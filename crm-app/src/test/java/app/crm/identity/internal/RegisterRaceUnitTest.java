package app.crm.identity.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import app.crm.common.error.BizException;
import app.crm.common.guard.ExcludedCountries;
import app.crm.common.ratelimit.FixedWindowLimiter;
import app.crm.customer.api.Customers;
import app.crm.funds.api.Wallets;
import app.crm.ib.api.PromoCodes;
import app.crm.identity.api.PortalAuth;
import app.crm.notify.api.TemplateMailer;
import app.crm.sales.api.SalesRules;
import java.time.Clock;
import java.time.LocalDateTime;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * AC-01-58 的分支（不起 Spring，真并发和"先到的还在建客户"在 PortalAuthB1Test）：验码失败时邮箱<b>已经</b>注册了，
 * 不管码是怎么失败的（不对、过期），也不管最近有没有被用掉，都回 409 EMAIL_TAKEN、不等；没注册又没被用掉，原样回 CODE_INVALID。
 */
class RegisterRaceUnitTest {
  final Customers customers = mock(Customers.class);
  final EmailCodes codes = mock(EmailCodes.class);
  final PortalAuthService svc = new PortalAuthService(customers, mock(Wallets.class), mock(PromoCodes.class), mock(SalesRules.class), codes,
      mock(PortalSessions.class), mock(TemplateMailer.class), mock(FixedWindowLimiter.class), mock(LoginFailures.class), mock(JdbcTemplate.class),
      mock(PlatformTransactionManager.class), Clock.systemUTC(), mock(ExcludedCountries.class), mock(app.crm.common.param.SysParams.class), mock(app.crm.common.email.EmailOwners.class), "", mock(app.crm.ib.api.IbInvites.class), mock(app.crm.common.audit.Audit.class));
  static final Customers.Customer TAKEN = new Customers.Customer(9, "C0000000000Z", "a@b.test", null, "TH", "REGISTERED", null, null, false, 0, null,
      LocalDateTime.parse("2026-01-01T00:00:00"));

  PortalAuth.Registration reg() {
    return new PortalAuth.Registration("a@b.test", "000000", "Portal-pass-9", "TH", null, null, null, null, null);
  }

  @Test
  @DisplayName("码不对（WRONG）、码过期（EXPIRED），验码时别的请求刚把邮箱注册了、最近也没有被验对用掉的码：回 409 EMAIL_TAKEN")
  void 已注册就回409() {
    for (String reason : new String[] {EmailCodes.WRONG, EmailCodes.EXPIRED}) {
      when(customers.byEmailLc("a@b.test")).thenReturn(null, TAKEN);
      doThrow(EmailCodes.invalid(reason)).when(codes).verify(eq("a@b.test"), eq(EmailCodes.REGISTER), anyString(), anyString());
      when(codes.consumedRecently(anyString(), anyString(), any())).thenReturn(false);
      long t = System.nanoTime();
      assertThatThrownBy(() -> svc.register(reg(), "198.51.100.7")).isInstanceOfSatisfying(BizException.class, e -> {
        assertThat(e.status()).as(reason).isEqualTo(409);
        assertThat(e.code()).isEqualTo("EMAIL_TAKEN");
      });
      assertThat(System.nanoTime() - t).as("不等").isLessThan(1_000_000_000L);
    }
  }

  @Test
  @DisplayName("没注册、码也不是刚被用掉的：原样回 400 CODE_INVALID（reason 不变）")
  void 没注册原样回() {
    when(customers.byEmailLc("a@b.test")).thenReturn(null);
    doThrow(EmailCodes.invalid(EmailCodes.WRONG)).when(codes).verify(eq("a@b.test"), eq(EmailCodes.REGISTER), anyString(), anyString());
    when(codes.consumedRecently(anyString(), anyString(), any())).thenReturn(false);
    assertThatThrownBy(() -> svc.register(reg(), "198.51.100.7")).isInstanceOfSatisfying(BizException.class, e -> {
      assertThat(e.code()).isEqualTo("CODE_INVALID");
      assertThat(e.extra()).containsEntry("reason", EmailCodes.WRONG);
    });
  }
}
