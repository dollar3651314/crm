package archfixture.scheduled;

import java.time.Instant;
import org.springframework.scheduling.TaskScheduler;

/**
 * ScheduledQuietInTestsTest 的反例 #160 复审 N6：登记的方法里调了两次，只放行一处 → 两处都报。
 * 第二次写在 lambda 里：ArchUnit 把 lambda 里的调用算在外层方法上，所以"在登记的方法里再包一层 lambda 调"也会被数到。
 */
public class KickTwice {
  static TaskScheduler s;

  Object kick() {
    return s.schedule(() -> s.schedule(() -> {}, Instant.now()), Instant.now());
  }
}
