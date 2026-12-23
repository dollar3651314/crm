package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.common.error.BizException;
import app.crm.customer.api.Customers;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 契约 A 的公共部分（第 3 批 B3-2，我方写，外包原样放进仓库、不许改）。
 * 每个用例用一个新客户（流水表只增不删，不能清表），只查这个客户钱包的流水。
 */
abstract class WalletContractSupport {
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

  static BigDecimal m(String s) {
    return new BigDecimal(s);
  }

  long newCustomer() {
    String email = "walletA" + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "钱包契约",
        null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 16, 2, 0)));
    wallets.createBoth(id);
    return id;
  }

  <T> T tx(Supplier<T> body) {
    return new TransactionTemplate(txm).execute(s -> body.get());
  }

  /** 在事务里调一次，返回结果；业务拒绝时返回错误码 */
  Object call(Supplier<WalletOps.State> body) {
    try {
      return tx(body);
    } catch (BizException e) {
      return e.code();
    }
  }

  /** #177 方向 B：生产里调钱包写入口的事务第一步都先锁客户行（还欠款会写站内信，写入口断言本事务已锁客户行）；夹具照这样先锁再调 */
  <T> T txLocked(long customerId, Supplier<T> body) {
    return new TransactionTemplate(txm).execute(s -> {
      customers.lockForUpdate(customerId);
      return body.get();
    });
  }

  /** 同 {@link #call}，事务第一步先锁客户行（{@link #txLocked}） */
  Object callLocked(long customerId, Supplier<WalletOps.State> body) {
    try {
      return txLocked(customerId, body);
    } catch (BizException e) {
      return e.code();
    }
  }

  long walletId(long customerId, String kind) {
    return jdbc.queryForObject("SELECT id FROM wallet WHERE customer_id = ? AND kind = ?", Long.class, customerId, kind);
  }

  /** 钱包当前值：balance、frozen、debt */
  BigDecimal[] row(long customerId, String kind) {
    return jdbc.queryForObject("SELECT balance, frozen, debt FROM wallet WHERE customer_id = ? AND kind = ?",
        (rs, n) -> new BigDecimal[] {rs.getBigDecimal(1), rs.getBigDecimal(2), rs.getBigDecimal(3)}, customerId, kind);
  }

  void assertWallet(long customerId, String kind, String balance, String frozen, String debt) {
    BigDecimal[] r = row(customerId, kind);
    assertThat(r[0]).as("balance").isEqualByComparingTo(balance);
    assertThat(r[1]).as("frozen").isEqualByComparingTo(frozen);
    assertThat(r[2]).as("debt").isEqualByComparingTo(debt);
  }

  void assertState(WalletOps.State s, String balance, String frozen, String debt, String repaid, String debtAdded) {
    assertThat(s.balance()).as("State.balance").isEqualByComparingTo(balance);
    assertThat(s.frozen()).as("State.frozen").isEqualByComparingTo(frozen);
    assertThat(s.debt()).as("State.debt").isEqualByComparingTo(debt);
    assertThat(s.repaid()).as("State.repaid").isEqualByComparingTo(repaid);
    assertThat(s.debtAdded()).as("State.debtAdded").isEqualByComparingTo(debtAdded);
  }

  List<Map<String, Object>> ledger(long customerId, String kind) {
    return jdbc.queryForList("SELECT * FROM wallet_ledger WHERE wallet_id = ? ORDER BY id", walletId(customerId, kind));
  }

  List<String> ledgerKinds(long customerId, String kind) {
    return ledger(customerId, kind).stream().map(r -> (String) r.get("kind")).toList();
  }

  /** 流水连成一条链：delta = after − before，后一条的 before = 前一条的 after，第一条从 0 起，最后一条的 after = 钱包当前值 */
  void assertLedgerChain(long customerId, String kind) {
    List<Map<String, Object>> rows = ledger(customerId, kind);
    BigDecimal b = m("0"), f = m("0"), d = m("0");
    for (Map<String, Object> r : rows) {
      String at = "流水 " + r.get("id") + "（" + r.get("kind") + "）";
      assertThat((BigDecimal) r.get("before_balance")).as(at + " before_balance").isEqualByComparingTo(b);
      assertThat((BigDecimal) r.get("before_frozen")).as(at + " before_frozen").isEqualByComparingTo(f);
      assertThat((BigDecimal) r.get("before_debt")).as(at + " before_debt").isEqualByComparingTo(d);
      assertThat((BigDecimal) r.get("delta")).as(at + " delta = after_balance − before_balance")
          .isEqualByComparingTo(((BigDecimal) r.get("after_balance")).subtract((BigDecimal) r.get("before_balance")));
      b = (BigDecimal) r.get("after_balance");
      f = (BigDecimal) r.get("after_frozen");
      d = (BigDecimal) r.get("after_debt");
    }
    BigDecimal[] w = row(customerId, kind);
    assertThat(w[0]).as("最后一条流水的 after_balance = 钱包 balance").isEqualByComparingTo(b);
    assertThat(w[1]).as("最后一条流水的 after_frozen = 钱包 frozen").isEqualByComparingTo(f);
    assertThat(w[2]).as("最后一条流水的 after_debt = 钱包 debt").isEqualByComparingTo(d);
  }

  /** 造出"有欠款"的钱包：入 100、冻 30、扣回 200 → balance 30、frozen 30、debt 130（可用 0） */
  long customerWithDebt() {
    long c = newCustomer();
    tx(() -> {
      ops.credit(c, Wallets.MAIN, m("100.00"), null);
      ops.freeze(c, Wallets.MAIN, m("30.00"), null);
      return ops.claw(c, Wallets.MAIN, m("200.00"), null);
    });
    assertWallet(c, Wallets.MAIN, "30.00", "30.00", "130.00");
    return c;
  }
}
