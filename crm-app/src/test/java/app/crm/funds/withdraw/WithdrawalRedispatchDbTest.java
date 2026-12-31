package app.crm.funds.withdraw;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.arch.TestRows;
import app.crm.customer.api.Customers;
import app.crm.payment.api.TopUpPayout;
import app.crm.payment.fake.FakeTopUp;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * crm-async-dispatch#1：出金"付款中、没有付款编号、2 分钟没人在发"的补发扫描（{@link WithdrawalPayoutService#redispatchRound}）。
 *
 * <p>补的缺口（问题索引《资金》，今天就存在）：以前审批通过后在提交后回调里同一线程发 TopUP，进程在提交后、发 HTTP 前挂掉，这张单就一直停在付款中——
 * {@code queryRound} 没付款编号时只有 TG-1 上线（{@code crm.payment.topup.tg1}）才按单号查，{@code resendRound} 只捡待付款。现在发送交给发送线程，
 * 进程重启、队列满丢了的同样靠这个扫描补。
 *
 * <p>只插资金单本身（不建钱包、不走审批）：直接把单子写成"审批通过后还没发"的样子，用例结束整类删掉（{@link TestRows.CleanupAfterClass}）。
 * TopUP 用假 TopUP 的真 HTTP。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-withdrawal-redispatch")
@ActiveProfiles("test")
@ExtendWith(TestRows.CleanupAfterClass.class)
class WithdrawalRedispatchDbTest {
  static final String TRON_ADDRESS = "Tvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv";
  static final FakeTopUp TOPUP = new FakeTopUp("redispatch-key", "redispatch-secret");

  static {
    TOPUP.start();
  }

  @DynamicPropertySource
  static void topup(DynamicPropertyRegistry r) {
    r.add("crm.payment.topup.url", TOPUP::baseUrl);
    r.add("crm.payment.topup.key", () -> "redispatch-key");
    r.add("crm.payment.topup.secret", () -> "redispatch-secret");
  }

  @Autowired WithdrawalPayoutService service;
  @Autowired TopUpPayout topUp;
  @Autowired Customers customers;
  @Autowired JdbcTemplate jdbc;

  long customerId;
  final List<Long> rows = new ArrayList<>();

