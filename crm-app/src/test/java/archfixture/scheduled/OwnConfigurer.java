package archfixture.scheduled;

import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

/** ScheduledQuietInTestsTest 的反例 S6：在代码里登记定时任务 */
public class OwnConfigurer implements SchedulingConfigurer {
  @Override
  public void configureTasks(ScheduledTaskRegistrar registrar) {
    registrar.addFixedDelayTask(() -> {}, java.time.Duration.ofSeconds(1));
  }
}
