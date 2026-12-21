package app.crm.common.trace;

import org.springframework.boot.task.ThreadPoolTaskSchedulerCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 所有 {@code @Scheduled} 任务都在调度器线程上跑：给调度器加任务装饰，跑的期间 {@link CallOrigin#current()} = {@link CallOrigin#JOB}。 */
@Configuration
class JobOriginConfig {
  @Bean
  ThreadPoolTaskSchedulerCustomizer jobOriginDecorator() {
    return scheduler -> scheduler.setTaskDecorator(CallOrigin::asJob);
  }
}
