package app.crm.portal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.time.LocalDateTime;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 第 7 批 B7-2 ⑧：恢复数据待确认（restore.pending）时，客户门户每个动钱 / 开户 / 改杠杆的写接口经 HTTP 都是 409 {@code RESTORE_PENDING}，
 * 被拒后核：没建资金单、钱包没动（余额和冻结）、没建开户单 / 改杠杆单、审计条数不变（让 check-rejection-side-effects 看得到）。
 * 业务细节（不发 TopUP / MT5、转换、回调）在 funds.contract 的 RestoreGate*DbTest；后台"解除佣金冻结"在 admin.auth.RestoreGateAdminHttpTest。
 */
class RestoreGatePortalHttpTest extends PortalTestSupport {

  @AfterEach
  void closeGate() {
    jdbc.update("DELETE FROM restore_state");
  }

  void openGate() {
    jdbc.update("DELETE FROM restore_state");
    jdbc.update("INSERT INTO restore_state (id, pending, restored_at_utc) VALUES (1, 1, UTC_TIMESTAMP(3))");
  }

  int fundTx(long c) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ?", Integer.class, c);
  }

  String wallets(long c) {
    return String.join(";", jdbc.queryForList("SELECT CONCAT(kind, ':', balance, '/', frozen) FROM wallet WHERE customer_id = ? ORDER BY kind", String.class, c));
  }

  int opens(long c) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mt_open_order WHERE customer_id = ?", Integer.class, c);
  }

  int leverageOrders(long c) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mt_leverage_order WHERE customer_id = ?", Integer.class, c);
  }

  int audits() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Integer.class);
  }

  @Test
  @DisplayName("B7-2 ⑧ 门户写接口：出金提交、划转两个方向、互转、提佣、开户、改杠杆，闸门为真 → 409 RESTORE_PENDING；没建单、钱包不动、审计条数不变")
  void portalWritesRejected() throws Exception {
    String email = uniqueEmail("b72-portal");
    long c = seedVerifiedCustomer(email, PASSWORD, "TH", LocalDateTime.of(2026, 12, 1, 0, 0));
    jdbc.update("UPDATE customer SET status = 'ACTIVE' WHERE id = ?", c);
    jdbc.update("UPDATE wallet SET balance = balance + 100.00 WHERE customer_id = ? AND kind = 'MAIN'", c);
    jdbc.update("INSERT INTO ib_node (customer_id, level, status, became_ib_at_utc, created_at) VALUES (?, 1, 'ACTIVE', NOW(3), NOW(3))", c);
    Cookie s = postJson("/api/portal/auth/login", Map.of("email", email, "password", PASSWORD)).andExpect(status().isOk())
        .andReturn().getResponse().getCookie("crm_portal");
    // 出金验证码在闸门之前核（验证码错的回 400，不是这里要测的）：先发一个真的
    postJson("/api/portal/auth/code", Map.of("email", email, "purpose", "withdraw"), s).andExpect(status().isOk());
    String code = codeSentTo(email);
    openGate();

    int fundBefore = fundTx(c);
    String walletBefore = wallets(c);
    int auditBefore = audits();
    postJson("/api/portal/withdrawals", Map.of("chain", "TRC20", "address", "Tvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv", "amount", "10.00", "code", code,
        "requestId", "b72-wdr-" + c), s).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RESTORE_PENDING"));
    assertThat(fundTx(c)).as("出金：没建单").isEqualTo(fundBefore);
    assertThat(wallets(c)).as("出金：没冻结").isEqualTo(walletBefore);
    assertThat(audits()).as("出金：审计不变").isEqualTo(auditBefore);

    postJson("/api/portal/transfers/wallet-to-mt5", Map.of("login", 88000001L, "amount", "10.00", "requestId", "b72-w2m-" + c), s)
        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RESTORE_PENDING"));
    assertThat(fundTx(c)).as("钱包→MT5：没建单").isEqualTo(fundBefore);
    assertThat(wallets(c)).as("钱包→MT5：钱包不动").isEqualTo(walletBefore);
    assertThat(audits()).as("钱包→MT5：审计不变").isEqualTo(auditBefore);

    postJson("/api/portal/transfers/mt5-to-wallet", Map.of("login", 88000001L, "amount", "10.00", "requestId", "b72-m2w-" + c), s)
        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RESTORE_PENDING"));
    assertThat(fundTx(c)).as("MT5→钱包：没建单").isEqualTo(fundBefore);
    assertThat(wallets(c)).as("MT5→钱包：钱包不动").isEqualTo(walletBefore);
    assertThat(audits()).as("MT5→钱包：审计不变").isEqualTo(auditBefore);

    postJson("/api/portal/transfers/account-to-account", Map.of("fromLogin", 88000001L, "toLogin", 88000002L, "amount", "10.00", "requestId", "b72-a2a-" + c), s)
        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RESTORE_PENDING"));
    assertThat(fundTx(c)).as("互转：没建单").isEqualTo(fundBefore);
    assertThat(wallets(c)).as("互转：钱包不动").isEqualTo(walletBefore);
    assertThat(audits()).as("互转：审计不变").isEqualTo(auditBefore);

    postJson("/api/portal/ib/withdrawals", Map.of("amount", "1.00", "requestId", "b72-cwd-" + c), s)
        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RESTORE_PENDING"));
    assertThat(fundTx(c)).as("提佣：没建单").isEqualTo(fundBefore);
    assertThat(wallets(c)).as("提佣：佣金钱包不动").isEqualTo(walletBefore);
    assertThat(audits()).as("提佣：审计不变").isEqualTo(auditBefore);

    int opensBefore = opens(c);
    postJson("/api/portal/accounts", Map.of("type", "STANDARD", "leverage", 100), s)
        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RESTORE_PENDING"));
    assertThat(opens(c)).as("开户：没建开户单").isEqualTo(opensBefore);
    assertThat(audits()).as("开户：审计不变").isEqualTo(auditBefore);

    int levBefore = leverageOrders(c);
    postJson("/api/portal/leverage", Map.of("login", 88000001L, "leverage", 200, "reason", "恢复期改杠杆"), s)
        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RESTORE_PENDING"));
    assertThat(leverageOrders(c)).as("改杠杆：没建单").isEqualTo(levBefore);
    assertThat(audits()).as("改杠杆：审计不变").isEqualTo(auditBefore);
  }
}
