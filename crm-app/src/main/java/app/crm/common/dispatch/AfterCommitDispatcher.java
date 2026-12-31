package app.crm.common.dispatch;

import app.crm.common.trace.CallOrigin;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 提交后发外部请求（出金发 TopUP、改杠杆发 MT5）的发送线程池（crm-async-dispatch#1，#273 审查 🟡1，主会话 12-30 定方案）。
 *
 * <p>为什么：以前在提交后回调（afterCommit）里直接发 HTTP，审批请求那条连接要等回调全部跑完、清理时才还（发 MT5 最长 15 秒、TopUP 10 + 10 秒），
 * 回调里写库还要再借第二条；10 个请求同时这样就把 10 条的连接池占满、互相等到超时（#274 实测）。现在提交后回调只把任务交给这里（不碰库、不发 HTTP），
 * 请求线程马上还连接；发送线程不在事务里，发 HTTP 时不占连接，写结果时各自开事务、写完就提交。
 *
 * <p>任务丢了不要紧：库里的状态才是准的，这里只是加速。进程重启（停机时不再收新任务，没发的直接放弃）、队列满（{@code crm.dispatch.queue-capacity}，默认 200）
 * 时任务不进队列，记一条告警，由各自的定时扫描按库里的状态补发（出金 {@code WithdrawalPayoutJob} 每分钟扫"付款中、没有付款编号、2 分钟没人发"的单；
 * 改杠杆 {@code MtLeverageJob} 每分钟把超过 60 秒还是"已批准"的单重发）。不重复发靠各自的条件更新认领，不靠这里。
 *
 * <p>线程数 {@code crm.dispatch.threads}（默认 3）：每个发送线程同一时刻最多占 1 条连接、只在写库那几毫秒占。
 */
@Component
public class AfterCommitDispatcher implements DisposableBean {
  private static final Logger log = LoggerFactory.getLogger(AfterCommitDispatcher.class);

  private final ThreadPoolExecutor pool;
  /** 交进来还没做完的任务数（含排队的）；{@link #awaitIdle} 用 */
  private final Object idleLock = new Object();
  private int pending;

  public AfterCommitDispatcher(@Value("${crm.dispatch.threads:3}") int threads, @Value("${crm.dispatch.queue-capacity:200}") int capacity) {
    AtomicInteger n = new AtomicInteger();
    this.pool = new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(capacity), r -> {
      Thread t = new Thread(r, "crm-dispatch-" + n.incrementAndGet());
      t.setDaemon(true);
      return t;
    }, new ThreadPoolExecutor.AbortPolicy());
  }

  /**
   * 当前事务提交以后把 {@code task} 交给发送线程（回滚了就不交）。只能在事务里调（不在事务里调说明调用方没想清楚"什么时候发"）。
   *
   * @param what 日志里写的"发什么"，例如 "出金 123 发 TopUP"
   */
  public void afterCommit(String what, Runnable task) {
    if (!TransactionSynchronizationManager.isActualTransactionActive() || !TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("AfterCommitDispatcher.afterCommit 要在事务里调：" + what);
    }
    // 发送线程上沿用调用方的追踪号（日志对得上）和来源（定时任务里交的仍算后台任务，见 CallOrigin）
    Map<String, String> mdc = MDC.getCopyOfContextMap();
    boolean job = CallOrigin.JOB.equals(CallOrigin.current());
    // task 只在下面的提交后回调里用（包成定时任务来源也在回调里做）：锁顺序 / 普通读检查不进 TransactionSynchronization 的匿名类，
    // 不会把发送那一段当成在调用方事务里执行（实际在发送线程、事务外；发送里各自开的事务从空状态另算入口）。
    // 不要在这里把 task 交给别的生产方法——分析器会按"在被调方法结束处执行"保守地算进调用方事务（本 PR 第一次全量跑锁顺序红就是这个）
    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
      @Override
      public void afterCommit() {
        submit(what, () -> {
          if (mdc != null) MDC.setContextMap(mdc);
          try {
            (job ? CallOrigin.asJob(task) : task).run();
          } finally {
            MDC.clear();
          }
        });
      }
    });
  }

  /** 交给发送线程；队列满（或正在停机）时不交、记告警，返回 false（定时扫描会补发） */
  private boolean submit(String what, Runnable task) {
    synchronized (idleLock) {
      pending++;
    }
    try {
      pool.execute(() -> {
        try {
          task.run();
        } catch (RuntimeException e) {
          log.warn("{} 失败，等定时扫描补发：{}", what, e.toString(), e);
        } finally {
          done();
        }
      });
      return true;
    } catch (RejectedExecutionException e) {
      done();
      log.warn("DISPATCH_QUEUE_FULL 发送队列满（或正在停机），{} 这次不发，等定时扫描补发", what);
      return false;
    }
  }

  private void done() {
    synchronized (idleLock) {
      pending--;
      if (pending == 0) idleLock.notifyAll();
    }
  }

  /** 等交进来的任务全部做完（测试用：审批返回后等发送线程做完再看结果）；超时返回 false */
  public boolean awaitIdle(Duration timeout) throws InterruptedException {
    long end = System.nanoTime() + timeout.toNanos();
    synchronized (idleLock) {
      while (pending > 0) {
        long left = end - System.nanoTime();
        if (left <= 0) return false;
        TimeUnit.NANOSECONDS.timedWait(idleLock, left);
      }
      return true;
    }
  }

  @Override
  public void destroy() {
    pool.shutdownNow();
  }
}
