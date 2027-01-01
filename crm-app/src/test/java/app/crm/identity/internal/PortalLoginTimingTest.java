package app.crm.identity.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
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
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 门户登录的三种失败耗时一样（PR #23 联合审查 🟡3）：邮箱不存在、账号锁着、密码错，<b>每一种都正好算一次 BCrypt</b>。
 * 以前锁定分支直接返回、不算 BCrypt，比另外两种快约 70 毫秒，靠耗时就能看出"这个邮箱存在而且被锁了"。
 * <p>锁定期间的行为不变（Amos 2026-12-12 裁决 2"锁定照常计数" = 锁定机制照旧生效）：只记一行 LOCKED，不加失败次数、不顺延锁，回同一句 401。
 * <p>单元测试（不起 Spring、不连库）：编码器换成 spy，数 {@code matches} 调了几次。
 */
class PortalLoginTimingTest {
  static final String EMAIL = "timing@example.test";
  static final Instant T0 = Instant.parse("2026-12-09T08:00:00Z");
  static final LocalDateTime NOW = LocalDateTime.ofInstant(T0, ZoneOffset.UTC);

  Customers customers;
  LoginFailures failures;
  BCryptPasswordEncoder encoder;
  PortalAuthService service;

  @BeforeEach
  void setUp() {
    customers = mock(Customers.class);
    failures = mock(LoginFailures.class);
    FixedWindowLimiter limiter = mock(FixedWindowLimiter.class);
    when(limiter.hit(anyString(), anyLong(), any())).thenReturn(new FixedWindowLimiter.Result(true, 1, 0));
    service = new PortalAuthService(customers, mock(Wallets.class), mock(PromoCodes.class), mock(SalesRules.class), mock(EmailCodes.class),
        mock(PortalSessions.class), mock(TemplateMailer.class), limiter, failures, mock(JdbcTemplate.class), mock(PlatformTransactionManager.class),
        Clock.fixed(T0, ZoneOffset.UTC), new ExcludedCountries(""), mock(app.crm.common.param.SysParams.class), mock(app.crm.common.email.EmailOwners.class), "", mock(app.crm.ib.api.IbInvites.class), mock(app.crm.common.audit.Audit.class));
    // 低成本的真 BCrypt（spy 照常比对，只是多数一下次数）
    encoder = spy(new BCryptPasswordEncoder(4));
    service.encoderForTests(encoder);
  }

  Customers.Customer customer(LocalDateTime lockedUntil) {
    return new Customers.Customer(7L, "KH20261209000001", EMAIL, null, "TH", Customers.REGISTERED, null, null, false, 0, lockedUntil, NOW.minusDays(1));
  }

  void expectBadCredentials(String password) {
    assertThatThrownBy(() -> service.login(EMAIL, password, "198.51.100.7")).isInstanceOf(BizException.class)
        .extracting(e -> ((BizException) e).code()).isEqualTo("BAD_CREDENTIALS");
  }

  @Test
  @DisplayName("🟡3 邮箱不存在：算一次 BCrypt（和假哈希比），记 NO_ACCOUNT，回 401 BAD_CREDENTIALS")
  void 邮箱不存在算一次() {
    when(customers.byEmailLc(EMAIL)).thenReturn(null);
    expectBadCredentials("Whatever-1");
    verify(encoder, times(1)).matches(any(), any());
    verify(failures).record(null, EMAIL, "198.51.100.7", null, "NO_ACCOUNT", NOW);
  }

  @Test
  @DisplayName("🟡3 账号锁着：也算一次 BCrypt（以前直接返回、快 70 毫秒）；只记 LOCKED，不按密码错计数、不顺延锁；对的密码也一样 401")
  void 锁定也算一次() {
    Customers.Customer c = customer(NOW.plusMinutes(10));
    when(customers.byEmailLc(EMAIL)).thenReturn(c);
    when(customers.locked(eq(c), any())).thenReturn(true);
    expectBadCredentials("Whatever-1");
    verify(encoder, times(1)).matches(any(), any());
    verify(failures).record(7L, EMAIL, "198.51.100.7", null, "LOCKED", NOW);
    verify(failures, never()).record(any(), any(), any(), any(), eq("WRONG_PASSWORD"), any());
    verify(customers, never()).loginOk(anyLong(), any());
  }

  @Test
  @DisplayName("🟡3 密码错：算一次 BCrypt（和库里的哈希比），记 WRONG_PASSWORD")
  void 密码错算一次() {
    Customers.Customer c = customer(null);
    when(customers.byEmailLc(EMAIL)).thenReturn(c);
    when(customers.locked(eq(c), any())).thenReturn(false);
    expectBadCredentials("Whatever-1");
    verify(encoder, times(1)).matches(any(), any());
    verify(failures).record(7L, EMAIL, "198.51.100.7", null, "WRONG_PASSWORD", NOW);
  }

  @Test
  @DisplayName("🟡3 三种失败的 BCrypt 次数一样（各 1 次），回应一字不差")
  void 三种失败次数一样() {
    Customers.Customer locked = customer(NOW.plusMinutes(10));
    Customers.Customer open = customer(null);
    int[] calls = new int[3];
    String[] messages = new String[3];
    for (int i = 0; i < 3; i++) {
      setUp();
      if (i == 0) when(customers.byEmailLc(EMAIL)).thenReturn(null);
      if (i == 1) {
        when(customers.byEmailLc(EMAIL)).thenReturn(locked);
        when(customers.locked(eq(locked), any())).thenReturn(true);
      }
      if (i == 2) when(customers.byEmailLc(EMAIL)).thenReturn(open);
      try {
        service.login(EMAIL, "Whatever-1", "198.51.100.7");
      } catch (BizException e) {
        messages[i] = e.status() + " " + e.code() + " " + e.getMessage();
      }
      calls[i] = org.mockito.Mockito.mockingDetails(encoder).getInvocations().stream().filter(x -> x.getMethod().getName().equals("matches")).toList().size();
    }
    assertThat(calls).containsExactly(1, 1, 1);
    assertThat(messages[1]).isNotNull().isEqualTo(messages[0]).isEqualTo(messages[2]);
  }
}
