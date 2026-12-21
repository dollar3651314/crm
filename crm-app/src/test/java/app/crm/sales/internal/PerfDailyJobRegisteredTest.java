package app.crm.sales.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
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
import org.springframework.scheduling.support.ScheduledMethodRunnable;
import org.springframework.test.context.ActiveProfiles;

/**
 * B5-9（经验"定时扫描写了没接定时器"）：业绩日快照任务真的登记进调度器；生产默认 10 分钟一轮、首轮 2 分钟。
 * 第 6 批 B6-1 起它只重算晚到事件涉及的行（前一天整天的快照是夜间任务链第 ④ 步）；{@link #onlyLate} 核对它不再整天生成。
 * 测试 profile 把间隔和首轮都调成 1 小时（只为不和用例抢，不是关掉），这里也核对登记的是这个值。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b59-perf-job"})
@ActiveProfiles("test")
class PerfDailyJobRegisteredTest {
  @Autowired ApplicationContext ctx;

  static long defaultOf(String placeholder) {
    return Long.parseLong(placeholder.substring(placeholder.lastIndexOf(':') + 1, placeholder.length() - 1));
  }

  @Test
  @DisplayName("PerfDailyJob#run（晚到事件）登记为固定间隔任务；生产默认 10 分钟一轮、首轮 2 分钟")
  void registered() throws Exception {
    List<FixedDelayTask> found = new ArrayList<>();
    for (ScheduledTaskHolder h : ctx.getBeansOfType(ScheduledTaskHolder.class).values()) {
      for (ScheduledTask st : h.getScheduledTasks()) {
        Runnable r = st.getTask().getRunnable();
        // 新版 Spring 会把方法包一层（toString 仍是"类名.方法名"），两种都认
        String name = r instanceof ScheduledMethodRunnable m ? AopUtils.getTargetClass(m.getTarget()).getName() + "." + m.getMethod().getName() : r.toString();
        if (name.equals(PerfDailyJob.class.getName() + ".run") && st.getTask() instanceof FixedDelayTask f) found.add(f);
      }
    }
    assertThat(found).as("业绩日快照任务登记了一次").hasSize(1);
    assertThat(found.get(0).getIntervalDuration().toMillis()).as("测试 profile 的间隔").isEqualTo(3_600_000L);
    Scheduled s = PerfDailyJob.class.getDeclaredMethod("run").getAnnotation(Scheduled.class);
    assertThat(defaultOf(s.fixedDelayString())).isEqualTo(600_000L);
    assertThat(defaultOf(s.initialDelayString())).isEqualTo(120_000L);
  }

  @Test
  @DisplayName("B6-1：PerfDailyJob 一轮只调晚到事件那一段（runLate），不整天生成（runDue / runThrough 是链第 ④ 步）")
  void onlyLate() {
    PerfDailyService daily = org.mockito.Mockito.mock(PerfDailyService.class);
    new PerfDailyJob(daily).run();
    org.mockito.Mockito.verify(daily).runLate();
    org.mockito.Mockito.verifyNoMoreInteractions(daily);
  }
}
