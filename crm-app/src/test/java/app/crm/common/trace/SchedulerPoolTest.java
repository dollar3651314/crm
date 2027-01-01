package app.crm.common.trace;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.context.ActiveProfiles;

/**
 * crm-batch-b#1（crm-sync-stale-1 第 6 条，A 档上线前必须做）：调度器不再只有 1 个线程——一个任务卡住（等外部回话），别的任务照跑。
 * 去掉 application.yml 里的 {@code spring.task.scheduling.pool.size} 就回到 1 个线程，两条都红。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-scheduler-pool"})
@ActiveProfiles("test")
class SchedulerPoolTest {
  @Autowired ApplicationContext ctx;
  @Autowired TaskScheduler scheduler;

  @Test
  @DisplayName("只有一个调度器，4 个线程、线程名 crm-job-；任务装饰（来源 = 后台任务）还在")
  void poolSize() {
    assertThat(ctx.getBeansOfType(TaskScheduler.class)).as("@Scheduled 和夜间链的 kick 用的是同一个").hasSize(1);
    assertThat(scheduler).isInstanceOf(ThreadPoolTaskScheduler.class);
    ThreadPoolTaskScheduler s = (ThreadPoolTaskScheduler) scheduler;
    assertThat(s.getScheduledThreadPoolExecutor().getCorePoolSize()).isEqualTo(4);
    assertThat(s.getThreadNamePrefix()).isEqualTo("crm-job-");
  }

  @Test
  @DisplayName("一个任务卡住时，另一个任务照常跑（单线程时要等卡住的那个结束）；跑的线程是 crm-job-、来源是后台任务")
  void stuckTaskDoesNotBlockOthers() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch stuckStarted = new CountDownLatch(1);
    CountDownLatch otherRan = new CountDownLatch(1);
    AtomicReference<String> thread = new AtomicReference<>();
    AtomicReference<String> origin = new AtomicReference<>();
    try {
      scheduler.schedule(() -> {
        stuckStarted.countDown();
        try {
          release.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }, Instant.now());
      assertThat(stuckStarted.await(10, TimeUnit.SECONDS)).as("卡住的任务开始了").isTrue();
      scheduler.schedule(() -> {
        thread.set(Thread.currentThread().getName());
        origin.set(CallOrigin.current());
        otherRan.countDown();
      }, Instant.now());
      assertThat(otherRan.await(10, TimeUnit.SECONDS)).as("另一个任务没被卡住的挡住").isTrue();
      assertThat(thread.get()).startsWith("crm-job-");
      assertThat(origin.get()).isEqualTo(CallOrigin.JOB);
    } finally {
      release.countDown();
    }
  }
}
