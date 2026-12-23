package archfixture.scheduled;

import java.util.Date;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** ScheduledQuietInTestsTest 的反例 #162 复审 🟡B：CompletableFuture.orTimeout / completeOnTimeout（到点由 JDK 定时线程触发）、JMX Timer、Swing Timer */
public class TimeoutSchedule {
  Object timeout(CompletableFuture<Integer> f) {
    return f.orTimeout(1, TimeUnit.SECONDS);
  }

  Object fallback(CompletableFuture<Integer> f) {
    return f.completeOnTimeout(0, 1, TimeUnit.SECONDS);
  }

  Object jmx() {
    javax.management.timer.Timer t = new javax.management.timer.Timer();
    t.addNotification("tick", "tick", null, new Date(), 1000L);
    return t;
  }

  Object swing() {
    return new javax.swing.Timer(1000, e -> {});
  }
}
