package app.crm.rebate.calc;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.scheduling.config.Task;
import org.springframework.scheduling.support.ScheduledMethodRunnable;
import org.springframework.test.context.ActiveProfiles;

/**
 * B5-2：拉成交、算佣的定时任务真的接上了调度器（照 {@code TransferJobsTest}；"定时扫描写了没接定时器"第 2 次，#94 审查第 2 条）。
 * 从调度器已登记的任务里按"类#方法"找到 {@code CommissionCalcJob#run}，再核注解默认值：每 5 分钟一轮（技术方案 4.10）、首轮 60 秒，
 * 以及这次上下文里登记的间隔就是配置项的值。
 */
@SpringBootTest(properties = {"crm.rebate.calc-ms=3600000", "crm.rebate.calc-initial-delay-ms=3600000",
    "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-calc-job"})
@ActiveProfiles("test")
class CommissionCalcJobTest {
  static final String JOB = "app.crm.rebate.internal.CommissionCalcJob#run";

  @Autowired
  ApplicationContext ctx;
  @Autowired
  org.springframework.scheduling.TaskScheduler scheduler;

  Map<String, Task> registered() {
    Map<String, Task> out = new HashMap<>();
    for (ScheduledTaskHolder h : ctx.getBeansOfType(ScheduledTaskHolder.class).values()) {
      for (ScheduledTask st : h.getScheduledTasks()) {
        Runnable r = st.getTask().getRunnable();
        // Spring 7 把方法包了一层（toString 是"类全名.方法名"），和 TransferJobsTest 一样两种都认
        String name = r instanceof ScheduledMethodRunnable m ? AopUtils.getTargetClass(m.getTarget()).getName() + "." + m.getMethod().getName() : r.toString();
        int dot = name.lastIndexOf('.');
        if (dot > 0) out.put(name.substring(0, dot) + "#" + name.substring(dot + 1), st.getTask());
      }
    }
    return out;
  }

  static long defaultOf(String placeholder) {
    return Long.parseLong(placeholder.substring(placeholder.lastIndexOf(':') + 1, placeholder.length() - 1));
  }

  @Test
  @DisplayName("B5-2 算佣定时任务登记在调度器上：固定间隔，默认每 5 分钟一轮、首轮 60 秒；间隔取配置项")
  void jobIsScheduled() throws Exception {
    Map<String, Task> tasks = registered();
    assertThat(tasks).containsKey(JOB);
    assertThat(tasks.get(JOB)).isInstanceOf(FixedDelayTask.class);
    assertThat(((FixedDelayTask) tasks.get(JOB)).getIntervalDuration()).hasMillis(3_600_000);

    Method m = Class.forName(JOB.substring(0, JOB.indexOf('#'))).getDeclaredMethod("run");
    Scheduled s = m.getAnnotation(Scheduled.class);
    assertThat(s).isNotNull();
    assertThat(s.fixedDelayString()).startsWith("${crm.rebate.calc-ms:");
    assertThat(defaultOf(s.fixedDelayString())).isEqualTo(300_000L);
    assertThat(defaultOf(s.initialDelayString())).isEqualTo(60_000L);
  }

  @Test
  @DisplayName("B5-2 调度器上跑的任务来源是 job（CallOrigin；调网关带 X-Crm-Origin，模拟器把后台任务的推断标记和用例的分开计）；请求线程上为空")
  void scheduledTasksAreJobOrigin() throws Exception {
    assertThat(app.crm.common.trace.CallOrigin.current()).isNull();
    java.util.concurrent.CompletableFuture<String> seen = new java.util.concurrent.CompletableFuture<>();
    scheduler.schedule(() -> seen.complete(String.valueOf(app.crm.common.trace.CallOrigin.current())), java.time.Instant.now());
    assertThat(seen.get(10, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo("job");
  }
}
