package archfixture.scheduled;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.scheduling.annotation.Scheduled;

/** ScheduledQuietInTestsTest 的反例 S2：元注解，首轮 0 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
@Scheduled(fixedDelay = 60000, initialDelay = 0)
public @interface EveryMinute {}
