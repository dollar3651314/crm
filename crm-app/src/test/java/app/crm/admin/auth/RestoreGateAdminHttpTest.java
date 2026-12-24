package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.customer.api.Customers;
import app.crm.funds.api.Wallets;
import java.time.LocalDateTime;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 第 7 批 B7-2（#150 审查 🔴1，主会话 12-22 定"算出口、要拦"）：恢复数据待确认期间，后台"解除佣金冻结"经 HTTP 也是 409 RESTORE_PENDING——
 * 限制不撤、不取单号、不给佣金钱包入账、审计不多一条（让 check-rejection-side-effects 看得到）。闸门关了照常解除。
 * 解冻时真有已冻结日结单、佣金钱包 0 次入账的那条在 {@code CommissionFreezeDbTest#restorePendingRelease}（要日结造数）。
 */
class RestoreGateAdminHttpTest extends ApprovalTestSupport {
  @Autowired Customers customers;
  @Autowired Wallets wallets;

  @AfterEach
  void closeGate() {
    jdbc.update("DELETE FROM restore_state");
  }

  long ibCustomer() {
    String email = "b72h-" + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "TH", "Budi", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 1, 3, 0)));
    customers.markEmailVerified(id, LocalDateTime.of(2026, 12, 1, 3, 0));
    jdbc.update("UPDATE customer SET status = 'ACTIVE' WHERE id = ?", id);
    wallets.createBoth(id);
    jdbc.update("INSERT INTO ib_node (customer_id, level, status, became_ib_at_utc, created_at) VALUES (?, 1, 'ACTIVE', NOW(3), NOW(3))", id);
    return id;
  }

  int audits() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Integer.class);
  }

  int fundTxOf(long customer) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ?", Integer.class, customer);
  }

  String commissionWallet(long customer) {
    return jdbc.queryForObject("SELECT CONCAT(balance, '/', frozen, '/', debt) FROM wallet WHERE customer_id = ? AND kind = 'COMMISSION'", String.class, customer);
  }

  String restrictionStatus(long id) {
    return jdbc.queryForObject("SELECT status FROM restriction WHERE id = ?", String.class, id);
  }

  @Test
  @DisplayName("B7-2 #150 🔴1 POST /api/admin/risk/commission-freezes/{id}/release：恢复数据待确认 → 409 RESTORE_PENDING，限制仍生效、没建资金单、佣金钱包不变、审计条数不变；闸门关了照常解除")
  void releaseRejectedWhilePending() throws Exception {
    Who sa = who("sa", "恢复期解冻超管");
    long c = ibCustomer();
    String no = jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, c);
    long rid = body(post("/api/admin/risk/commission-freezes", sa, Map.of("customerNo", no, "reason", "B7-2 恢复期解冻", "confirm", true))
        .andExpect(status().isOk())).get("id").asLong();
    jdbc.update("INSERT INTO restore_state (id, pending, restored_at_utc) VALUES (1, 1, UTC_TIMESTAMP(3))");

    int auditBefore = audits();
    int fundBefore = fundTxOf(c);
    String walletBefore = commissionWallet(c);
    post("/api/admin/risk/commission-freezes/" + rid + "/release", sa, Map.of("reason", "核查无问题", "confirm", true))
        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RESTORE_PENDING"));
    assertThat(restrictionStatus(rid)).as("限制不撤").isEqualTo("ACTIVE");
    assertThat(fundTxOf(c)).as("没建佣金入账资金单").isEqualTo(fundBefore);
    assertThat(commissionWallet(c)).as("佣金钱包不变").isEqualTo(walletBefore);
    assertThat(audits()).as("被拒不写审计").isEqualTo(auditBefore);

    // 闸门关了（crm restore-confirm 之后）照常解除
    jdbc.update("DELETE FROM restore_state");
    post("/api/admin/risk/commission-freezes/" + rid + "/release", sa, Map.of("reason", "核查无问题", "confirm", true)).andExpect(status().isOk());
    assertThat(restrictionStatus(rid)).isEqualTo("RELEASED");
  }
}
