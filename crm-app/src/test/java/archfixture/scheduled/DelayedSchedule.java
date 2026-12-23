package archfixture.scheduled;

import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** ScheduledQuietInTestsTest 的反例 #160 复审 N5：Timer.schedule、CompletableFuture.delayedExecutor、Executors 造定时线程池；普通线程池和 supplyAsync 不算 */
public class DelayedSchedule {
  void timer(TimerTask t) {
    new Timer().schedule(t, 1000);
  }

  Object delayed() {
    return CompletableFuture.delayedExecutor(1, TimeUnit.SECONDS);
  }

  Object pool() {
    return Executors.newScheduledThreadPool(1);
  }

  Object plain() {
    return CompletableFuture.supplyAsync(() -> 1, Executors.newSingleThreadExecutor());
  }
}
