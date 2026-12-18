package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import app.crm.common.error.BizException;
import app.crm.customer.api.Customers;
import app.crm.funds.api.AccountTransferOps;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 契约 B 的公共部分（第 3 批 B3-6，我方写，外包原样放进仓库、不许改）。
 *
 * <p>测试上下文里换掉两样（{@link Config}，都是 {@code @Primary}，实现按类型注入就拿到）：
 * <ul>
 *   <li>MT5 网关 → {@link ContractMt5Fake}（回包和真实接口一致，自检见 {@link ContractMt5FakeSelfCheckTest}）；</li>
 *   <li>{@link WalletOps} → {@link CountingWalletOps}：原样转给契约 A 的实现，只多记一笔"给哪个客户调过 freeze、多少钱"，
 *       用来证明"第一段完成时已有欠款 → 不调 freeze"（技术方案 5.4 第 3 点第 2 步、测试 🔴4）。</li>
 * </ul>
 * 每个用例用新客户、新 MT5 账号（流水只增不删，不清表），只看这个客户的单子、流水、站内信。
 */
abstract class AccountTransferContractSupport {
  static final String MAIN = Wallets.MAIN;
  private static final AtomicLong LOGINS = new AtomicLong(61_000_000L + Math.floorMod(System.nanoTime(), 30_000_000L));

  @Autowired
  AccountTransferOps ops;
  @Autowired
  WalletOps wallet;
  @Autowired
  Wallets wallets;
  @Autowired
  Customers customers;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PlatformTransactionManager txm;
  @Autowired
  ContractMt5Fake mt5;
  @Autowired
  CountingWalletOps counting;

  @TestConfiguration
  static class Config {
    @Bean
    @Primary
    ContractMt5Fake contractMt5Fake(Clock clock) {
      return new ContractMt5Fake(clock);
    }

    @Bean
    @Primary
    CountingWalletOps countingWalletOps(@Qualifier("walletOpsImpl") WalletOps real) {
      return new CountingWalletOps(real);
    }
  }

  /** 原样转给契约 A 的实现；只记 freeze 的调用（成功、被拒都记） */
  static final class CountingWalletOps implements WalletOps {
    private final WalletOps real;
    private final Map<Long, List<BigDecimal>> freezes = new ConcurrentHashMap<>();

    CountingWalletOps(WalletOps real) {
      this.real = real;
    }

    List<BigDecimal> freezesOf(long customerId) {
      return List.copyOf(freezes.getOrDefault(customerId, List.of()));
    }

    @Override
    public State credit(long customerId, String kind, BigDecimal amount, Long fundTxId) {
      return real.credit(customerId, kind, amount, fundTxId);
    }

    @Override
    public State freeze(long customerId, String kind, BigDecimal amount, Long fundTxId) {
      freezes.computeIfAbsent(customerId, k -> java.util.Collections.synchronizedList(new ArrayList<>())).add(amount);
      return real.freeze(customerId, kind, amount, fundTxId);
    }

    @Override
    public State unfreeze(long customerId, String kind, BigDecimal amount, Long fundTxId) {
      return real.unfreeze(customerId, kind, amount, fundTxId);
    }

    @Override
    public State settleFrozen(long customerId, String kind, BigDecimal amount, Long fundTxId) {
      return real.settleFrozen(customerId, kind, amount, fundTxId);
    }

    @Override
    public State claw(long customerId, String kind, BigDecimal amount, Long fundTxId) {
      return real.claw(customerId, kind, amount, fundTxId);
    }

    @Override
    public State debit(long customerId, String kind, BigDecimal amount, Long fundTxId) {
      return real.debit(customerId, kind, amount, fundTxId);
    }

    @Override
    public State read(long customerId, String kind) {
      return real.read(customerId, kind);
    }
  }

  // ------------------------------------------------------------------ 造数据

  static BigDecimal m(String s) {
    return new BigDecimal(s);
  }

  static String rid() {
    return "acct-b-" + UUID.randomUUID();
  }

  <T> T tx(Supplier<T> body) {
    return new TransactionTemplate(txm).execute(s -> body.get());
  }

