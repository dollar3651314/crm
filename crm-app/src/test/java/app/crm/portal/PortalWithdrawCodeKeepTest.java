package app.crm.portal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.arch.TestRows;
import app.crm.funds.withdraw.WithdrawalPayoutService;
import app.crm.identity.api.PortalAuth;
import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * crm-regression-fix-a#1 X11 / X34（回归：出金验证码先核销再查金额和限制，填错金额要重新发码）：门户出金先核码（错了照样记次数），
 * 再查金额、限制、地址，全部通过后在建单事务里用掉码。这里核：被业务规则拒的提交不用掉码、不记错次；码错照旧记一次。
 * 同一个码改对后能提交成功、两个请求同时用同一个码只成一个，在 {@code PortalNamelessWithdrawTest}（成功提交写钱包流水，客户删不掉）。
 */
@ExtendWith(TestRows.CleanupAfterClass.class)
class PortalWithdrawCodeKeepTest extends PortalTestSupport {
  private static final String ADDRESS = "TPL3gGZGY7JtWyEh512vRhYyYFTLPgWcxu";

  @Autowired WithdrawalPayoutService payouts;
  @Autowired PortalAuth auth;

  int fundTx(long c) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ?", Integer.class, c);
  }

  String wallets(long c) {
    return String.join(";", jdbc.queryForList("SELECT CONCAT(kind, ':', balance, '/', frozen) FROM wallet WHERE customer_id = ? ORDER BY kind", String.class, c));
  }

  int audits() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Integer.class);
  }

  /** 这位客户最近一条出金验证码："used_at 空不空 / tries" */
  String codeState(String email) {
    return jdbc.queryForObject("SELECT CONCAT(IF(used_at IS NULL, 'unused', 'used'), '/', tries) FROM customer_email_code"
        + " WHERE email_lc = ? AND purpose = 'WITHDRAW' ORDER BY id DESC LIMIT 1", String.class, email.toLowerCase());
  }

  /** 出金每分钟最多提交 3 次（被拒的也算）：本类一个用例里要试 5 种，按段清掉这位客户的计数（只清本人的键） */
  void resetSubmitRate(long c) {
    var keys = redis.keys("wdr:submit:" + c + ":*");
    if (keys != null && !keys.isEmpty()) redis.delete(keys);
  }

  private record Login(long customerId, String email, Cookie session) {}

  private Login customer(String prefix) throws Exception {
    String email = uniqueEmail(prefix);
    long c = seedVerifiedCustomer(email, PASSWORD, "TH", LocalDateTime.of(2026, 12, 1, 0, 0));
    jdbc.update("UPDATE customer SET status = 'ACTIVE' WHERE id = ?", c);
    jdbc.update("UPDATE wallet SET balance = balance + 100.00 WHERE customer_id = ? AND kind = 'MAIN'", c);
    Cookie s = postJson("/api/portal/auth/login", Map.of("email", email, "password", PASSWORD)).andExpect(status().isOk())
        .andReturn().getResponse().getCookie("crm_portal");
    postJson("/api/portal/auth/code", Map.of("email", email, "purpose", "withdraw"), s).andExpect(status().isOk());
    return new Login(c, email, s);
  }

  @Test
  @DisplayName("X11 / X34 低于下限、地址格式错、被限制出金：各自回原来的错误码；被拒后没建单、没冻结、审计不变、验证码没用掉也没记错次")
  void businessRejectKeepsCode() throws Exception {
    Login u = customer("x11-keep");
    long c = u.customerId();
    String code = codeSentTo(u.email());
    int fundBefore = fundTx(c);
    String walletBefore = wallets(c);
    int auditBefore = audits();

    postJson("/api/portal/withdrawals", Map.of("chain", "TRC20", "address", ADDRESS, "amount", "5.00", "code", code, "requestId", "x11-min-" + c), u.session())
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("WITHDRAW_BELOW_MIN"));
    assertThat(fundTx(c)).as("低于下限：没建单").isEqualTo(fundBefore);
    assertThat(wallets(c)).as("低于下限：没冻结").isEqualTo(walletBefore);
    assertThat(audits()).as("低于下限：审计不变").isEqualTo(auditBefore);
    assertThat(codeState(u.email())).as("低于下限：码没用掉、没记错次").isEqualTo("unused/0");

    postJson("/api/portal/withdrawals", Map.of("chain", "TRC20", "address", "T123", "amount", "20.00", "code", code, "requestId", "x11-addr-" + c), u.session())
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("ADDRESS_INVALID"));
    assertThat(fundTx(c)).as("地址错：没建单").isEqualTo(fundBefore);
    assertThat(wallets(c)).as("地址错：没冻结").isEqualTo(walletBefore);
    assertThat(audits()).as("地址错：审计不变").isEqualTo(auditBefore);
    assertThat(codeState(u.email())).as("地址错：码没用掉").isEqualTo("unused/0");
    // crm-a-batch#3（#144 审查 🟡6）：字符集、长度都对，但抄错一位（校验和对不上）也 400，什么都不留
    resetSubmitRate(c); // 每分钟最多提交 3 次，这是第 4 次
    String typo = ADDRESS.substring(0, 10) + (ADDRESS.charAt(10) == 'a' ? 'b' : 'a') + ADDRESS.substring(11);
    postJson("/api/portal/withdrawals", Map.of("chain", "TRC20", "address", typo, "amount", "20.00", "code", code, "requestId", "x11-sum-" + c), u.session())
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("ADDRESS_INVALID"));
    assertThat(fundTx(c)).as("校验和错：没建单").isEqualTo(fundBefore);
    assertThat(wallets(c)).as("校验和错：没冻结").isEqualTo(walletBefore);
    assertThat(audits()).as("校验和错：审计不变").isEqualTo(auditBefore);
    assertThat(codeState(u.email())).as("校验和错：码没用掉").isEqualTo("unused/0");

    postJson("/api/portal/withdrawals", Map.of("chain", "TRC20", "address", ADDRESS, "amount", "0", "code", code, "requestId", "x11-zero-" + c), u.session())
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("AMOUNT_INVALID"));
    assertThat(fundTx(c)).as("金额 0：没建单").isEqualTo(fundBefore);
    assertThat(audits()).as("金额 0：审计不变").isEqualTo(auditBefore);
    assertThat(codeState(u.email())).as("金额 0：码没用掉").isEqualTo("unused/0");

    resetSubmitRate(c);
    jdbc.update("INSERT INTO restriction (customer_id, type, status, reason, added_by_type, added_at_utc, created_at, updated_at)"
        + " VALUES (?, 'WITHDRAWAL', 'ACTIVE', '核查', 'SYSTEM', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", c);
    postJson("/api/portal/withdrawals", Map.of("chain", "TRC20", "address", ADDRESS, "amount", "20.00", "code", code, "requestId", "x11-rst-" + c), u.session())
        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("WITHDRAW_RESTRICTED"));
    assertThat(fundTx(c)).as("限制出金：没建单").isEqualTo(fundBefore);
    assertThat(wallets(c)).as("限制出金：没冻结").isEqualTo(walletBefore);
    assertThat(audits()).as("限制出金：审计不变").isEqualTo(auditBefore);
    assertThat(codeState(u.email())).as("限制出金：码没用掉").isEqualTo("unused/0");
    // 同一个码改对后提交成功、码才用掉，两个请求同时用同一个码只成一个：在 PortalNamelessWithdrawTest（成功提交写钱包流水、客户删不掉，放在已登记留行的类里）
  }

  @Test
  @DisplayName("X11 验证码错：照旧 400 CODE_INVALID / WRONG，记一次错、不建单；码不对时不往下查金额（金额 0 也先报码不对）")
  void wrongCodeStillCounts() throws Exception {
    Login u = customer("x11-wrong");
    long c = u.customerId();
    String code = codeSentTo(u.email());
    String wrong = code.equals("000000") ? "111111" : "000000";
    int fundBefore = fundTx(c);
    int auditBefore = audits();
    postJson("/api/portal/withdrawals", Map.of("chain", "TRC20", "address", ADDRESS, "amount", "0", "code", wrong, "requestId", "x11-wrong-" + c), u.session())
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("CODE_INVALID")).andExpect(jsonPath("$.reason").value("WRONG"));
    assertThat(fundTx(c)).as("码错：没建单").isEqualTo(fundBefore);
    assertThat(audits()).as("码错：审计不变").isEqualTo(auditBefore);
    assertThat(codeState(u.email())).as("码错：记一次错").isEqualTo("unused/1");
  }

  @Test
  @DisplayName("#263 审查 🟡1：建单事务里用掉码以后事务失败（注入一次失败）→ 整个回滚：码仍是 unused/0、没建单没冻结审计不变；之后同一个码还能核过、能用掉")
  void txFailureRollsBackCodeUse() throws Exception {
    Login u = customer("x11-rollback");
    long c = u.customerId();
    String code = codeSentTo(u.email());
    int fundBefore = fundTx(c);
    String walletBefore = wallets(c);
    int auditBefore = audits();

    long codeId = auth.checkWithdrawCode(c, code, "127.0.0.1");
    // 和控制器同样的顺序：先核码，再在建单事务里第一个用掉码；这里用掉以后马上抛错，模拟事务后面某一步失败
    assertThatThrownBy(() -> payouts.submit(c, "TRC20", ADDRESS, new BigDecimal("20.00"), "x11-rb-" + c, () -> {
      auth.consumeWithdrawCode(codeId);
      throw new IllegalStateException("注入：建单事务失败");
    })).hasMessage("注入：建单事务失败");

    assertThat(codeState(u.email())).as("事务失败：码的'用掉'跟着回滚").isEqualTo("unused/0");
    assertThat(fundTx(c)).as("事务失败：没建单").isEqualTo(fundBefore);
    assertThat(wallets(c)).as("事务失败：没冻结").isEqualTo(walletBefore);
    assertThat(audits()).as("事务失败：审计不变").isEqualTo(auditBefore);

    // 之后还能用：同一个码再核一次是同一条、没记错次，用掉后变 used（成功建单会写钱包流水、客户删不掉，这里不真建单）
    assertThat(auth.checkWithdrawCode(c, code, "127.0.0.1")).isEqualTo(codeId);
    auth.consumeWithdrawCode(codeId);
    assertThat(codeState(u.email())).isEqualTo("used/0");
  }
}
