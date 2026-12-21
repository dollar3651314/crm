package app.crm.common.monitor;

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
 * #113 审查 🟡4（经验"定时扫描写了没接定时器"）：监控计数每分钟写进库的任务真的登记进调度器；生产默认 1 分钟一轮、首轮 1 分钟。
 * 测试 profile 把间隔和首轮都调成 1 小时（只为不和用例抢，不是关掉），这里也核对登记的是这个值。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b67-count-flush-job"})
@ActiveProfiles("test")
class MonitorCountsFlushJobRegisteredTest {
  @Autowired ApplicationContext ctx;

  static long defaultOf(String placeholder) {
    return Long.parseLong(placeholder.substring(placeholder.lastIndexOf(':') + 1, placeholder.length() - 1));
  }

  @Test
  @DisplayName("MonitorCountsFlushJob#run 登记为固定间隔任务；生产默认 1 分钟一轮、首轮 1 分钟")
  void registered() throws Exception {
    List<FixedDelayTask> found = new ArrayList<>();
    for (ScheduledTaskHolder h : ctx.getBeansOfType(ScheduledTaskHolder.class).values()) {
      for (ScheduledTask st : h.getScheduledTasks()) {
        Runnable r = st.getTask().getRunnable();
        // 新版 Spring 会把方法包一层（toString 仍是"类名.方法名"），两种都认
        String name = r instanceof ScheduledMethodRunnable m ? AopUtils.getTargetClass(m.getTarget()).getName() + "." + m.getMethod().getName() : r.toString();
        if (name.equals(MonitorCountsFlushJob.class.getName() + ".run") && st.getTask() instanceof FixedDelayTask f) found.add(f);
      }
    }
    assertThat(found).as("监控计数写库任务登记了一次").hasSize(1);
    assertThat(found.get(0).getIntervalDuration().toMillis()).as("测试 profile 的间隔").isEqualTo(3_600_000L);
    Scheduled s = MonitorCountsFlushJob.class.getDeclaredMethod("run").getAnnotation(Scheduled.class);
    assertThat(defaultOf(s.fixedDelayString())).isEqualTo(60_000L);
    assertThat(defaultOf(s.initialDelayString())).isEqualTo(60_000L);
  }
}
