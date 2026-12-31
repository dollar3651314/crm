package app.crm.funds.withdraw;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.arch.TestRows;
import app.crm.common.dispatch.AfterCommitDispatcher;
import app.crm.customer.api.Customers;
import app.crm.funds.api.Wallets;
import app.crm.payment.fake.FakeTopUp;
import app.crm.testsupport.DispatchIdle;
import com.zaxxer.hikari.HikariDataSource;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * crm-async-dispatch#1（#273 审查 🟡1）：10 个出金同时审批通过、TopUP 又慢的时候，连接池不再被占满卡死。
 *
 * <p>以前（#274 实测）：提交后回调里同一线程发 TopUP，发的整段时间都占着审批那条连接，写结果还要再借一条；池 10 条，10 个同时 → 9 个等连接超时。
 * 现在提交后只交给发送线程（3 个），审批请求马上返回、还连接；发送线程发 HTTP 时不占连接。
 *
 * <p>只建客户、钱包行（不记流水）和出金单本身，直接调审批通过的处理（{@link WithdrawalPayoutService#approved}，审批中心通过事务里就是调它），
 * 不建审批单；类结束整类删（{@link TestRows.CleanupAfterClass}）。等连接超时调成 3 秒，卡住的话很快就红。假 TopUP 用闩锁把发提现卡住（不 sleep）。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-async-dispatch-pool", "spring.datasource.hikari.connection-timeout=3000"})
@ActiveProfiles("test")
@ExtendWith(TestRows.CleanupAfterClass.class)
class AsyncDispatchPoolDbTest {
  static final String TRON_ADDRESS = "Tvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv";
  static final FakeTopUp TOPUP = new FakeTopUp("dispatch-pool-key", "dispatch-pool-secret");
  static final int N = 10;

  static {
    TOPUP.start();
  }

  @DynamicPropertySource
  static void topup(DynamicPropertyRegistry r) {
    r.add("crm.payment.topup.url", TOPUP::baseUrl);
    r.add("crm.payment.topup.key", () -> "dispatch-pool-key");
    r.add("crm.payment.topup.secret", () -> "dispatch-pool-secret");
  }

  @Autowired WithdrawalPayoutService service;
  @Autowired Customers customers;
  @Autowired Wallets wallets;
  @Autowired JdbcTemplate jdbc;
  @Autowired PlatformTransactionManager txm;
  @Autowired AfterCommitDispatcher dispatcher;
  @Autowired DataSource ds;
  @Autowired Environment env;

  final long[] cust = new long[N];
  final long[] ids = new long[N];

  @BeforeEach
  void setUp() {
    TOPUP.reset();
    LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
    for (int i = 0; i < N; i++) {
      String email = "dispatch-pool-" + i + "-" + System.nanoTime() + "@example.test";
      cust[i] = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "并发审批", null, null, "自然流量", null,
          "127.0.0.1", LocalDateTime.of(2026, 12, 30, 2, 0)));
      wallets.createBoth(cust[i]);
      String no = "WDP" + System.nanoTime();
      jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, to_chain, to_address, created_at, updated_at)"
          + " VALUES (?, 'WITHDRAW', 'PENDING', ?, 10.00, 'MAIN', 'TRC20', ?, ?, ?)", no, cust[i], TRON_ADDRESS, now, now);
      ids[i] = jdbc.queryForObject("SELECT id FROM fund_tx WHERE tx_no=?", Long.class, no);
    }
  }

  @AfterEach
  void tearDown() throws Exception {
    CountDownLatch h = TOPUP.withdrawHold;
    TOPUP.withdrawHold = null;
    if (h != null) h.countDown();
    DispatchIdle.await(dispatcher);
    // 付款中的单留下会被别的类的扫描捡走：本类造的一律改成终态，类结束整类删
    for (long id : ids) jdbc.update("UPDATE fund_tx SET status='DONE' WHERE id=?", id);
  }

  HikariDataSource hikari() {
    Object t = org.springframework.aop.framework.AopProxyUtils.getSingletonTarget(ds);
    return (HikariDataSource) (t != null ? t : ds);
  }

  /** 审批通过（同审批中心通过事务：第一步锁客户行，再交给出金的处理）；{@code extra} 在同一事务里、审批之后跑 */
  void approve(int i, Runnable extra) {
    new TransactionTemplate(txm).executeWithoutResult(s -> {
      customers.lockForUpdate(cust[i]);
      service.approved(ids[i], cust[i], "PENDING", 1L, "并发审批", false);
      extra.run();
    });
  }

  long withPayoutNo() {
    long n = 0;
    for (long id : ids) {
      if (jdbc.queryForObject("SELECT payout_no FROM fund_tx WHERE id=?", String.class, id) != null) n++;
    }
    return n;
  }

  @Test
  @DisplayName("10 个出金同时审批通过、TopUP 卡着不回：10 个审批都在 TopUP 回来之前返回成功（池 10 条、等连接 3 秒），发送线程发 HTTP 时不占连接；放开后 10 笔都发出、每笔一次")
  void tenConcurrentApprovalsDoNotStarve() throws Exception {
    assertThat(hikari().getMaximumPoolSize()).isEqualTo(10);
    CountDownLatch hold = new CountDownLatch(1);
    TOPUP.withdrawHold = hold;
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService ex = Executors.newFixedThreadPool(N);
    try {
      List<Future<String>> fs = new ArrayList<>();
      for (int i = 0; i < N; i++) {
        int k = i;
        fs.add(ex.submit(() -> {
          start.await(10, TimeUnit.SECONDS);
          try {
            approve(k, () -> { });
            return "ok";
          } catch (RuntimeException e) {
            return e.getClass().getSimpleName();
          }
        }));
      }
      start.countDown();
      List<String> out = new ArrayList<>();
      for (Future<String> f : fs) out.add(f.get(20, TimeUnit.SECONDS));
      assertThat(out).as("10 个审批都在 TopUP 回来之前返回").containsOnly("ok").hasSize(N);
      assertThat(TOPUP.withdrawEntered.tryAcquire(3, 20, TimeUnit.SECONDS)).as("3 个发送线程正卡在 TopUP 上").isTrue();
      assertThat(hikari().getHikariPoolMXBean().getActiveConnections()).as("发 HTTP 时不占连接（审批的连接都还了）").isZero();
      assertThat(withPayoutNo()).isZero();
    } finally {
      ex.shutdownNow();
    }
    hold.countDown();
    DispatchIdle.await(dispatcher);
    assertThat(withPayoutNo()).isEqualTo(N);
    assertThat(TOPUP.created.get()).as("每笔只发一次").isEqualTo(N);
  }

  @Test
  @DisplayName("#274 审查 🟡2 的测量：10 个同时审批、每个还带一个\"另开事务写一句\"的提交后通知回调（同 IB / 返佣通知，只写库的回调这次不改）——"
      + "记下通知、当场发送各失败几个；钱的部分照样安全：10 个审批都成功提交，没当场发出的由补发扫描补齐，每笔只发一次")
  void withNoticeCallbacks() throws Exception {
    measure(null, "同时开始");
  }

  @Test
  @DisplayName("#274 审查 🟡2 的测量（续）：通知回调用闩锁凑到同一刻再借连接（最坏情况）——同样记数；钱的部分照样安全")
  void noticeCallbacksAllAtOnce() throws Exception {
    measure(new CyclicBarrier(N), "回调凑到同一刻");
  }

  void measure(CyclicBarrier together, String label) throws Exception {
    AtomicInteger noticeFail = new AtomicInteger();
    long t0 = System.nanoTime();
    List<String> out = runConcurrent(i -> approve(i, () -> notice(together, noticeFail)));
    long ms = (System.nanoTime() - t0) / 1_000_000;
    DispatchIdle.await(dispatcher);
    long sent = withPayoutNo();
    long paying = 0;
    for (long id : ids) {
      if ("PAYING".equals(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id=?", String.class, id))) paying++;
    }
    // 数据写进 PR 正文（#274 审查 🟡2 要求测一次）
    System.out.println("EXP " + label + "：审批 " + out + "，通知等连接超时 " + noticeFail.get() + " / " + N + "，用时 " + ms + "ms，发送线程当场发出 " + sent + " / " + N);
    assertThat(out).as("审批调用本身都成功（提交后回调的异常不往外抛）").containsOnly("ok").hasSize(N);
    assertThat(paying).as("10 张都已审批通过（付款中）").isEqualTo(N);
    // 当场没发出的（发送线程抢占时也借不到连接）：补发扫描按库里状态补齐（把进付款中的时刻、抢占时刻都拨到 5 分钟前；发到一半借不到连接的，抢占可能没清）
    // crm-async-dispatch#3：补发认进付款中的时刻 paying_since_utc（V75），不再认 updated_at
    jdbc.update("UPDATE fund_tx SET paying_since_utc = paying_since_utc - INTERVAL 5 MINUTE, dispatch_at_utc = dispatch_at_utc - INTERVAL 5 MINUTE WHERE id IN ("
        + String.join(",", java.util.Arrays.stream(ids).mapToObj(String::valueOf).toList()) + ") AND payout_no IS NULL");
    assertThat(service.redispatchRound()).isEqualTo(N - sent);
    assertThat(withPayoutNo()).isEqualTo(N);
    assertThat(TOPUP.created.get()).as("每笔只发一次").isEqualTo(N);
  }

  /** 同通知监听：提交后另开事务写一句；{@code together} 非空时先凑齐再写 */
  void notice(CyclicBarrier together, AtomicInteger fail) {
    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
      @Override
      public void afterCommit() {
        try {
          if (together != null) together.await(10, TimeUnit.SECONDS);
          TransactionTemplate own = new TransactionTemplate(txm);
          own.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
          own.executeWithoutResult(s -> jdbc.update("UPDATE customer SET id=id WHERE id=-1"));
        } catch (Exception e) {
          fail.incrementAndGet();
        }
      }
    });
  }

  interface Approve {
    void run(int i);
  }

  List<String> runConcurrent(Approve a) throws Exception {
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService ex = Executors.newFixedThreadPool(N);
    try {
      List<Future<String>> fs = new ArrayList<>();
      for (int i = 0; i < N; i++) {
        int k = i;
        fs.add(ex.submit(() -> {
          start.await(10, TimeUnit.SECONDS);
          try {
            a.run(k);
            return "ok";
          } catch (RuntimeException e) {
            return e.getClass().getSimpleName();
          }
        }));
      }
      start.countDown();
      List<String> out = new ArrayList<>();
      for (Future<String> f : fs) out.add(f.get(60, TimeUnit.SECONDS));
      return out;
    } finally {
      ex.shutdownNow();
    }
  }
}
