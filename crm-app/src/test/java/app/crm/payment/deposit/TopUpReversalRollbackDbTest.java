package app.crm.payment.deposit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;

import app.crm.funds.withdraw.WithdrawalPayoutService;
import app.crm.payment.fake.FakeTopUp;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** B4-6 第 1 条：冲正挂起放在回调同一个事务；挂起抛错 → 整个回调回滚，重发后正常。 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-reversal-rollback",
    "crm.payment.recon.enabled=false"})
@ActiveProfiles("test")
class TopUpReversalRollbackDbTest {
  static final FakeTopUp TOPUP = new FakeTopUp("test-key", "test-secret");

  static {
    TOPUP.start();
  }

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    r.add("crm.payment.topup.url", TOPUP::baseUrl);
    r.add("crm.payment.topup.key", () -> "test-key");
    r.add("crm.payment.topup.secret", () -> "test-secret");
  }

  @Autowired
  TopUpCallbackService callback;
  @Autowired
  DepositAddressService addresses;
  @Autowired
  JdbcTemplate jdbc;
  @MockitoSpyBean
  WithdrawalPayoutService suspends;

  @BeforeEach
  void setUp() {
    TOPUP.reset();
  }

  private long newCustomer() {
    String no = "KH-RB-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, ref_source, created_at, updated_at)"
            + " VALUES (?,?,?,?,?,'CN','ACTIVE','自然流量',?,?)", no, no + "@example.test", no + "@example.test", "冲正回滚客户",
        "$2a$10$abcdefghijklmnopqrstuv", LocalDateTime.now(), LocalDateTime.now());
    Long id = jdbc.queryForObject("SELECT id FROM customer WHERE customer_no=?", Long.class, no);
    addresses.address(id, "TRC20");
    return id;
  }

  private String address(long customerId) {
    return jdbc.queryForObject("SELECT address FROM deposit_address WHERE customer_id=? AND chain='TRC20'", String.class, customerId);
  }

  @Test
  @DisplayName("冲正挂起抛错：回调事务整体回滚，冲正标记 / 差异 / 回调结果都不写；重发后挂起正常加上")
  void reversalSuspensionFailureRollsBackWholeCallback() {
    long c = newCustomer();
    FakeTopUp.Callback deposit = TOPUP.deposit("tron", address(c), "100.00").orElseThrow();
    callback.handle(deposit.body(), deposit.headers());
    long fundId = jdbc.queryForObject("SELECT id FROM fund_tx WHERE provider_event_id=?", Long.class, deposit.eventId());
    String txNo = jdbc.queryForObject("SELECT tx_no FROM fund_tx WHERE id=?", String.class, fundId);

    doThrow(new IllegalStateException("simulated suspension failure")).when(suspends).addReversalForCustomer(anyLong());
    FakeTopUp.Callback rev = TOPUP.reverseDeposit(TOPUP.deposits.get(0), "chain_reorg");
    assertThatThrownBy(() -> callback.handle(rev.body(), rev.headers())).isInstanceOf(IllegalStateException.class);

    assertThat(jdbc.queryForObject("SELECT reversed FROM fund_tx WHERE id=?", Boolean.class, fundId)).isFalse();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM recon_diff WHERE ref_no=? AND diff_type='TOPUP_REVERSED'", Integer.class, txNo)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM provider_callback WHERE event_id=? AND handle_result='ACCEPTED'", Integer.class, rev.eventId())).isZero();

    reset(suspends);
    FakeTopUp.Callback again = TOPUP.redeliver(rev);
    callback.handle(again.body(), again.headers());
    assertThat(jdbc.queryForObject("SELECT reversed FROM fund_tx WHERE id=?", Boolean.class, fundId)).isTrue();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM recon_diff WHERE ref_no=? AND diff_type='TOPUP_REVERSED'", Integer.class, txNo)).isEqualTo(1);
    verify(suspends).addReversalForCustomer(c);
  }
}
