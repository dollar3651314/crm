package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import app.crm.common.dispatch.AfterCommitDispatcher;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;

/** {@link DispatchIdleGuard} 自己的用例（crm-flaky-audit#2）：记下的发送线程池没做完 → 报出来；做完 / 空闲 → 不报；BeanPostProcessor 只记发送线程池 */
class DispatchIdleGuardTest {

  /** 模拟一个提交：在"事务里"交任务，再触发提交后回调（和 Spring 提交时一样），任务就进了发送线程 */
  static void submitInFakeTx(AfterCommitDispatcher d, Runnable task) {
    TransactionSynchronizationManager.initSynchronization();
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      d.afterCommit("守卫用例", task);
      TransactionSynchronizationUtils.triggerAfterCommit();
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
  }

  @Test
  @DisplayName("记下的发送线程池还有没做完的任务：awaitAll 报 1 个；任务做完后报 0；空闲的立即返回")
  void 没做完就报() throws Exception {
    AfterCommitDispatcher d = new AfterCommitDispatcher(1, 10);
    DispatchIdleGuard.watch(d);
    try {
      CountDownLatch release = new CountDownLatch(1);
      CountDownLatch started = new CountDownLatch(1);
      submitInFakeTx(d, () -> {
        started.countDown();
        try {
          release.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      });
      assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(DispatchIdleGuard.awaitAll(Duration.ofMillis(200))).as("卡着的任务").isEqualTo(1);
      release.countDown();
      assertThat(DispatchIdleGuard.awaitAll(Duration.ofSeconds(5))).as("做完了").isZero();
      long t0 = System.nanoTime();
      assertThatCode(() -> new DispatchIdleGuard().afterAll(null)).doesNotThrowAnyException();
      assertThat((System.nanoTime() - t0) / 1_000_000).as("空闲时不等").isLessThan(1000);
    } finally {
      DispatchIdleGuard.unwatch(d);
      d.destroy();
    }
  }

  @Test
  @DisplayName("BeanPostProcessor：发送线程池记下，别的 bean 原样返回、不记")
  void 只记发送线程池() {
    AfterCommitDispatcher d = new AfterCommitDispatcher(1, 10);
    try {
      int before = DispatchIdleGuard.watched();
      Object other = new Object();
      assertThat(DispatchIdleGuard.dispatchIdleGuardPostProcessor().postProcessAfterInitialization(other, "x")).isSameAs(other);
      assertThat(DispatchIdleGuard.watched()).isEqualTo(before);
      assertThat(DispatchIdleGuard.dispatchIdleGuardPostProcessor().postProcessAfterInitialization(d, "dispatcher")).isSameAs(d);
      assertThat(DispatchIdleGuard.watched()).isEqualTo(before + 1);
    } finally {
      DispatchIdleGuard.unwatch(d);
      d.destroy();
    }
  }
}
