package app.crm.funds.adjustment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.ApprovalCenter;
import app.crm.arch.TestRows;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.customer.api.Customers;
import app.crm.funds.api.AdjustmentOps;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** crm-regression-fix-a#1 X09：调账金额超过单笔上限（9999999999.99）在入口就 400，不建单、单号不跳 */
@SpringBootTest(properties = {
    "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-x09-adjustment",
    "crm.approval.claim-minutes=1440"})
@ActiveProfiles("test")
@ExtendWith(TestRows.CleanupAfterClass.class)
class AdjustmentTooLargeDbTest {
  @Autowired AdjustmentOps adjustments;
  @Autowired Customers customers;
  @Autowired Wallets wallets;
  @Autowired WalletOps wallet;
  @Autowired JdbcTemplate jdbc;
  @Autowired PlatformTransactionManager txm;

  private long customer(String balance) {
    String email = "x09-" + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "Budi",
        null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 19, 3, 0)));
    wallets.createBoth(id);
    // 直接改余额、不走 WalletOps（钱包流水是只增表，写了流水客户就删不掉，类结束 TestRows 要能删干净）
    jdbc.update("UPDATE wallet SET balance = ? WHERE customer_id = ? AND kind = 'MAIN'", new BigDecimal(balance), id);
    return id;
  }

  private Reviewer staff(String name, String perm) {
    String email = "x09-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12) + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at)"
        + " SELECT ?, ?, ?, id, 'ACTIVE', ?, ? FROM role ORDER BY id LIMIT 1", email, email, name,
        "$2a$10$abcdefghijklmnopqrstuv", LocalDateTime.now());
    long id = jdbc.queryForObject("SELECT id FROM staff WHERE email_lc=?", Long.class, email);
    return new Reviewer(id, name, email, false, Set.of(Reviewer.VIEW_PERM, perm), null, "127.0.0.1");
  }

  private AdminContext ctx(Reviewer r) {
    return new AdminContext(r.staffId(), r.name(), r.emailLc(), "fin", Set.of("ZJ-07"), "127.0.0.1", "x", false, "ALL");
  }

  private long create(AdminContext c, long customerId, String dir, String amount, String source, Long diff, String why) {
    return adjustments.createForCustomer(c, customerId, dir, new BigDecimal(amount), source, diff, why);
  }

  @Test
  @DisplayName("X09 调账金额 20 位数字 / 上限 + 0.01：400 AMOUNT_INVALID TOO_LARGE；不建单、不建审批单、单号不跳（下一张调账单号紧接着上一张）、审计不变；正好等于上限能发起")
  void x09TooLargeNoGap() {
    long c = customer("100.00");
    Reviewer f1 = staff("财务 F1", "ZJ-08");
    long first = create(ctx(f1), c, AdjustmentOps.ADD, "1.00", AdjustmentOps.NORMAL, null, "单号基线");
    String firstNo = jdbc.queryForObject("SELECT tx_no FROM fund_tx WHERE id=?", String.class, first);
    long seq = Long.parseLong(firstNo.substring(firstNo.lastIndexOf('-') + 1));
    int funds = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id=?", Integer.class, c);
    int approvals = jdbc.queryForObject("SELECT COUNT(*) FROM approval", Integer.class);
    long docSeq = jdbc.queryForObject("SELECT COALESCE(SUM(last_seq), 0) FROM doc_seq", Long.class);
    int audits = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Integer.class);
    for (String amount : List.of("12345678901234567890", "10000000000.00")) {
      for (String dir : List.of(AdjustmentOps.ADD, AdjustmentOps.SUBTRACT)) {
        assertThatThrownBy(() -> create(ctx(f1), c, dir, amount, AdjustmentOps.NORMAL, null, "超长金额"))
            .isInstanceOfSatisfying(BizException.class, e -> {
              assertThat(e.status()).isEqualTo(400);
              assertThat(e.code()).isEqualTo("AMOUNT_INVALID");
              assertThat(e.extra()).containsEntry("reason", "TOO_LARGE");
            });
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id=?", Integer.class, c)).as(dir + " " + amount + " 不建单").isEqualTo(funds);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM approval", Integer.class)).as("不建审批单").isEqualTo(approvals);
        assertThat(jdbc.queryForObject("SELECT COALESCE(SUM(last_seq), 0) FROM doc_seq", Long.class)).as("单号不跳").isEqualTo(docSeq);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Integer.class)).as("审计不变").isEqualTo(audits);
      }
    }
    assertThat(wallet.read(c, Wallets.MAIN).balance()).isEqualByComparingTo("100.00");
    long next = create(ctx(f1), c, AdjustmentOps.ADD, "9999999999.99", AdjustmentOps.NORMAL, null, "上限值");
    String nextNo = jdbc.queryForObject("SELECT tx_no FROM fund_tx WHERE id=?", String.class, next);
    assertThat(nextNo.substring(0, nextNo.lastIndexOf('-'))).isEqualTo(firstNo.substring(0, firstNo.lastIndexOf('-')));
    assertThat(Long.parseLong(nextNo.substring(nextNo.lastIndexOf('-') + 1))).as("单号紧接着上一张，没有跳号").isEqualTo(seq + 1);
    assertThat(jdbc.queryForObject("SELECT amount FROM fund_tx WHERE id=?", BigDecimal.class, next)).isEqualByComparingTo("9999999999.99");
  }
}
