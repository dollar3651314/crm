package app.crm.portal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.common.ratelimit.FixedWindowLimiter;
import jakarta.servlet.http.Cookie;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * AC-01-64（crm-funds-list#1 补"看资金记录"那一半）：限流服务（Redis）故障时，访客发验证码被拒、提示"系统繁忙，请稍后再试"、没有验证码记录；
 * 已有客户登录、看资金记录照常。告警那一半（"限流服务故障"告警邮件）验证码这条路径还没有，对照表标 partial、进《待统一修复清单》。
 */
// @MockitoBean 另起一套 Spring 上下文：服务器命令令牌文件另用一个（同 RedisDownTest）
@TestPropertySource(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-portal-limiter-down")
class PortalLimiterDownRecordsTest extends PortalTestSupport {
  static app.crm.arch.LeftoverRowsGuard.Marks marks;

  /** 本类造的客户、资金单在类结束时删掉（arch/LeftoverRowsGuard） */
  @org.junit.jupiter.api.BeforeAll
  static void markRows() {
    marks = app.crm.arch.TestRows.mark();
  }

  @org.junit.jupiter.api.AfterAll
  static void deleteRows() {
    app.crm.arch.TestRows.deleteSince(marks);
  }

  @MockitoBean
  FixedWindowLimiter limiter;

  @BeforeEach
  void down() {
    when(limiter.hit(anyString(), anyLong(), any())).thenThrow(new FixedWindowLimiter.Unavailable(new RuntimeException("down")));
    when(limiter.once(anyString(), any())).thenThrow(new FixedWindowLimiter.Unavailable(new RuntimeException("down")));
  }

  @Test
  @DisplayName("AC-01-64 限流服务故障：访客发验证码 503 系统繁忙、没有验证码记录；已有客户登录、看资金记录照常")
  void limiterDown() throws Exception {
    String visitor = uniqueEmail("ac0164-visitor");
    String codes = "SELECT COUNT(*) FROM customer_email_code WHERE email_lc = ?";
    long before = jdbc.queryForObject(codes, Long.class, visitor);
    postJson("/api/portal/auth/code", Map.of("email", visitor, "purpose", "register", "country", "TH"))
        .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.message").value("系统繁忙，请稍后再试"));
    assertThat(jdbc.queryForObject(codes, Long.class, visitor)).as("被拒：没有验证码记录").isEqualTo(before);

    String email = uniqueEmail("ac0164-rina");
    LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    long rina = seedVerifiedCustomer(email, PASSWORD, "SG", now.minusDays(10));
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, created_at, updated_at) VALUES (?, 'DEPOSIT', 'RECEIVED', ?, 12.34, ?, ?)",
        "AC0164" + rina, rina, now.minusHours(1), now.minusHours(1));
    Cookie s = postJson("/api/portal/auth/login", Map.of("email", email, "password", PASSWORD)).andExpect(status().isOk())
        .andReturn().getResponse().getCookie("crm_portal");
    assertThat(s).as("登录照常（限流故障时登录不按 IP 限次，11.7）").isNotNull();
    getAs("/api/portal/auth/me", s).andExpect(status().isOk());
    getAs("/api/portal/fund-records", s).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
        .andExpect(jsonPath("$.items[0].amount").value("12.34"));
  }
}
