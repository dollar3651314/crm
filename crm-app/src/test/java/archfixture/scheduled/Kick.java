package archfixture.scheduled;

import java.time.Instant;
import org.springframework.scheduling.TaskScheduler;

/** ScheduledQuietInTestsTest 的反例 #160 复审 N6：只登记 kick()；同名重载、内部类同名方法、lambda 里调都不该被放行 */
public class Kick {
  Object kick(TaskScheduler s) {
    return null;
  }

  Object kick() {
    return S.schedule(() -> {}, Instant.now());
  }

  Object kick(int n) {
    return S.schedule(() -> {}, Instant.now());
  }

  Runnable later() {
    return () -> S.schedule(() -> {}, Instant.now());
  }

  static TaskScheduler S;

  static class Inner {
    Object kick() {
      return S.schedule(() -> {}, Instant.now());
    }
  }
}