  /** 新客户，两个钱包；主钱包先入 main（"0.00" 不入） */
  long customer(String main) {
    String email = "acctB" + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "互转契约",
        null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 18, 2, 0)));
    wallets.createBoth(id);
    if (m(main).signum() > 0) tx(() -> wallet.credit(id, MAIN, m(main), null));
    return id;
  }

  /** 这个客户名下一个正常的 MT5 账号：crm 里插 mt_account，假 MT5 里开户（余额、可用保证金） */
  long account(long customerId, String balance, String marginFree) {
    long login = LOGINS.getAndIncrement();
    jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at)"
        + " VALUES (?, ?, 'real\\\\standard', 100, ?, 0, 'ACTIVE', UTC_TIMESTAMP(3))", login, customerId, m(balance));
    mt5.open(login, balance, marginFree);
    return login;
  }

  /** 扣回类调账的效果（调账在第 4、6 批；这里直接调契约 A 的 claw，同 AC-06-63 的"F1 发起、F2 通过"之后那一步） */
  void claw(long customerId, String amount) {
    tx(() -> wallet.claw(customerId, MAIN, m(amount), null));
  }

  /** 定时任务跑几轮（同步实现第一轮就到位；多跑几轮给"提交后由后台发"的实现留余地，也顺便证明多跑不重发） */
  void rounds() {
    for (int i = 0; i < 3; i++) ops.resolveRound();
  }

  AccountTransferOps.View view(long customerId, long parentId) {
    return ops.get(customerId, parentId);
  }

  /** 被拒：断言 HTTP 状态、错误码、提示里的字 */
  void assertRejected(Runnable call, int status, String code, String text) {
    try {
      call.run();
    } catch (BizException e) {
      assertThat(e.status()).as("HTTP 状态").isEqualTo(status);
      assertThat(e.code()).as("错误码").isEqualTo(code);
      assertThat(e.getMessage()).as("提示").contains(text);
      return;
    }
    fail("应该被拒（" + code + "），却提交成功了");
  }

  // ------------------------------------------------------------------ 读数

  void assertWallet(long customerId, String balance, String frozen, String available, String debt) {
    Map<String, Object> w = jdbc.queryForMap("SELECT balance, frozen, debt FROM wallet WHERE customer_id = ? AND kind = 'MAIN'", customerId);
    BigDecimal b = (BigDecimal) w.get("balance");
    BigDecimal f = (BigDecimal) w.get("frozen");
    assertThat(b).as("钱包余额").isEqualByComparingTo(balance);
    assertThat(f).as("钱包冻结").isEqualByComparingTo(frozen);
    assertThat(b.subtract(f)).as("钱包可用").isEqualByComparingTo(available);
    assertThat((BigDecimal) w.get("debt")).as("钱包欠款").isEqualByComparingTo(debt);
  }

  long walletId(long customerId) {
    return jdbc.queryForObject("SELECT id FROM wallet WHERE customer_id = ? AND kind = 'MAIN'", Long.class, customerId);
  }

  List<Map<String, Object>> ledger(long customerId) {
    return jdbc.queryForList("SELECT * FROM wallet_ledger WHERE wallet_id = ? ORDER BY id", walletId(customerId));
  }

  /** 从第 from 条起（0 起数）的流水种类 */
  List<String> ledgerKindsFrom(long customerId, int from) {
    List<Map<String, Object>> rows = ledger(customerId);
    return rows.subList(from, rows.size()).stream().map(r -> (String) r.get("kind")).toList();
  }

  /** 流水连成一条链，最后一条的 after 等于钱包当前值（同契约 A） */
  void assertLedgerChain(long customerId) {
    BigDecimal b = m("0"), f = m("0"), d = m("0");
    for (Map<String, Object> r : ledger(customerId)) {
      String at = "流水 " + r.get("id") + "（" + r.get("kind") + "）";
      assertThat((BigDecimal) r.get("before_balance")).as(at + " before_balance").isEqualByComparingTo(b);
      assertThat((BigDecimal) r.get("before_frozen")).as(at + " before_frozen").isEqualByComparingTo(f);
      assertThat((BigDecimal) r.get("before_debt")).as(at + " before_debt").isEqualByComparingTo(d);
      b = (BigDecimal) r.get("after_balance");
      f = (BigDecimal) r.get("after_frozen");
      d = (BigDecimal) r.get("after_debt");
    }
    Map<String, Object> w = jdbc.queryForMap("SELECT balance, frozen, debt FROM wallet WHERE customer_id = ? AND kind = 'MAIN'", customerId);
    assertThat((BigDecimal) w.get("balance")).as("最后一条流水 after_balance = 钱包").isEqualByComparingTo(b);
    assertThat((BigDecimal) w.get("frozen")).as("最后一条流水 after_frozen = 钱包").isEqualByComparingTo(f);
    assertThat((BigDecimal) w.get("debt")).as("最后一条流水 after_debt = 钱包").isEqualByComparingTo(d);
  }

  /** 这个客户的资金单张数（父单 + 子单 + 别的） */
  long fundTxCount(long customerId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ?", Long.class, customerId);
  }

  /** 库里挂在这张父单下的子单：id、type、status、login、amount、sent_at_utc、mt5_deal，按 id */
  List<Map<String, Object>> children(long parentId) {
    return jdbc.queryForList("SELECT id, type, status, login, amount, sent_at_utc, mt5_deal FROM fund_tx WHERE parent_tx_id = ? ORDER BY id", parentId);
  }

  /** 站内信正文（中文），按事件码 */
  List<String> notices(long customerId, String event) {
    return jdbc.queryForList("SELECT body_zh FROM customer_notice WHERE customer_id = ? AND event = ? ORDER BY id", String.class, customerId, event);
  }

  long perfEvents(long customerId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM perf_event WHERE customer_id = ?", Long.class, customerId);
  }

  /** 发给这个账号的那一笔（断言只有一笔） */
  ContractMt5Fake.Send onlySendTo(long login) {
    List<ContractMt5Fake.Send> s = mt5.sendsTo(login);
    assertThat(s).as("发给 " + login + " 的余额操作只有一笔（不重发）").hasSize(1);
    return s.get(0);
  }

  /** 子单的基本样子：类型、所属父单、客户、账号、金额 */
  void assertChild(FundTx child, long parentId, long customerId, long login) {
    assertThat(child).as("子单").isNotNull();
    assertThat(child.type().name()).isEqualTo("TRANSFER_CHILD");
    assertThat(child.parentTxId()).as("parent_tx_id").isEqualTo(parentId);
    assertThat(child.customerId()).isEqualTo(customerId);
    assertThat(child.login()).as("子单 login").isEqualTo(login);
    assertThat(child.amount()).isEqualByComparingTo("100.00");
  }
}
