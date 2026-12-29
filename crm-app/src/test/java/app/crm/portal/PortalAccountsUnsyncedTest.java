package app.crm.portal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 门户"我的交易账号"（crm-mt5-sync-guard#1）：账号同步时 MT5 里找不到的账号（mt_account.missing_since 有值），
 * {@code GET /api/portal/accounts} 的余额、信用回 null、{@code unsynced=true}，页面显示"未同步 / 取不到"，不把旧快照当真；正常的照常回余额。
 */
class PortalAccountsUnsyncedTest extends PortalTestSupport {
  static app.crm.arch.LeftoverRowsGuard.Marks marks;

  /** 本类造的客户在类结束时删掉（arch/LeftoverRowsGuard）；mt_account 行在用例里删 */
  @org.junit.jupiter.api.BeforeAll
  static void markRows() {
    marks = app.crm.arch.TestRows.mark();
  }

  @org.junit.jupiter.api.AfterAll
  static void deleteRows() {
    app.crm.arch.TestRows.deleteSince(marks);
  }

  @Test
  @DisplayName("crm-mt5-sync-guard#1 门户账号列表：MT5 里找不到的账号余额、信用回 null、unsynced=true（不回旧值、不回 missing_since 以外的内部字段）；正常账号照常回余额、unsynced=false")
  void unsyncedAccountHidesStaleBalance() throws Exception {
    String email = uniqueEmail("unsynced");
    long cust = seedVerifiedCustomer(email, PASSWORD, "TH", java.time.LocalDateTime.parse("2026-12-01T00:00:00"));
    long gone = 978_000_000L + (cust % 100_000);
    long ok = gone + 500_000;
    try {
      jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at, missing_since)"
          + " VALUES (?, ?, 'real\\\\standard', 100, 321.00, 5.00, 'ACTIVE', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", gone, cust);
      jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at)"
          + " VALUES (?, ?, 'real\\\\standard', 100, 654.00, 0.00, 'ACTIVE', UTC_TIMESTAMP(3))", ok, cust);
      Cookie s = postJson("/api/portal/auth/login", Map.of("email", email, "password", PASSWORD)).andExpect(status().isOk())
          .andReturn().getResponse().getCookie("crm_portal");
      JsonNode accs = body(getAs("/api/portal/accounts", s).andExpect(status().isOk())).get("accounts");
      assertThat(accs.size()).isEqualTo(2);
      JsonNode g = accs.get(0);
      assertThat(g.get("login").asLong()).isEqualTo(gone);
      assertThat(g.get("balance").isNull()).as("不回旧余额").isTrue();
      assertThat(g.get("credit").isNull()).isTrue();
      assertThat(g.get("unsynced").asBoolean()).isTrue();
      assertThat(g.has("missingSince")).as("门户不回内部时刻").isFalse();
      assertThat(g.has("group")).as("门户不回 MT5 组").isFalse();
      JsonNode o = accs.get(1);
      assertThat(o.get("balance").decimalValue()).isEqualByComparingTo("654.00");
      assertThat(o.get("unsynced").asBoolean()).isFalse();
    } finally {
      jdbc.update("DELETE FROM mt_account WHERE login IN (?, ?)", gone, ok);
    }
  }
}
