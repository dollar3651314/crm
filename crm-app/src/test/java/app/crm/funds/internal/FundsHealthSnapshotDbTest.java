package app.crm.funds.internal;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.common.audit.Audit;
import app.crm.customer.api.Customers;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxType;
import app.crm.funds.api.FundsHealth;
import app.crm.funds.api.NewFundTx;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * #113 第三轮 B283：钱包核对两段读（冻着钱的单子 → 钱包）之间别的连接提交了一笔冻结，不能报假的"钱包对不上"。
 * 不靠睡：核对读完单子后经 {@code betweenReads} 让另一个线程（自己的连接、自己的事务）建一张划转单 + 冻结 30 并提交，
 * 等它提交完（Future.get）才让核对去读钱包。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-funds-snapshot")
@ActiveProfiles("test")
class FundsHealthSnapshotDbTest {
  @Autowired FundsHealthImpl health;
  @Autowired FundsHealth api;
  @Autowired FundTxService funds;
  @Autowired WalletOps wallet;
  @Autowired Wallets wallets;
  @Autowired Customers customers;
  @Autowired PlatformTransactionManager txm;

  static final Audit.Actor ACTOR = new Audit.Actor(Audit.ActorType.CUSTOMER, 1L, "客户");
  final ExecutorService other = Executors.newSingleThreadExecutor();

  @AfterEach
  void tearDown() {
    health.betweenReads = () -> {};
    other.shutdownNow();
  }

  private long customerWith100() {
    String email = "snap-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12) + "@example.test";
    long c = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "快照客户",
        null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 16, 2, 0)));
    new TransactionTemplate(txm).executeWithoutResult(s -> {
      wallets.createBoth(c);
      FundTx dep = funds.createInTx(NewFundTx.of(FundTxType.DEPOSIT).customer(c).amount(new BigDecimal("100.00"))
          .request("CUSTOMER", c, "snap-" + UUID.randomUUID()).actor(ACTOR));
      wallet.credit(c, Wallets.MAIN, new BigDecimal("100.00"), dep.id());
    });
    return c;
  }

  /** 另一个连接上的一笔真冻结：建钱包→MT5 划转单（进 FROZEN 规则）+ WalletOps.freeze，同一事务提交 */
  private void freezeElsewhere(long c) throws Exception {
    other.submit(() -> new TransactionTemplate(txm).executeWithoutResult(s -> {
      FundTx t = funds.createInTx(NewFundTx.of(FundTxType.WALLET_TO_MT5).customer(c).login(80000001L).amount(new BigDecimal("30.00"))
          .walletKind(Wallets.MAIN).request("CUSTOMER", c, "snap-" + UUID.randomUUID()).actor(ACTOR));
      assertThat(FundsHealth.FROZEN.stream().anyMatch(r -> r.type() == FundTxType.WALLET_TO_MT5 && r.statuses().contains(t.status())))
          .as("划转单刚建好的状态要在冻结规则里，否则这个用例测不到冻结").isTrue();
      wallet.freeze(c, Wallets.MAIN, new BigDecimal("30.00"), t.id());
    })).get(30, TimeUnit.SECONDS);
  }

  @Test
  @DisplayName("#113 B283 核对读完冻着钱的单子、读钱包之前别的连接提交一笔冻结 30：同一快照，不报对不上；提交后再核也对得上（冻结 30 = 单子 30）")
  void freezeBetweenReadsIsNotAMismatch() throws Exception {
    long c = customerWith100();
    assertThat(api.checkCustomer(c).mismatchCount()).isZero();

    AtomicInteger hooked = new AtomicInteger();
    health.betweenReads = () -> {
      if (hooked.getAndIncrement() > 0) return;
      try {
        freezeElsewhere(c);
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    };
    FundsHealth.WalletCheck during = api.checkCustomer(c);
    assertThat(hooked.get()).as("钩子跑过、冻结确实在两段读之间提交").isEqualTo(1);
    assertThat(during.mismatches()).as("两段读看同一个快照：不出假的 FROZEN 对不上").isEmpty();
    assertThat(during.mismatchCount()).isZero();
    assertThat(during.wallets()).isEqualTo(2);

    health.betweenReads = () -> {};
    FundsHealth.WalletCheck after = api.checkCustomer(c);
    assertThat(after.mismatchCount()).as("冻结提交后再核：钱包冻结 30、划转单 30，对得上").isZero();
  }
}
