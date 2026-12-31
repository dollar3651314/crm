package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.approval.api.Reviewer;
import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.funds.api.WithdrawalPayoutOps;
import app.crm.funds.api.WithdrawalSuspendOps;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import app.crm.testsupport.DispatchIdle;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 契约 D 的公共部分（第 4 批 B4-6，我方写，外包原样放进仓库、不许改）。
 *
 * <p>沿用契约 C 的上下文（继承 {@link WithdrawalPayoutContractSupport}：同一套 {@code @SpringBootTest} 属性，不另起 Spring 上下文）、
 * 同一个假 TopUP（{@code FakeTopUp} 真 HTTP，已有行为一个字没改，只用公开手柄：{@code available} 调商户余额让 TopUP 回"商户余额不足"、
 * {@code loseWithdrawReply} 让回应丢掉、{@code moveWithdrawal} 推状态、{@code withdrawals} 数受理了几笔）、同一个只多记次数的 {@code CountingWalletOps}。
 *
 * <p><b>前置条件</b>（{@link #scheduledResendOffInTestProfile}）：测试 profile（{@code application-test.yml}）里出金待付款的定时重发
 * {@code crm.withdraw.payout-retry-ms}、{@code payout-retry-initial-delay-ms} 都是 1 小时（和 {@code payout-query-ms} 一样）。
 * 否则别的测试类起的上下文每分钟在后台把这里的待付款单发到它们自己的 TopUP 地址上，用例结果不确定。
 *
 * <p>并发用例的闸门（{@link #awaitQueued}）：用迁移账号另开连接查 {@code performance_schema.data_lock_waits}（同 {@link WalletGate}），
 * 等对手都排到锁上再放开，不靠睡固定时间。
 */
abstract class WithdrawalSuspendContractSupport extends WithdrawalPayoutContractSupport {
  static final String WAIT_PAYMENT = WithdrawalSuspendOps.WAIT_PAYMENT;
  static final String WITHDRAWN = WithdrawalSuspendOps.WITHDRAWN;
  static final BigDecimal TOPUP_NORMAL = new BigDecimal("100000");
  static final Audit.Actor SYSTEM = Audit.Actor.system();
  static final String IP = "127.0.0.1";

  @Autowired
  WithdrawalSuspendOps suspend;
  @Autowired
  Environment env;

  @BeforeAll
  static void scheduledResendOffInTestProfile() {
    YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
    yaml.setResources(new ClassPathResource("application-test.yml"));
    Properties p = yaml.getObject();
    assertThat(p).as("application-test.yml").isNotNull();
    assertThat(p.getProperty("crm.withdraw.payout-retry-ms"))
        .as("前置条件：测试 profile 里出金待付款定时重发不自己跑（crm.withdraw.payout-retry-ms = 3600000），否则别的上下文会在后台发这里的单")
        .isEqualTo("3600000");
    assertThat(p.getProperty("crm.withdraw.payout-retry-initial-delay-ms"))
        .as("前置条件：crm.withdraw.payout-retry-initial-delay-ms = 3600000")
        .isEqualTo("3600000");
  }

  // ------------------------------------------------------------------ 造数据

  /**
   * 提交 → 领取 → 通过，TopUP 回"商户余额不足"（白名单，R-05-13）→ 待付款；返回之前把 TopUP 的商户余额恢复正常。
   * 之后谁再发，TopUP 都会受理（{@link #accepted} 数得到）。
   */
  WithdrawalPayoutOps.View waitPayment(long customerId, String amount) {
    TOPUP.available = BigDecimal.ZERO;
    try {
      WithdrawalPayoutOps.View v = ops.submit(customerId, "TRC20", TRON_ADDRESS, m(amount), rid());
      long aid = ops.approvalId(v.id());
      Reviewer r = reviewer();
      tx(() -> center.claim(r, aid));
      tx(() -> {
        center.approve(r, aid);
        return null;
      });
      v = ops.get(v.id());
      assertThat(v.status()).as("TopUP 回商户余额不足 → 待付款").isEqualTo(WAIT_PAYMENT);
      assertThat(v.payoutNo()).as("没受理，没有付款编号").isNull();
      assertThat(accepted(v)).as("TopUP 没受理").isZero();
      return v;
    } finally {
      TOPUP.available = TOPUP_NORMAL;
    }
  }

  /** 待付款，再挂一个原因（在一个事务里加） */
  WithdrawalPayoutOps.View suspendedWaiting(long customerId, String amount, String reason) {
    WithdrawalPayoutOps.View v = waitPayment(customerId, amount);
    assertThat(tx(() -> suspend.add(v.id(), reason, SYSTEM))).as("待付款能挂起").isTrue();
    assertSuspended(v.id(), reason);
    return v;
  }

  /** 扣回（在一个事务里）：造欠款 */
  void claw(long customerId, String amount) {
    tx(() -> wallet.claw(customerId, MAIN, m(amount), null));
  }

  // ------------------------------------------------------------------ 读数

  /** TopUP 受理了这张单几笔（merchant_ref = 单号，真 HTTP 进来、通过了余额检查的才算） */
  long accepted(WithdrawalPayoutOps.View v) {
    return topupPayouts(v.txNo());
  }

  /** 挂起中：状态仍是待付款（规矩第 3 条），还挂着的原因正好是这些 */
  void assertSuspended(long withdrawalId, String... reasons) {
    assertThat(ops.get(withdrawalId).status()).as("挂起中出金单状态不变，仍是待付款").isEqualTo(WAIT_PAYMENT);
    assertThat(suspend.activeReasons(withdrawalId)).as("还挂着的原因").containsExactlyInAnyOrder(reasons);
  }

  /** payout_suspend 里这张单还没撤的行数 */
  long activePayoutSuspendRows(long withdrawalId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM payout_suspend WHERE fund_tx_id = ? AND removed_at_utc IS NULL", Long.class, withdrawalId);
  }

  /** payout_suspend 里这张单已撤的行数（撤 = 写 removed_at_utc，不删行） */
  long removedPayoutSuspendRows(long withdrawalId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM payout_suspend WHERE fund_tx_id = ? AND removed_at_utc IS NOT NULL", Long.class, withdrawalId);
  }

  String approvalStatus(long approvalId) {
    return jdbc.queryForObject("SELECT status FROM approval WHERE id = ?", String.class, approvalId);
  }

  /** 钱包三项（契约 C 的 assertWallet 要求欠款为 0，这里要看欠款） */
  void assertWallet(long customerId, String balance, String frozen, String debt) {
    Map<String, Object> w = jdbc.queryForMap("SELECT balance, frozen, debt FROM wallet WHERE customer_id = ? AND kind = 'MAIN'", customerId);
    assertThat((BigDecimal) w.get("balance")).as("钱包余额").isEqualByComparingTo(balance);
    assertThat((BigDecimal) w.get("frozen")).as("钱包冻结").isEqualByComparingTo(frozen);
    assertThat((BigDecimal) w.get("debt")).as("钱包欠款").isEqualByComparingTo(debt);
  }

  // ------------------------------------------------------------------ 并发

  /** 同 {@code tx}，但事务体里可以抛受检异常（闸门要等锁、收线程结果） */
  <T> T txc(Callable<T> body) {
    T r = new TransactionTemplate(txm).execute(s -> {
      try {
        return body.call();
      } catch (RuntimeException | Error e) {
        throw e;
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    });
    DispatchIdle.await(dispatcher); // crm-async-dispatch#1
    return r;
  }

  /** 客户撤回；被拒只认 409 STATE_CHANGED"状态已变化"，返回 "WITHDRAWN" / "STATE_CHANGED"，别的异常照抛（用例失败） */
  String tryWithdraw(long customerId, long withdrawalId) {
    try {
      WithdrawalPayoutOps.View v = suspend.withdrawByCustomer(customerId, withdrawalId, IP);
      assertThat(v.status()).as("撤回成功回已撤回").isEqualTo(WITHDRAWN);
      return "WITHDRAWN";
    } catch (BizException e) {
      if (e.status() == 409 && WithdrawalSuspendOps.STATE_CHANGED.equals(e.code())) {
        assertThat(e.getMessage()).as("后到的撤回提示").contains("状态已变化");
        return "STATE_CHANGED";
      }
      throw e;
    }
  }

  /** 解除一个原因（自己一个事务）再跑一轮自动再发：返回 "REMOVED" / "NOT_REMOVED"（这个原因已不在） */
  String releaseThenResend(long withdrawalId, String reason) {
    boolean removed = tx(() -> suspend.remove(withdrawalId, reason, SYSTEM));
    suspend.resendRound();
    return removed ? "REMOVED" : "NOT_REMOVED";
  }

  /** 本事务的连接在 MySQL 里的线程号（在 {@code tx(...)} 里调：JdbcTemplate 用的是事务那条连接） */
  long myDbThread() {
    return jdbc.queryForObject("SELECT PS_CURRENT_THREAD_ID()", Long.class);
  }

  private Connection monitor() throws Exception {
    return DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
        env.getProperty("spring.flyway.password", ""));
  }

  /** 正在等这几张表上的行锁的事务数（本库） */
  long waitingOnMoneyRows() throws Exception {
    try (Connection c = monitor();
        PreparedStatement ps = c.prepareStatement("SELECT COUNT(DISTINCT w.REQUESTING_ENGINE_TRANSACTION_ID)"
            + " FROM performance_schema.data_lock_waits w JOIN performance_schema.data_locks l ON l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID"
            + " WHERE l.OBJECT_SCHEMA = DATABASE() AND l.OBJECT_NAME IN ('customer', 'wallet', 'fund_tx', 'payout_suspend', 'approval', 'approval_suspend')");
        ResultSet rs = ps.executeQuery()) {
      rs.next();
      return rs.getLong(1);
    }
  }

  /** 等到"在等锁的事务 + 已经做完的任务"至少 n 个；20 秒没到位就失败（不靠睡固定时间，问题索引 PR #13 🟡4） */
  void awaitQueued(int n, List<? extends Future<?>> tasks) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (true) {
      long w = waitingOnMoneyRows();
      long done = tasks.stream().filter(Future::isDone).count();
      if (w + done >= n) return;
      if (System.nanoTime() > end) throw new AssertionError("20 秒内没排上队：等锁的事务 " + w + " 个，做完的 " + done + " 个，要 " + n + " 个");
      Thread.sleep(20);
    }
  }

  /** 把任务交给线程池马上开跑（不等闸门），返回 Future；调用方负责 {@link #collect} */
  static List<Future<String>> start(ExecutorService pool, List<Callable<String>> tasks) {
    List<Future<String>> fs = new ArrayList<>();
    for (Callable<String> t : tasks) fs.add(pool.submit(t));
    return fs;
  }

  /** 收结果；任何一个抛异常（死锁、锁超时、别的 4xx / 5xx）都算失败 */
  static List<String> collect(List<Future<String>> fs) throws Exception {
    List<String> out = new ArrayList<>();
    for (Future<String> f : fs) out.add(f.get(60, TimeUnit.SECONDS));
    return out;
  }

  /** 全部任务在闸门后同时放开（真并发、谁先谁后不定），返回各自结果 */
  static List<String> raceAll(List<Callable<String>> tasks) throws Exception {
    CountDownLatch gate = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
    try {
      List<Future<String>> fs = new ArrayList<>();
      for (Callable<String> t : tasks) {
        fs.add(pool.submit(() -> {
          gate.await();
          return t.call();
        }));
      }
      gate.countDown();
      return collect(fs);
    } finally {
      pool.shutdownNow();
    }
  }
}
