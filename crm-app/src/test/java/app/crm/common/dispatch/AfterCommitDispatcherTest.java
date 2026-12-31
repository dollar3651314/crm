package app.crm.common.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.trace.CallOrigin;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * crm-async-dispatch#1：{@link AfterCommitDispatcher} 本身（不起 Spring、不连库）。事务用 {@link TransactionSynchronizationManager} 手工模拟：
 * 开同步、标"有事务"，交任务，再按提交 / 回滚调登记的回调。
 */
class AfterCommitDispatcherTest {
  AfterCommitDispatcher d;

  @AfterEach
  void tearDown() {
    if (TransactionSynchronizationManager.isSynchronizationActive()) TransactionSynchronizationManager.clearSynchronization();
    TransactionSynchronizationManager.setActualTransactionActive(false);
    MDC.clear();
    if (d != null) d.destroy();
  }

  /** 模拟一个事务：body 里交任务，committed = true 时按提交调 afterCommit，否则按回滚只调 afterCompletion */
  static void inTx(boolean committed, Runnable body) {
    TransactionSynchronizationManager.initSynchronization();
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      body.run();
      List<TransactionSynchronization> syncs = new ArrayList<>(TransactionSynchronizationManager.getSynchronizations());
      if (committed) syncs.forEach(TransactionSynchronization::afterCommit);
      syncs.forEach(s -> s.afterCompletion(committed ? TransactionSynchronization.STATUS_COMMITTED : TransactionSynchronization.STATUS_ROLLED_BACK));
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
  }

  @Test
  @DisplayName("提交后才交给发送线程、在别的线程跑；回滚了不跑；不在事务里调直接抛错（不会在调用方线程上偷偷发）")
  void runsOnlyAfterCommitOnOtherThread() throws Exception {
    d = new AfterCommitDispatcher(3, 200);
    AtomicReference<String> thread = new AtomicReference<>();
    AtomicInteger runs = new AtomicInteger();
    inTx(true, () -> {
      d.afterCommit("测试", () -> {
        thread.set(Thread.currentThread().getName());
        runs.incrementAndGet();
      });
      assertThat(runs.get()).as("提交前不跑").isZero();
    });
    assertThat(d.awaitIdle(Duration.ofSeconds(10))).isTrue();
    assertThat(runs.get()).isEqualTo(1);
    assertThat(thread.get()).startsWith("crm-dispatch-").isNotEqualTo(Thread.currentThread().getName());

    inTx(false, () -> d.afterCommit("回滚", runs::incrementAndGet));
    assertThat(d.awaitIdle(Duration.ofSeconds(10))).isTrue();
    assertThat(runs.get()).as("回滚了不发").isEqualTo(1);

    assertThatThrownBy(() -> d.afterCommit("事务外", runs::incrementAndGet)).isInstanceOf(IllegalStateException.class);
    assertThat(runs.get()).isEqualTo(1);
  }

  @Test
  @DisplayName("队列满：这次不发（不阻塞提交线程、不抛给调用方），交过去的照常发完；丢掉的那个由各自的扫描补（WithdrawalRedispatchDbTest）")
  void queueFullDropsWithoutBlocking() throws Exception {
    d = new AfterCommitDispatcher(1, 1);
    CountDownLatch gate = new CountDownLatch(1);
    CountDownLatch entered = new CountDownLatch(1);
    AtomicInteger ran = new AtomicInteger();
    inTx(true, () -> d.afterCommit("第 1 个（卡住线程）", () -> {
      entered.countDown();
      try {
        gate.await(10, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      ran.incrementAndGet();
    }));
    assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
    inTx(true, () -> d.afterCommit("第 2 个（排进队列）", ran::incrementAndGet));
    AtomicInteger dropped = new AtomicInteger();
    inTx(true, () -> d.afterCommit("第 3 个（队列满）", dropped::incrementAndGet));
    gate.countDown();
    assertThat(d.awaitIdle(Duration.ofSeconds(10))).isTrue();
    assertThat(ran.get()).isEqualTo(2);
    assertThat(dropped.get()).as("队列满的这次不发").isZero();
  }

  @Test
  @DisplayName("发送线程上带着调用方的日志上下文（追踪号）；定时任务里交的仍算后台任务来源；任务抛错不影响下一个")
  void carriesMdcAndJobOrigin() throws Exception {
    d = new AfterCommitDispatcher(1, 10);
    AtomicReference<String> trace = new AtomicReference<>();
    AtomicReference<String> origin = new AtomicReference<>();
    MDC.put("traceId", "t-123");
    inTx(true, () -> d.afterCommit("抛错", () -> {
      throw new IllegalStateException("故意的");
    }));
    CallOrigin.asJob(() -> inTx(true, () -> d.afterCommit("测试", () -> {
      trace.set(MDC.get("traceId"));
      origin.set(CallOrigin.current());
    }))).run();
    assertThat(d.awaitIdle(Duration.ofSeconds(10))).isTrue();
    assertThat(trace.get()).isEqualTo("t-123");
    assertThat(origin.get()).isEqualTo(CallOrigin.JOB);
  }
}
