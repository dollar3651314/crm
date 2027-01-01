package app.crm.portal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.arch.TestRows;
import jakarta.servlet.http.Cookie;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * crm-regression-fix-a#1 X09（回归实测：划转、调账金额填 20 位数字回 500 INTERNAL）门户这一层：动钱的写接口金额超过单笔上限
 * （9999999999.99，金额列 DECIMAL(18,2)）回 400 {@code AMOUNT_INVALID}、{@code reason = TOO_LARGE}、{@code max}；
 * 被拒后核：没建资金单、钱包没动、单号没跳（doc_seq 不变）、审计条数不变。正好等于上限的不按"太大"拒（走后面的余额规则）。
 * 后台调账在 {@code AdjustmentDbTest}，上限本身在 {@code AmountsTest}。
 */
@ExtendWith(TestRows.CleanupAfterClass.class)
class PortalAmountTooLargeTest extends PortalTestSupport {
  private static final String HUGE = "12345678901234567890";
  private static final String OVER = "10000000000.00";
  private static final String MAX = "9999999999.99";
  /** crm-accept-fix#1：验收复现的 "1e0"、"1e-2"、全角 "１"，加上 1E1、正号、千分位、.5、阿拉伯文数字 */
  private static final List<String> BAD_FORMAT = List.of("1e0", "1e-2", "\uFF11", "1E1", "+1", "1,000", ".5", "\u0661");

