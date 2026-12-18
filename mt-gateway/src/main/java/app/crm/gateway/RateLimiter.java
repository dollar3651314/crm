package app.crm.gateway;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 对 MT5 的限速（技术方案 4.1）：并发 ≤ 4、每秒 ≤ 20，资金类优先于同步类。
 *
 * <p>为什么不用两个 Semaphore：同步类正在跑的时候资金类也要能插队，只有"还没拿到名额的同步类"等在资金类后面。
 * 规则：
 * <ol>
 *   <li>有资金类在等，新的同步类不许抢名额（资金类优先）；</li>
 *   <li>同一类的等待者按到达顺序排队（fair 由我们自己维护）。</li>
 * </ol>
 * 每秒上限用最近 1 秒的时间戳窗口算，窗口满了就睡到最早那次过期。
 */
public final class RateLimiter {
  /** 调用类别：资金类先走；同步类（批量拉）排队让路 */
  public enum Kind { FUND, SYNC }

  private final int maxConcurrent;
  private final int perSecond;
  private final ReentrantLock lock = new ReentrantLock();
  private final Condition changed = lock.newCondition();
  private final Deque<Long> recent = new ArrayDeque<>();
  private int active;
  private int waitingFund;
  private int waitingSync;
  private long syncTurn;
  private long fundTurn;
  private long nextSyncTurn;
  private long nextFundTurn;

  public RateLimiter(int maxConcurrent, int perSecond) {
    if (maxConcurrent < 1 || perSecond < 1) throw new IllegalArgumentException("上限必须 ≥ 1");
    this.maxConcurrent = maxConcurrent;
    this.perSecond = perSecond;
  }

  /** 拿一个名额；被打断抛 InterruptedException，由调用方转成"不明/失败" */
  public void acquire(Kind kind) throws InterruptedException {
    long myTurn;
    lock.lock();
    try {
      if (kind == Kind.FUND) {
        myTurn = nextFundTurn++;
        waitingFund++;
      } else {
        myTurn = nextSyncTurn++;
        waitingSync++;
      }
      try {
        while (true) {
          long now = System.nanoTime();
          while (!recent.isEmpty() && now - recent.peekFirst() >= 1_000_000_000L) recent.pollFirst();
          boolean headOfClass = kind == Kind.FUND ? fundTurn == myTurn : syncTurn == myTurn && waitingFund == 0;
          boolean canTake = headOfClass && active < maxConcurrent && recent.size() < perSecond;
          if (canTake) {
            active++;
            recent.addLast(now);
            if (kind == Kind.FUND) {
              waitingFund--;
              fundTurn++;
            } else {
              waitingSync--;
              syncTurn++;
            }
            return;
          }
          long waitNanos = 50_000_000L;
          if (headOfClass && active < maxConcurrent && !recent.isEmpty()) {
            waitNanos = Math.max(1_000_000L, 1_000_000_000L - (now - recent.peekFirst()));
          }
          changed.awaitNanos(waitNanos);
        }
      } catch (InterruptedException e) {
        if (kind == Kind.FUND) waitingFund--;
        else waitingSync--;
        changed.signalAll();
        throw e;
      }
    } finally {
      lock.unlock();
    }
  }

  public void release() {
    lock.lock();
    try {
      active--;
      changed.signalAll();
    } finally {
      lock.unlock();
    }
  }

  /** 用例用：当前正在跑的调用数 */
  public int active() {
    lock.lock();
    try {
      return active;
    } finally {
      lock.unlock();
    }
  }
}
