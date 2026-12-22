package app.crm.portal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * 第 7 批 B7-7（R-05-02、AC-05-53）门户这一层：改邮箱后 24 小时内经 {@code POST /api/portal/withdrawals} 提交出金，
 * 回 409 {@code WITHDRAW_EMAIL_CHANGED}、带 {@code hours}（门户中英文案按它填小时数），不建单、不冻结、不写审计。
 * 边界（23:59:59 拦、24:00:00 放）、顺序、设置在 {@code WithdrawalSubmitChecksDbTest}。改邮箱功能本身本批不做（Q6 A），这里直接写 {@code email_changed_at}。
 */
class PortalWithdrawEmailHoldTest extends PortalTestSupport {
  private static final String ADDRESS = "Tvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv";

  @Test
  @DisplayName("AC-05-53 Budi 2 小时前改了邮箱：门户提交出金 409 WITHDRAW_EMAIL_CHANGED「改邮箱后 24 小时内不能出金」、hours=24；不建单、不冻结、不写审计")
  void portalSubmitBlockedWithinHold() throws Exception {
    String email = uniqueEmail("budi-b77-");
    long c = seedVerifiedCustomer(email, PASSWORD, "ID", LocalDateTime.ofInstant(T0.minus(Duration.ofDays(30)), ZoneOffset.UTC));
    jdbc.update("UPDATE wallet SET balance = balance + 1000.00 WHERE customer_id = ? AND kind = 'MAIN'", c);
    jdbc.update("UPDATE customer SET email_changed_at = ? WHERE id = ?", LocalDateTime.ofInstant(T0.minus(Duration.ofHours(2)), ZoneOffset.UTC), c);
    Cookie session = postJson("/api/portal/auth/login", Map.of("email", email, "password", PASSWORD)).andExpect(status().isOk())
        .andReturn().getResponse().getCookie("crm_portal");
    assertThat(session).isNotNull();
    postJson("/api/portal/auth/code", Map.of("email", email, "purpose", "withdraw"), session).andExpect(status().isOk());
    String code = codeSentTo(email);

    long rows = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE type = 'WITHDRAW' AND customer_id = ?", Long.class, c);
    long audits = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'CUSTOMER' AND actor_id = ?", Long.class, c);
    JsonNode b = body(postJson("/api/portal/withdrawals",
        Map.of("chain", "TRC20", "address", ADDRESS, "amount", "100.00", "code", code, "requestId", "b77-email-hold"), session)
        .andExpect(status().isConflict()));
    assertThat(b.path("code").asString()).isEqualTo("WITHDRAW_EMAIL_CHANGED");
    assertThat(b.path("message").asString()).isEqualTo("改邮箱后 24 小时内不能出金");
    assertThat(b.path("hours").asInt()).isEqualTo(24);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE type = 'WITHDRAW' AND customer_id = ?", Long.class, c)).as("不建单").isEqualTo(rows);
    assertThat(jdbc.queryForObject("SELECT frozen FROM wallet WHERE customer_id = ? AND kind = 'MAIN'", BigDecimal.class, c)).as("不冻结")
        .isEqualByComparingTo("0.00");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'CUSTOMER' AND actor_id = ?", Long.class, c)).as("不写审计")
        .isEqualTo(audits);
  }
}