  @BeforeEach
  void setUp() {
    TOPUP.reset();
    String email = "redispatch-" + System.nanoTime() + "@example.test";
    customerId = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "补发", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 30, 2, 0)));
  }

  @AfterEach
  void tearDown() {
    jdbc.update("DELETE FROM restore_state");
    // 留下付款中的单会被别的类的扫描捡走（LeftoverRowsGuard 硬规则）：本用例造的单一律改成终态，类结束整类删
    for (Long id : rows) jdbc.update("UPDATE fund_tx SET status='DONE' WHERE id=?", id);
  }

  static LocalDateTime utcNow() {
    return LocalDateTime.now(ZoneOffset.UTC);
  }

  /** "审批通过、还没发出去"的出金单：付款中、没有付款编号；最后改动在 {@code minutesAgo} 分钟前 */
  long paying(int minutesAgo) {
    String no = "WDR" + System.nanoTime();
    LocalDateTime at = utcNow().minusMinutes(minutesAgo);
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, to_chain, to_address, created_at, updated_at)"
        + " VALUES (?, 'WITHDRAW', 'PAYING', ?, 100.00, 'MAIN', 'TRC20', ?, ?, ?)", no, customerId, TRON_ADDRESS, at, at);
    long id = jdbc.queryForObject("SELECT id FROM fund_tx WHERE tx_no=?", Long.class, no);
    rows.add(id);
    return id;
  }

  Map<String, Object> row(long id) {
    return jdbc.queryForMap("SELECT tx_no, status, payout_no, payout_attempt, dispatch_at_utc FROM fund_tx WHERE id=?", id);
  }

  long posts() {
    return TOPUP.requests.stream().filter("POST /api/v1/withdrawals"::equals).count();
  }

  @Test
  @DisplayName("缺口修复：提交后还没发进程就重启了（付款中、没有付款编号、3 分钟前通过）→ TG-1 没上线（按单号查不了）也补发一次，拿到付款编号、抢占清回空")
  void lostDispatchResentWithoutTg1() {
    assertThat(topUp.tg1Online()).as("前提：crm 这边 TG-1 关着，queryRound 不会按单号查").isFalse();
    long id = paying(3);
    assertThat(service.queryRound()).as("以前只有查询这一轮会碰付款中：没付款编号、TG-1 没上线就跳过（缺口）").isZero();
    assertThat(row(id).get("payout_no")).isNull();

    assertThat(service.redispatchRound()).isEqualTo(1);
    Map<String, Object> r = row(id);
    assertThat(r.get("payout_no")).isNotNull();
    assertThat(((Number) r.get("payout_attempt")).intValue()).isEqualTo(1);
    assertThat(r.get("dispatch_at_utc")).as("发完清回空").isNull();
    assertThat(TOPUP.withdrawals.get((String) r.get("payout_no")).merchantRef).isEqualTo(r.get("tx_no"));
    assertThat(posts()).isEqualTo(1);
    assertThat(service.redispatchRound()).as("有了付款编号不再补").isZero();
    assertThat(posts()).isEqualTo(1);
  }

  @Test
  @DisplayName("刚通过不到 2 分钟（发送线程还在排队）、别人 2 分钟内抢占着（正在发）：都不捡；抢占超过 2 分钟（发到一半进程挂了）的才再抢")
  void freshOrClaimedNotPicked() {
    long fresh = paying(0);
    long claimed = paying(5);
    jdbc.update("UPDATE fund_tx SET dispatch_at_utc=? WHERE id=?", utcNow().minusSeconds(30), claimed);
    long stale = paying(5);
    jdbc.update("UPDATE fund_tx SET dispatch_at_utc=? WHERE id=?", utcNow().minusMinutes(3), stale);

    assertThat(service.redispatchRound()).isEqualTo(1);
    assertThat(row(fresh).get("payout_no")).isNull();
    assertThat(row(claimed).get("payout_no")).isNull();
    assertThat(row(claimed).get("dispatch_at_utc")).as("别人的抢占不动").isNotNull();
    assertThat(row(stale).get("payout_no")).isNotNull();
    assertThat(posts()).isEqualTo(1);
  }

  @Test
  @DisplayName("发送线程到的时候别人刚抢占着（30 秒前，没过 2 分钟）：抢不到、不发、不动别人的抢占；超过 2 分钟的才能抢")
  void claimHeldByOtherNotSent() {
    long id = paying(5);
    java.time.LocalDateTime other = utcNow().minusSeconds(30).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
    jdbc.update("UPDATE fund_tx SET dispatch_at_utc=? WHERE id=?", other, id);
    assertThat(service.sendPayout(id)).isFalse();
    assertThat(TOPUP.requests).isEmpty();
    assertThat(row(id).get("dispatch_at_utc")).isEqualTo(other);
    jdbc.update("UPDATE fund_tx SET dispatch_at_utc=? WHERE id=?", utcNow().minusMinutes(3), id);
    assertThat(service.sendPayout(id)).isTrue();
    assertThat(posts()).isEqualTo(1);
  }

  @Test
  @DisplayName("发到一半进程挂了、TG-1 没上线：补发用同一个 Idempotency-Key（次数只在拿到结果后才写），TopUP 回第一次的结果——只有一笔、付款编号就是第一次那笔")
  void midFlightCrashSameKeyNoSecondPayout() {
    long id = paying(5);
    String txNo = (String) row(id).get("tx_no");
    // 第一次已经发到 TopUP（Key = 单号-1），crm 还没来得及记结果进程就挂了：库里次数、付款编号都还是空，抢占停在 5 分钟前
    TopUpPayout.PayoutResponse first = topUp.payout("TRC20", TRON_ADDRESS, new BigDecimal("100.00"), String.valueOf(customerId), txNo, txNo + "-1");
    assertThat(first.ok()).isTrue();
    jdbc.update("UPDATE fund_tx SET dispatch_at_utc=? WHERE id=?", utcNow().minusMinutes(5), id);

    assertThat(service.redispatchRound()).isEqualTo(1);
    assertThat(row(id).get("payout_no")).isEqualTo(first.withdrawalNo());
    assertThat(TOPUP.created.get()).as("TopUP 只建了一笔").isEqualTo(1);
    assertThat(TOPUP.withdrawals).hasSize(1);
  }

  @Test
  @DisplayName("两边都发出去、TopUP 回 409（TG-1 上线后商户单号永久唯一）→ 按单号查回原单、金额地址链对得上才认：付款编号是第一次那笔，TopUP 只有一笔")
  void bothSentTopUp409QueryBack() {
    TOPUP.tg1 = true;
    long id = paying(5);
    String txNo = (String) row(id).get("tx_no");
    // 第一次那笔已在 TopUP（比如 24 小时后 Key 已失效、或次数已记成 1 → 这次 Key 是 单号-2，和第一次不同）
    FakeTopUp.Withdrawal w = TOPUP.addWithdrawal("tron", TRON_ADDRESS, new BigDecimal("100.00"), txNo);
    jdbc.update("UPDATE fund_tx SET payout_attempt=1, dispatch_at_utc=? WHERE id=?", utcNow().minusMinutes(5), id);

    assertThat(service.redispatchRound()).isEqualTo(1);
    Map<String, Object> r = row(id);
    assertThat(r.get("payout_no")).isEqualTo(w.no);
    assertThat(((Number) r.get("payout_attempt")).intValue()).isEqualTo(2);
    assertThat(TOPUP.withdrawals).hasSize(1);
    assertThat(TOPUP.requests).contains("POST /api/v1/withdrawals", "GET /api/v1/withdrawals");
  }

  @Test
  @DisplayName("反例：恢复数据待确认（restore.pending）时整轮不捡，TopUP 一个请求都没有")
  void restorePendingNotPicked() {
    long id = paying(5);
    jdbc.update("DELETE FROM restore_state");
    jdbc.update("INSERT INTO restore_state (id, pending, restored_at_utc) VALUES (1, 1, UTC_TIMESTAMP(3))");
    assertThat(service.redispatchRound()).isZero();
    assertThat(row(id).get("payout_no")).isNull();
    assertThat(row(id).get("dispatch_at_utc")).isNull();
    assertThat(TOPUP.requests).isEmpty();
  }

  @Test
  @DisplayName("反例：标了\"恢复核对\"（restore_check = PENDING_CHECK，等 B7-4 确认后按顺序发）的单不捡；挂起中的也不捡")
  void restoreCheckOrSuspendedNotPicked() {
    long check = paying(5);
    jdbc.update("UPDATE fund_tx SET restore_check='PENDING_CHECK' WHERE id=?", check);
    long held = paying(5);
    jdbc.update("INSERT INTO payout_suspend (fund_tx_id, reason, added_at_utc) VALUES (?, 'RISK', UTC_TIMESTAMP(3))", held);
    try {
      assertThat(service.redispatchRound()).isZero();
      assertThat(row(check).get("payout_no")).isNull();
      assertThat(row(held).get("payout_no")).isNull();
      assertThat(TOPUP.requests).isEmpty();
    } finally {
      jdbc.update("DELETE FROM payout_suspend WHERE fund_tx_id=?", held);
      jdbc.update("UPDATE fund_tx SET restore_check='NONE' WHERE id=?", check);
    }
  }

  @Test
  @DisplayName("#276 审查 🔴1（探针正式化）：发到一半进程挂了、25 小时后才补发——TopUP 的防重记录已过期，同一个 Key 会再付一笔；"
      + "所以超过 23 小时不补发、转付款状态不明（发送中断超过 24 小时，转人工核对），TopUP 只有第一次那 1 笔；22 小时的照常补")
  void crashOver24hNotResentGoesUnknown() {
    long id = paying(25 * 60);
    String txNo = (String) row(id).get("tx_no");
    TopUpPayout.PayoutResponse first = topUp.payout("TRC20", TRON_ADDRESS, new BigDecimal("100.00"), String.valueOf(customerId), txNo, txNo + "-1");
    assertThat(first.ok()).isTrue();
    TOPUP.ageIdempotency(java.time.Duration.ofHours(25)); // 第一次发生在 25 小时前：TopUP 那边的防重记录已过期
    jdbc.update("UPDATE fund_tx SET dispatch_at_utc=? WHERE id=?", utcNow().minusHours(25), id);
    long recent = paying(22 * 60);

    assertThat(service.redispatchRound()).as("只补 22 小时那张").isEqualTo(1);
    Map<String, Object> r = jdbc.queryForMap("SELECT status, payout_state, payout_no, payout_attempt, reason, unknown_at_utc FROM fund_tx WHERE id=?", id);
    assertThat(r.get("status")).isEqualTo("PAYOUT_UNKNOWN");
    assertThat(r.get("payout_state")).isEqualTo("UNKNOWN");
    assertThat(r.get("payout_no")).isNull();
    assertThat(r.get("payout_attempt")).as("没有新发，次数不动").isNull();
    assertThat(r.get("reason")).isEqualTo("发送中断超过 24 小时，转人工核对");
    assertThat(r.get("unknown_at_utc")).isNotNull();
    assertThat(TOPUP.withdrawals.values().stream().filter(w -> txNo.equals(w.merchantRef)).count()).as("这张单在 TopUP 只有第一次那 1 笔").isEqualTo(1);
    assertThat(row(recent).get("payout_no")).as("22 小时的照常补发").isNotNull();
    assertThat(posts()).isEqualTo(2);
    assertThat(service.redispatchRound()).as("转了状态不明后不再碰").isZero();
    assertThat(posts()).isEqualTo(2);
  }

  @Test
  @DisplayName("🔴1 反例：别人 2 分钟内正抢占着的超龄单不转状态不明（它在发，等它的结果）；抢占过期后才转")
  void expiredButClaimedNotConverted() {
    long id = paying(25 * 60);
    jdbc.update("UPDATE fund_tx SET dispatch_at_utc=? WHERE id=?", utcNow().minusSeconds(30), id);
    assertThat(service.redispatchRound()).isZero();
    assertThat(row(id).get("status")).isEqualTo("PAYING");
    jdbc.update("UPDATE fund_tx SET dispatch_at_utc=? WHERE id=?", utcNow().minusMinutes(3), id);
    assertThat(service.redispatchRound()).isZero();
    assertThat(row(id).get("status")).isEqualTo("PAYOUT_UNKNOWN");
    assertThat(TOPUP.requests).isEmpty();
  }

  @Test
  @DisplayName("#276 审查 🟡1：自己的抢占过期、被别人接手（发 HTTP 期间改成别人的抢占时刻）→ 自己发完清抢占时只清自己那一次，别人的抢占时刻不变")
  void clearOnlyOwnClaim() throws Exception {
    long id = paying(5);
    java.util.concurrent.CountDownLatch hold = new java.util.concurrent.CountDownLatch(1);
    TOPUP.withdrawHold = hold;
    ExecutorService ex = Executors.newSingleThreadExecutor();
    try {
      Future<Boolean> f = ex.submit(() -> service.sendPayout(id));
      assertThat(TOPUP.withdrawEntered.tryAcquire(20, TimeUnit.SECONDS)).as("已经发到 TopUP、卡着").isTrue();
      LocalDateTime other = utcNow().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).plusSeconds(1);
      jdbc.update("UPDATE fund_tx SET dispatch_at_utc=? WHERE id=?", other, id);
      hold.countDown();
      assertThat(f.get(30, TimeUnit.SECONDS)).isTrue();
      assertThat(row(id).get("dispatch_at_utc")).as("别人的抢占时刻保持不变").isEqualTo(other);
    } finally {
      TOPUP.withdrawHold = null;
      ex.shutdownNow();
    }
  }

  @Test
  @DisplayName("#276 审查 🟡4：抢占之后、发 HTTP 之前单子被别的路径改了（这里模拟成已退回）→ 发前加锁再核对不过，不发；抢占清掉")
  void recheckBeforeSendStopsChangedOrder() {
    long id = paying(5);
    service.beforeRecheckForTest(() -> jdbc.update("UPDATE fund_tx SET status='REFUNDED' WHERE id=?", id));
    try {
      assertThat(service.sendPayout(id)).isFalse();
    } finally {
      service.beforeRecheckForTest(null);
    }
    assertThat(TOPUP.requests).isEmpty();
    assertThat(row(id).get("dispatch_at_utc")).isNull();
  }

  @Test
  @DisplayName("#276 审查 🟡4（续）：抢占之后自己的抢占被别人接手（过期后别人抢了）→ 发前核对不过，不发、不动别人的抢占")
  void recheckBeforeSendStopsWhenClaimTaken() {
    long id = paying(5);
    LocalDateTime other = utcNow().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).plusSeconds(1);
    service.beforeRecheckForTest(() -> jdbc.update("UPDATE fund_tx SET dispatch_at_utc=? WHERE id=?", other, id));
    try {
      assertThat(service.sendPayout(id)).isFalse();
    } finally {
      service.beforeRecheckForTest(null);
    }
    assertThat(TOPUP.requests).isEmpty();
    assertThat(row(id).get("dispatch_at_utc")).isEqualTo(other);
  }

  @Test
  @DisplayName("两个扫描同时到同一单（闩锁一起放）：条件更新抢占只让一个发，TopUP 只收到一次")
  void concurrentClaimOnlyOnce() throws Exception {
    long id = paying(5);
    CyclicBarrier together = new CyclicBarrier(2);
    ExecutorService ex = Executors.newFixedThreadPool(2);
    try {
      List<Future<Integer>> fs = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        fs.add(ex.submit(() -> {
          together.await(10, TimeUnit.SECONDS);
          return service.redispatchRound();
        }));
      }
      int sum = 0;
      for (Future<Integer> f : fs) sum += f.get(30, TimeUnit.SECONDS);
      assertThat(sum).isEqualTo(1);
    } finally {
      ex.shutdownNow();
    }
    assertThat(row(id).get("payout_no")).isNotNull();
    assertThat(posts()).isEqualTo(1);
    assertThat(TOPUP.created.get()).isEqualTo(1);
  }
}
