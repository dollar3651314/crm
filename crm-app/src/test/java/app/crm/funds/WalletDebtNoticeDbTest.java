package app.crm.funds;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.customer.api.Customers;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** B3-2：credit 先还欠款，还了钱写 REPAY 流水并给客户发"已归还欠款"站内信（S-Q31）。 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-fundtx-notice")
@ActiveProfiles("test")
class WalletDebtNoticeDbTest {
  @Autowired
  WalletOps ops;
  @Autowired
  Wallets wallets;
  @Autowired
  Customers customers;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PlatformTransactionManager txm;

  @Test
  @DisplayName("有欠款时 credit 50.00：先还欠款 50.00，写 REPAY，站内信写已归还 50.00")
  void creditRepaysDebtAndNotifies() {
    String email = "notice-" + System.nanoTime() + "@example.test";
    long c = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "欠款客户",
        null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 16, 2, 0)));
    wallets.createBoth(c);
    TransactionTemplate tx = new TransactionTemplate(txm);
    tx.executeWithoutResult(s -> {
      ops.credit(c, Wallets.MAIN, new BigDecimal("100.00"), null);
      ops.freeze(c, Wallets.MAIN, new BigDecimal("30.00"), null);
      ops.claw(c, Wallets.MAIN, new BigDecimal("200.00"), null);
    });
    tx.executeWithoutResult(s -> {
      customers.lockForUpdate(c); // #177 方向 B：调用方事务先锁客户行（还欠款写站内信）
      ops.credit(c, Wallets.MAIN, new BigDecimal("50.00"), null);
    });

    WalletOps.State state = ops.read(c, Wallets.MAIN);
    assertThat(state.balance()).isEqualByComparingTo("30.00");
    assertThat(state.frozen()).isEqualByComparingTo("30.00");
    assertThat(state.debt()).isEqualByComparingTo("80.00");
    List<Map<String, Object>> notices = jdbc.queryForList(
        "SELECT event, title_zh, body_zh, body_en FROM customer_notice WHERE customer_id=? ORDER BY id", c);
    assertThat(notices).hasSize(1);
    assertThat(notices.get(0).get("event")).isEqualTo("DEBT_REPAID");
    assertThat(String.valueOf(notices.get(0).get("body_zh"))).contains("50.00");
    assertThat(String.valueOf(notices.get(0).get("body_en"))).contains("50.00");
    List<String> kinds = jdbc.queryForList("SELECT kind FROM wallet_ledger WHERE wallet_id="
        + "(SELECT id FROM wallet WHERE customer_id=? AND kind='MAIN') ORDER BY id", String.class, c);
    assertThat(kinds).containsSubsequence("CREDIT", "FREEZE", "CLAWBACK", "REPAY");
  }
  @Test
  @DisplayName("数据库约束：余额不能负、冻结不能超过余额、欠款不能负、有欠款时可用必须为 0")
  void databaseConstraintsRejectBadRows() {
    String email = "constraint-" + System.nanoTime() + "@example.test";
    long c = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "约束客户",
        null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 16, 2, 0)));
    wallets.createBoth(c);
    Long id = jdbc.queryForObject("SELECT id FROM wallet WHERE customer_id=? AND kind='MAIN'", Long.class, c);
    assertThatThrownBy(() -> jdbc.update("UPDATE wallet SET balance=-0.01 WHERE id=?", id))
        .isInstanceOf(DataAccessException.class).hasMessageContaining("ck_wallet_balance");
    assertThatThrownBy(() -> jdbc.update("UPDATE wallet SET frozen=0.01 WHERE id=?", id))
        .isInstanceOf(DataAccessException.class).hasMessageContaining("ck_wallet_frozen");
    assertThatThrownBy(() -> jdbc.update("UPDATE wallet SET debt=-0.01 WHERE id=?", id))
        .isInstanceOf(DataAccessException.class).hasMessageContaining("ck_wallet_debt");
    jdbc.update("UPDATE wallet SET balance=100.00 WHERE id=?", id);
    assertThatThrownBy(() -> jdbc.update("UPDATE wallet SET debt=10.00 WHERE id=?", id))
        .isInstanceOf(DataAccessException.class).hasMessageContaining("ck_wallet_debt_frozen");
  }

}