  int fundTx(long c) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ?", Integer.class, c);
  }

  String wallets(long c) {
    return String.join(";", jdbc.queryForList("SELECT CONCAT(kind, ':', balance, '/', frozen) FROM wallet WHERE customer_id = ? ORDER BY kind", String.class, c));
  }

  long docSeq() {
    return jdbc.queryForObject("SELECT COALESCE(SUM(last_seq), 0) FROM doc_seq", Long.class);
  }

  int audits() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Integer.class);
  }

  @Test
  @DisplayName("X09 门户划转两个方向、互转、提佣：金额 20 位数字 / 上限 + 0.01 → 400 AMOUNT_INVALID TOO_LARGE（带 max）；没建单、钱包不动、单号不跳、审计不变")
  void transfersTooLarge() throws Exception {
    String email = uniqueEmail("x09-portal");
    long c = seedVerifiedCustomer(email, PASSWORD, "TH", LocalDateTime.of(2026, 12, 1, 0, 0));
    jdbc.update("UPDATE customer SET status = 'ACTIVE' WHERE id = ?", c);
    jdbc.update("UPDATE wallet SET balance = balance + 100.00 WHERE customer_id = ? AND kind = 'MAIN'", c);
    jdbc.update("INSERT INTO ib_node (customer_id, level, status, became_ib_at_utc, created_at) VALUES (?, 1, 'ACTIVE', NOW(3), NOW(3))", c);
    long login = 7_100_000L + Math.floorMod(System.nanoTime(), 800_000L);
    for (long l : List.of(login, login + 1)) {
      jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, account_type_code, leverage, balance, credit, status, synced_at)"
          + " VALUES (?, ?, ?, 'STANDARD', 100, 0, 0, 'ACTIVE', UTC_TIMESTAMP(3))", l, c, "real\\standard");
    }
    Cookie s = postJson("/api/portal/auth/login", Map.of("email", email, "password", PASSWORD)).andExpect(status().isOk())
        .andReturn().getResponse().getCookie("crm_portal");

    int fundBefore = fundTx(c);
    String walletBefore = wallets(c);
    long seqBefore = docSeq();
    int auditBefore = audits();
    for (String amount : List.of(HUGE, OVER)) {
      postJson("/api/portal/transfers/wallet-to-mt5", Map.of("login", login, "amount", amount, "requestId", "x09-w2m-" + amount + c), s)
          .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("AMOUNT_INVALID"))
          .andExpect(jsonPath("$.reason").value("TOO_LARGE")).andExpect(jsonPath("$.max").value(MAX));
      assertThat(fundTx(c)).as("钱包→MT5 " + amount + "：没建单").isEqualTo(fundBefore);
      assertThat(wallets(c)).as("钱包→MT5：钱包不动").isEqualTo(walletBefore);
      assertThat(docSeq()).as("钱包→MT5：单号不跳").isEqualTo(seqBefore);
      assertThat(audits()).as("钱包→MT5：审计不变").isEqualTo(auditBefore);

      postJson("/api/portal/transfers/mt5-to-wallet", Map.of("login", login, "amount", amount, "requestId", "x09-m2w-" + amount + c), s)
          .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("AMOUNT_INVALID")).andExpect(jsonPath("$.reason").value("TOO_LARGE"));
      assertThat(fundTx(c)).as("MT5→钱包：没建单").isEqualTo(fundBefore);
      assertThat(wallets(c)).as("MT5→钱包：钱包不动").isEqualTo(walletBefore);
      assertThat(docSeq()).as("MT5→钱包：单号不跳").isEqualTo(seqBefore);
      assertThat(audits()).as("MT5→钱包：审计不变").isEqualTo(auditBefore);

      postJson("/api/portal/transfers/account-to-account",
          Map.of("fromLogin", login, "toLogin", login + 1, "amount", amount, "requestId", "x09-a2a-" + amount + c), s)
          .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("AMOUNT_INVALID")).andExpect(jsonPath("$.reason").value("TOO_LARGE"));
      assertThat(fundTx(c)).as("互转：没建单").isEqualTo(fundBefore);
      assertThat(wallets(c)).as("互转：钱包不动").isEqualTo(walletBefore);
      assertThat(docSeq()).as("互转：单号不跳").isEqualTo(seqBefore);
      assertThat(audits()).as("互转：审计不变").isEqualTo(auditBefore);

      postJson("/api/portal/ib/withdrawals", Map.of("amount", amount, "requestId", "x09-cwd-" + amount + c), s)
          .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("AMOUNT_INVALID")).andExpect(jsonPath("$.reason").value("TOO_LARGE"));
      assertThat(fundTx(c)).as("提佣：没建单").isEqualTo(fundBefore);
      assertThat(wallets(c)).as("提佣：佣金钱包不动").isEqualTo(walletBefore);
      assertThat(docSeq()).as("提佣：单号不跳").isEqualTo(seqBefore);
      assertThat(audits()).as("提佣：审计不变").isEqualTo(auditBefore);
    }

    // crm-accept-fix#1（整体验收 🟡1）：写法不对的金额——科学计数、全角数字、正号、千分位、.5——四个入口都 400 AMOUNT_INVALID reason=FORMAT，同样什么都不动
    for (String amount : BAD_FORMAT) {
      for (String[] e : List.of(new String[] {"/api/portal/transfers/wallet-to-mt5", "钱包→MT5"}, new String[] {"/api/portal/transfers/mt5-to-wallet", "MT5→钱包"})) {
        postJson(e[0], Map.of("login", login, "amount", amount, "requestId", "fmt-" + e[1] + amount + c), s)
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("AMOUNT_INVALID")).andExpect(jsonPath("$.reason").value("FORMAT"));
      }
      postJson("/api/portal/transfers/account-to-account", Map.of("fromLogin", login, "toLogin", login + 1, "amount", amount, "requestId", "fmt-a2a-" + amount + c), s)
          .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("AMOUNT_INVALID")).andExpect(jsonPath("$.reason").value("FORMAT"));
      postJson("/api/portal/ib/withdrawals", Map.of("amount", amount, "requestId", "fmt-cwd-" + amount + c), s)
          .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("AMOUNT_INVALID")).andExpect(jsonPath("$.reason").value("FORMAT"));
      assertThat(fundTx(c)).as(amount + "：没建单").isEqualTo(fundBefore);
      assertThat(wallets(c)).as(amount + "：钱包不动").isEqualTo(walletBefore);
      assertThat(docSeq()).as(amount + "：单号不跳").isEqualTo(seqBefore);
      assertThat(audits()).as(amount + "：审计不变").isEqualTo(auditBefore);
    }
    // 正常写法（首尾空白去掉）不受影响：提佣 1.00 走到后面的规则（超过可提 409），不是写法错
    postJson("/api/portal/ib/withdrawals", Map.of("amount", " 1.00 ", "requestId", "fmt-cwd-ok-" + c), s)
        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("COMMISSION_OVER_AVAILABLE"));

    // 正好等于上限：不按"太大"拒，走后面的规则（提佣：超过可提 409）
    postJson("/api/portal/ib/withdrawals", Map.of("amount", MAX, "requestId", "x09-cwd-max-" + c), s)
        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("COMMISSION_OVER_AVAILABLE"));
    assertThat(fundTx(c)).as("提佣上限值：超过可提，没建单").isEqualTo(fundBefore);
    assertThat(audits()).as("提佣上限值：审计不变").isEqualTo(auditBefore);
  }

  @Test
  @DisplayName("X09 / X11 门户出金：金额 20 位数字 → 400 TOO_LARGE；被拒后没建单、没冻结、审计不变，验证码没用掉")
  void withdrawTooLargeKeepsCode() throws Exception {
    String email = uniqueEmail("x09-wdr");
    long c = seedVerifiedCustomer(email, PASSWORD, "TH", LocalDateTime.of(2026, 12, 1, 0, 0));
    jdbc.update("UPDATE customer SET status = 'ACTIVE' WHERE id = ?", c);
    jdbc.update("UPDATE wallet SET balance = balance + 100.00 WHERE customer_id = ? AND kind = 'MAIN'", c);
    Cookie s = postJson("/api/portal/auth/login", Map.of("email", email, "password", PASSWORD)).andExpect(status().isOk())
        .andReturn().getResponse().getCookie("crm_portal");
    postJson("/api/portal/auth/code", Map.of("email", email, "purpose", "withdraw"), s).andExpect(status().isOk());
    String code = codeSentTo(email);

    int fundBefore = fundTx(c);
    String walletBefore = wallets(c);
    int auditBefore = audits();
    postJson("/api/portal/withdrawals", Map.of("chain", "TRC20", "address", "TPL3gGZGY7JtWyEh512vRhYyYFTLPgWcxu", "amount", HUGE, "code", code,
        "requestId", "x09-wdr-huge-" + c), s)
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("AMOUNT_INVALID")).andExpect(jsonPath("$.reason").value("TOO_LARGE"));
    assertThat(fundTx(c)).as("出金：没建单").isEqualTo(fundBefore);
    assertThat(wallets(c)).as("出金：没冻结").isEqualTo(walletBefore);
    assertThat(audits()).as("出金：审计不变").isEqualTo(auditBefore);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_email_code WHERE email_lc = ? AND purpose = 'WITHDRAW' AND used_at IS NULL",
        Integer.class, email.toLowerCase())).as("验证码没用掉").isEqualTo(1);
    // crm-accept-fix#1：写法不对（科学计数、全角）同样 400 AMOUNT_INVALID reason=FORMAT，没建单、没冻结，验证码没用掉
    for (String amount : BAD_FORMAT) {
      postJson("/api/portal/withdrawals", Map.of("chain", "TRC20", "address", "TPL3gGZGY7JtWyEh512vRhYyYFTLPgWcxu", "amount", amount, "code", code,
          "requestId", "fmt-wdr-" + amount + c), s)
          .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("AMOUNT_INVALID")).andExpect(jsonPath("$.reason").value("FORMAT"));
    }
    assertThat(fundTx(c)).as("出金写法不对：没建单").isEqualTo(fundBefore);
    assertThat(wallets(c)).as("出金写法不对：没冻结").isEqualTo(walletBefore);
    assertThat(audits()).as("出金写法不对：审计不变").isEqualTo(auditBefore);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_email_code WHERE email_lc = ? AND purpose = 'WITHDRAW' AND used_at IS NULL",
        Integer.class, email.toLowerCase())).as("写法不对：验证码没用掉").isEqualTo(1);
    // 同一个码改对金额后能提交成功：在 PortalNamelessWithdrawTest（成功提交会写钱包流水、客户删不掉，放在已登记留行的类里，不多留客户）
  }
}
