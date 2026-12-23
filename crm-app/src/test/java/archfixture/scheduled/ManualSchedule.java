package archfixture.scheduled;

import java.time.Duration;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import org.springframework.scheduling.TaskScheduler;

/** ScheduledQuietInTestsTest 的反例 S6：手动调度（直接调用、方法引用、JDK 的定时线程池） */
public class ManualSchedule {
  Object direct(TaskScheduler s) {
    return s.scheduleAtFixedRate(() -> {}, Duration.ofSeconds(1));
  }

  Object byRef(TaskScheduler s) {
    BiFunction<Runnable, Duration, ?> f = s::scheduleWithFixedDelay;
    return f.apply(() -> {}, Duration.ofSeconds(1));
  }

  Object jdk(ScheduledExecutorService e) {
    return e.schedule(() -> {}, 1, TimeUnit.SECONDS);
  }
}
