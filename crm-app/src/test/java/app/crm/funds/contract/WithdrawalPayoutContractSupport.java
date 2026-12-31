package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.approval.api.ApprovalCenter;
import app.crm.common.dispatch.AfterCommitDispatcher;
import app.crm.approval.api.Reviewer;
import app.crm.customer.api.Customers;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import app.crm.funds.api.WithdrawalPayoutOps;
import app.crm.payment.deposit.TopUpCallbackService;
import app.crm.payment.fake.FakeTopUp;
import app.crm.testsupport.DispatchIdle;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 契约 C 的公共部分（第 4 批 B4-1，我方写，外包原样放进仓库、不许改）。
 *
 * <p>TopUP 用假 TopUP（{@link FakeTopUp}）的<b>真 HTTP</b>：crm 发付款、按付款编号查都真的打到它的端口上（真签名、真 {@code Idempotency-Key}）；
 * 假 TopUP 已有的行为一个字没改，只用它公开的测试手柄（{@code moveWithdrawal}、{@code withdrawals}）推 TopUP 那边的状态。
 * 回调走现有入口 {@link TopUpCallbackService#handle}（Q4 A：出金和入金共用，按 type 分）。
 *
 * <p>测试上下文里换掉一样（{@link Config}，{@code @Primary}）：{@link WalletOps} → {@link CountingWalletOps}，原样转给契约 A 的实现，
 * 只多记"给哪个客户调过几次 settleFrozen / unfreeze"，用来证明"只结算一次""不退钱"。
 * 审批：直接调审批中心（领取 → 通过），审批人是一位有 SP-01、SP-05 的员工，和客户无关。
 * 每个用例用新客户（流水只增不删，不清表），只看这个客户的单子、流水。
 *
 * <p>上下文的注解（{@code @SpringBootTest} 带自己的 {@code crm.ops.token-file}、{@code @ActiveProfiles}、{@code @Import}）放在这里、和
 * {@code @DynamicPropertySource} 同一个类（和 PortalTestSupport、AdminTestSupport 一样）：{@code OpsTokenFileIsolationTest} 按文件查"会另起上下文的类写了自己的令牌文件"。
 */
@SpringBootTest(properties = {
    "crm.withdraw.payout-query-ms=3600000", "crm.withdraw.payout-query-initial-delay-ms=3600000",
    "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-withdrawal-payout-c"})
@ActiveProfiles("test")
@Import(WithdrawalPayoutContractSupport.Config.class)
abstract class WithdrawalPayoutContractSupport {
  static final String MAIN = Wallets.MAIN;
  /** 格式对的 TRC20 地址（T + 33 位 base58，和假 TopUP 的格式检查一致；不是真的链上地址） */
  static final String TRON_ADDRESS = "Tvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv";
  static final FakeTopUp TOPUP = new FakeTopUp("contract-c-key", "contract-c-secret");

  static {
    TOPUP.start();
  }

  @DynamicPropertySource
  static void topup(DynamicPropertyRegistry r) {
    r.add("crm.payment.topup.url", TOPUP::baseUrl);
    r.add("crm.payment.topup.key", () -> "contract-c-key");
    r.add("crm.payment.topup.secret", () -> "contract-c-secret");
  }

  @Autowired
  WithdrawalPayoutOps ops;
  @Autowired
  AfterCommitDispatcher dispatcher;
  @Autowired
  WalletOps wallet;
  @Autowired
  Wallets wallets;
  @Autowired
  Customers customers;
  @Autowired
  ApprovalCenter center;
  @Autowired
  TopUpCallbackService callbacks;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PlatformTransactionManager txm;
  @Autowired
  CountingWalletOps counting;

  @BeforeEach
  void resetTopUp() {
    TOPUP.reset();
  }

  @TestConfiguration
  static class Config {
    @Bean
    @Primary
    CountingWalletOps countingWalletOps(@Qualifier("walletOpsImpl") WalletOps real) {
      return new CountingWalletOps(real);
    }
  }

  /** 原样转给契约 A 的实现；只数 settleFrozen、unfreeze 的调用（成功、被拒都数） */
  static final class CountingWalletOps implements WalletOps {
    private final WalletOps real;
    private final Map<Long, AtomicInteger> settles = new ConcurrentHashMap<>();
    private final Map<Long, AtomicInteger> unfreezes = new ConcurrentHashMap<>();

    CountingWalletOps(WalletOps real) {
      this.real = real;
    }

    int settlesOf(long customerId) {
      return settles.getOrDefault(customerId, new AtomicInteger()).get();
    }

    int unfreezesOf(long customerId) {
      return unfreezes.getOrDefault(customerId, new AtomicInteger()).get();
    }

    @Override
    public State credit(long customerId, String kind, BigDecimal amount, Long fundTxId) {
      return real.credit(customerId, kind, amount, fundTxId);
    }

    @Override
    public State freeze(long customerId, String kind, BigDecimal amount, Long fundTxId) {
      return real.freeze(customerId, kind, amount, fundTxId);
    }

    @Override
    public State unfreeze(long customerId, String kind, BigDecimal amount, Long fundTxId) {
      unfreezes.computeIfAbsent(customerId, k -> new AtomicInteger()).incrementAndGet();
      return real.unfreeze(customerId, kind, amount, fundTxId);
    }

    @Override
    public State settleFrozen(long customerId, String kind, BigDecimal amount, Long fundTxId) {
      settles.computeIfAbsent(customerId, k -> new AtomicInteger()).incrementAndGet();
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
    return "wdr-c-" + UUID.randomUUID();
  }

  <T> T tx(Supplier<T> body) {
    T r = new TransactionTemplate(txm).execute(s -> body.get());
    DispatchIdle.await(dispatcher); // crm-async-dispatch#1：提交后交给发送线程的（审批通过发 TopUP）等它做完
    return r;
  }

  /** #177 方向 B：生产里调钱包写入口的事务第一步都先锁客户行（还欠款会写站内信，写入口断言本事务已锁客户行）；夹具照这样先锁再调 */
  <T> T txLocked(long customerId, Supplier<T> body) {
    T r = new TransactionTemplate(txm).execute(s -> {
      customers.lockForUpdate(customerId);
      return body.get();
    });
    DispatchIdle.await(dispatcher); // crm-async-dispatch#1
    return r;
  }

  /** 新客户，两个钱包；主钱包先入 main */
  long customer(String main) {
    String email = "wdrC" + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "出金契约",
        null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 18, 2, 0)));
    wallets.createBoth(id);
    if (m(main).signum() > 0) tx(() -> wallet.credit(id, MAIN, m(main), null));
    return id;
  }

  /** 审批人：一位在职员工（库里有这一行），有 SP-01（看审批中心）、SP-05（审出金），没关联客户号 */
  Reviewer reviewer() {
    String email = "wdrc-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10) + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at)"
        + " SELECT ?, ?, ?, id, 'ACTIVE', ?, ? FROM role ORDER BY id LIMIT 1", email, email, "出金契约审批人",
        "$2a$10$abcdefghijklmnopqrstuv", LocalDateTime.now());
    long id = jdbc.queryForObject("SELECT id FROM staff WHERE email_lc = ?", Long.class, email);
    return new Reviewer(id, "出金契约审批人", email, false, Set.of(Reviewer.VIEW_PERM, "SP-05"), null, "127.0.0.1");
  }

  /** 提交 → 领取 → 通过（规矩第 1、2 条）：返回通过之后的样子（付款中、已有付款编号，TopUP 那边已有这一笔） */
  WithdrawalPayoutOps.View paying(long customerId, String amount) {
    WithdrawalPayoutOps.View v = ops.submit(customerId, "TRC20", TRON_ADDRESS, m(amount), rid());
    long aid = ops.approvalId(v.id());
    Reviewer r = reviewer();
    tx(() -> center.claim(r, aid));
    long id = v.id();
    AtomicReference<Object> seen = new AtomicReference<>();
    tx(() -> {
      center.approve(r, aid);
      // crm-regression-fix-a#3（#273 审查 🟡5）：登记在发 TopUP 的回调之后，同一个提交后阶段排在它后面跑（外层事务的连接这时还绑在线程上）；
      // 另一个线程从连接池另拿一条连接读，只看得到已经提交的 → 回调还没跑完时付款编号就该落库了（以前跟着刚提交完的连接，回调全部跑完才落库）
      TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override
        public void afterCommit() {
          ExecutorService other = Executors.newSingleThreadExecutor();
          try {
            DispatchIdle.await(dispatcher); // crm-async-dispatch#1：发 TopUP 交给了发送线程，这里等它做完再看（审批请求的提交后阶段还没结束）
            seen.set(other.submit(() -> jdbc.queryForList("SELECT payout_no FROM fund_tx WHERE id=?", String.class, id)).get(20, TimeUnit.SECONDS));
          } catch (Exception e) {
            seen.set(e);
          } finally {
            other.shutdownNow();
          }
        }
      });
      return null;
    });
    v = ops.get(v.id());
    assertThat(v.status()).as("通过后：付款中").isEqualTo(WithdrawalPayoutOps.PAYING);
    assertThat(seen.get()).as("提交后回调还在跑时，别的连接已经看得到付款编号").isEqualTo(java.util.Arrays.asList(v.payoutNo()));
    assertThat(v.payoutNo()).as("通过的事务提交后同一线程已发 TopUP、记了付款编号").isNotNull();
    FakeTopUp.Withdrawal w = TOPUP.withdrawals.get(v.payoutNo());
    assertThat(w).as("TopUP 那边有这一笔（付款编号对得上）").isNotNull();
    assertThat(w.merchantRef).as("merchant_ref = 单号（Q5 A）").isEqualTo(v.txNo());
    assertThat(w.to).as("收款地址").isEqualTo(TRON_ADDRESS);
    assertThat(w.chain).as("TRC20 → tron").isEqualTo("tron");
    assertThat(w.amount).as("金额").isEqualByComparingTo(amount);
    return v;
  }

  // ------------------------------------------------------------------ 读数

  void assertWallet(long customerId, String balance, String frozen) {
    Map<String, Object> w = jdbc.queryForMap("SELECT balance, frozen, debt FROM wallet WHERE customer_id = ? AND kind = 'MAIN'", customerId);
    assertThat((BigDecimal) w.get("balance")).as("钱包余额").isEqualByComparingTo(balance);
    assertThat((BigDecimal) w.get("frozen")).as("钱包冻结").isEqualByComparingTo(frozen);
    assertThat((BigDecimal) w.get("debt")).as("钱包欠款").isEqualByComparingTo("0");
  }

  long walletId(long customerId) {
    return jdbc.queryForObject("SELECT id FROM wallet WHERE customer_id = ? AND kind = 'MAIN'", Long.class, customerId);
  }

  /** 这个客户主钱包的流水种类，按 id */
  List<String> ledgerKinds(long customerId) {
    return jdbc.queryForList("SELECT kind FROM wallet_ledger WHERE wallet_id = ? ORDER BY id", String.class, walletId(customerId));
  }

  /** 流水连成一条链，最后一条的 after 等于钱包当前值（同契约 A） */
  void assertLedgerChain(long customerId) {
    BigDecimal b = m("0"), f = m("0"), d = m("0");
    for (Map<String, Object> r : jdbc.queryForList("SELECT * FROM wallet_ledger WHERE wallet_id = ? ORDER BY id", walletId(customerId))) {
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

  /** TopUP 那边 merchant_ref = 这个单号的付款笔数（不重发） */
  long topupPayouts(String txNo) {
    return TOPUP.withdrawals.values().stream().filter(w -> txNo.equals(w.merchantRef)).count();
  }

  /** 把一个回调交给现有入口（规矩第 3 条）；入口不许往外抛 */
  void deliver(FakeTopUp.Callback cb) {
    callbacks.handle(cb.body(), cb.headers());
  }

  /** 并发跑：所有任务在闸门后同时放开；任何一个抛异常都算失败（规矩第 6 条） */
  static void race(List<Runnable> tasks) throws Exception {
    java.util.concurrent.CountDownLatch gate = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(tasks.size());
    try {
      List<java.util.concurrent.Future<?>> fs = new ArrayList<>();
      for (Runnable t : tasks) {
        fs.add(pool.submit(() -> {
          gate.await();
          t.run();
          return null;
        }));
      }
      gate.countDown();
      for (java.util.concurrent.Future<?> f : fs) f.get(60, java.util.concurrent.TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
  }
}
