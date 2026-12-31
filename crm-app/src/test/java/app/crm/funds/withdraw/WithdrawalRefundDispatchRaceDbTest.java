package app.crm.funds.withdraw;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.admin.api.AdminContext;
import app.crm.arch.TestRows;
import app.crm.common.error.BizException;
import app.crm.customer.api.Customers;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import app.crm.payment.fake.FakeTopUp;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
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

/**
 * crm-async-dispatch#2（#276 审查 🟡4）：财务"退回钱包"和发送线程 / 补发扫描发 TopUP 同时到同一张出金单，结果只能是二选一——
 * 要么退回成功、TopUP 一个提现请求都没收到；要么发出去了、退回 409（正在发 / 当前状态不能退回）。
 *
 * <p>单子直接写成"付款中、没有付款编号、TopUP 状态失败（可以退回）"——现在的代码里付款中又没付款编号的单拿不到可以退回的 TopUP 状态（回调按付款编号找单），
 * 这里是把两条路放到同一张单上，证明它们在这一行上互斥，不依赖"现在凑不到这种单"。
 * 钱包的解冻换成不记流水的替身（只读回钱包）：流水是只增表，记了这个类造的客户和资金单就删不掉（LeftoverRowsGuard）；退回的其余部分（锁、条件更新、审计、通知）照真的走。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-refund-dispatch-race")
@ActiveProfiles("test")
@Import(WithdrawalRefundDispatchRaceDbTest.Config.class)
@ExtendWith(TestRows.CleanupAfterClass.class)
class WithdrawalRefundDispatchRaceDbTest {
  static final String TRON_ADDRESS = "Tvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv";
  static final FakeTopUp TOPUP = new FakeTopUp("refund-race-key", "refund-race-secret");

  static {
    TOPUP.start();
  }

  @DynamicPropertySource
  static void topup(DynamicPropertyRegistry r) {
    r.add("crm.payment.topup.url", TOPUP::baseUrl);
    r.add("crm.payment.topup.key", () -> "refund-race-key");
    r.add("crm.payment.topup.secret", () -> "refund-race-secret");
  }

  @TestConfiguration
  static class Config {
    /** 解冻不记流水（只读回钱包），其余照真的 */
    @Bean
    @Primary
    WalletOps noLedgerUnfreeze(@Qualifier("walletOpsImpl") WalletOps real) {
      return new WalletOps() {
        @Override public State credit(long c, String k, BigDecimal a, Long f) { return real.credit(c, k, a, f); }
        @Override public State freeze(long c, String k, BigDecimal a, Long f) { return real.freeze(c, k, a, f); }
        @Override public State unfreeze(long c, String k, BigDecimal a, Long f) { return real.read(c, k); }
        @Override public State settleFrozen(long c, String k, BigDecimal a, Long f) { return real.settleFrozen(c, k, a, f); }
        @Override public State claw(long c, String k, BigDecimal a, Long f) { return real.claw(c, k, a, f); }
        @Override public State debit(long c, String k, BigDecimal a, Long f) { return real.debit(c, k, a, f); }
        @Override public State read(long c, String k) { return real.read(c, k); }
      };
    }
  }

  @Autowired WithdrawalPayoutService service;
  @Autowired Customers customers;
  @Autowired Wallets wallets;
  @Autowired JdbcTemplate jdbc;

  long customerId;
  final List<Long> rows = new ArrayList<>();

  @BeforeEach
  void setUp() {
    TOPUP.reset();
    String email = "refund-race-" + System.nanoTime() + "@example.test";
    customerId = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "退回并发", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 31, 2, 0)));
    wallets.createBoth(customerId);
  }

  @AfterEach
  void tearDown() {
    CountDownLatch h = TOPUP.withdrawHold;
    TOPUP.withdrawHold = null;
    if (h != null) h.countDown();
    for (Long id : rows) jdbc.update("UPDATE fund_tx SET status='DONE' WHERE id=? AND status IN ('PAYING','PAYOUT_UNKNOWN')", id);
  }

  static AdminContext finance() {
    return new AdminContext(1, "财务", "finance@example.test", "sa", Set.of("KH-17", "ZJ-05"), "127.0.0.1", null, false, "ALL", Set.of());
  }

  /** 付款中、没有付款编号、TopUP 状态失败（可以退回）、5 分钟前转的付款中（补发扫描也会捡） */
  long payingRefundable() {
    String no = "WRR" + System.nanoTime();
    LocalDateTime at = LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5);
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, to_chain, to_address, payout_state, created_at, updated_at,"
        + " paying_since_utc) VALUES (?, 'WITHDRAW', 'PAYING', ?, 10.00, 'MAIN', 'TRC20', ?, 'FAILED', ?, ?, ?)", no, customerId, TRON_ADDRESS, at, at, at);
    long id = jdbc.queryForObject("SELECT id FROM fund_tx WHERE tx_no=?", Long.class, no);
    rows.add(id);
    return id;
  }

  long posts() {
    return TOPUP.requests.stream().filter("POST /api/v1/withdrawals"::equals).count();
  }

  String refund(long id) {
    try {
      service.refund(id, "并发退回", null, finance());
      return "OK";
    } catch (BizException e) {
      return e.code();
    }
  }

  Map<String, Object> row(long id) {
    return jdbc.queryForMap("SELECT status, payout_no, dispatch_at_utc FROM fund_tx WHERE id=?", id);
  }

  @Test
  @DisplayName("发送已过发前核对、HTTP 还在路上（TopUP 卡着）时财务点退回 → 409 WITHDRAW_SENDING，单子不变；放开后付款编号落库")
  void refundWhileSendingRejected() throws Exception {
    long id = payingRefundable();
    CountDownLatch hold = new CountDownLatch(1);
    TOPUP.withdrawHold = hold;
    ExecutorService ex = Executors.newSingleThreadExecutor();
    try {
      Future<Boolean> f = ex.submit(() -> service.sendPayout(id));
      assertThat(TOPUP.withdrawEntered.tryAcquire(20, TimeUnit.SECONDS)).isTrue();
      assertThat(refund(id)).isEqualTo("WITHDRAW_SENDING");
      assertThat(row(id).get("status")).isEqualTo("PAYING");
      hold.countDown();
      assertThat(f.get(30, TimeUnit.SECONDS)).isTrue();
    } finally {
      ex.shutdownNow();
    }
    assertThat(row(id).get("payout_no")).isNotNull();
    assertThat(posts()).isEqualTo(1);
  }

  @Test
  @DisplayName("先退回、后到的发送：抢不到（已不是付款中），TopUP 一个请求都没有")
  void refundFirstThenNoSend() {
    long id = payingRefundable();
    assertThat(refund(id)).isEqualTo("OK");
    assertThat(service.sendPayout(id)).isFalse();
    assertThat(row(id).get("status")).isEqualTo("REFUNDED");
    assertThat(posts()).isZero();
  }

  @Test
  @DisplayName("退回和发送用闩锁同时放（10 轮）：每轮只能是二选一——退回成功且 TopUP 没收到请求，或者发出去了且退回 409")
  void concurrentOnlyOneWins() throws Exception {
    ExecutorService ex = Executors.newFixedThreadPool(2);
    int refunded = 0;
    int sent = 0;
    try {
      for (int round = 0; round < 10; round++) {
        long id = payingRefundable();
        long before = posts();
        CyclicBarrier together = new CyclicBarrier(2);
        Future<String> r = ex.submit(() -> {
          together.await(10, TimeUnit.SECONDS);
          return refund(id);
        });
        Future<Boolean> s = ex.submit(() -> {
          together.await(10, TimeUnit.SECONDS);
          return service.sendPayout(id);
        });
        String rr = r.get(30, TimeUnit.SECONDS);
        boolean ss = s.get(30, TimeUnit.SECONDS);
        Map<String, Object> row = row(id);
        long p = posts() - before;
        String what = "第 " + (round + 1) + " 轮：退回 " + rr + "，发送 " + ss + "，TopUP 请求 " + p + "，" + row;
        if ("OK".equals(rr)) {
          refunded++;
          assertThat(ss).as(what).isFalse();
          assertThat(p).as(what).isZero();
          assertThat(row.get("status")).as(what).isEqualTo("REFUNDED");
        } else {
          sent++;
          assertThat(rr).as(what).isIn("WITHDRAW_SENDING", "WITHDRAW_REFUND_BLOCKED");
          assertThat(ss).as(what).isTrue();
          assertThat(p).as(what).isEqualTo(1);
          assertThat(row.get("payout_no")).as(what).isNotNull();
        }
      }
    } finally {
      ex.shutdownNow();
    }
    System.out.println("EXP 退回和发送同时：退回赢 " + refunded + " 轮，发送赢 " + sent + " 轮");
  }
}
