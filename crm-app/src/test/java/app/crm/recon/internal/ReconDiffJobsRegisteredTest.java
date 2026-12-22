package app.crm.recon.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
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
 * 第 6 批 B6-3（经验"定时扫描写了没接定时器"）：对账差异的两个定时任务真的登记进调度器——
 * 30 分钟放回（生产默认每分钟一轮、首轮 1 分钟）、等调账超过 3 天提醒（每小时一轮、首轮 5 分钟）。
 * 测试 profile 把间隔调成 1 小时（只为不和用例抢），这里也核对登记的是这个值；每轮调的是服务里对的那个方法。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b63-recon-jobs"})
@ActiveProfiles("test")
class ReconDiffJobsRegisteredTest {
  @Autowired ApplicationContext ctx;

  static long defaultOf(String placeholder) {
    return Long.parseLong(placeholder.substring(placeholder.lastIndexOf(':') + 1, placeholder.length() - 1));
  }

  @Test
  @DisplayName("ReconDiffJobs#release、#remind 各登记一次固定间隔任务；生产默认放回 1 分钟一轮、首轮 1 分钟，提醒 1 小时一轮、首轮 5 分钟")
  void registered() throws Exception {
    Map<String, Integer> count = new HashMap<>();
    Map<String, FixedDelayTask> found = new HashMap<>();
    for (ScheduledTaskHolder h : ctx.getBeansOfType(ScheduledTaskHolder.class).values()) {
      for (ScheduledTask st : h.getScheduledTasks()) {
        Runnable r = st.getTask().getRunnable();
        String name = r instanceof ScheduledMethodRunnable m ? AopUtils.getTargetClass(m.getTarget()).getName() + "." + m.getMethod().getName() : r.toString();
        if (name.startsWith(ReconDiffJobs.class.getName() + ".") && st.getTask() instanceof FixedDelayTask f) {
          String method = name.substring(name.lastIndexOf('.') + 1);
          count.merge(method, 1, Integer::sum);
          found.put(method, f);
        }
      }
    }
    assertThat(count).as("两个任务各登记一次").containsOnly(Map.entry("release", 1), Map.entry("remind", 1));
    assertThat(found.get("release").getIntervalDuration().toMillis()).as("测试 profile 的间隔").isEqualTo(3_600_000L);
    assertThat(found.get("remind").getIntervalDuration().toMillis()).as("测试 profile 的间隔").isEqualTo(3_600_000L);
    Scheduled rel = ReconDiffJobs.class.getDeclaredMethod("release").getAnnotation(Scheduled.class);
    assertThat(defaultOf(rel.fixedDelayString())).isEqualTo(60_000L);
    assertThat(defaultOf(rel.initialDelayString())).isEqualTo(60_000L);
    Scheduled rem = ReconDiffJobs.class.getDeclaredMethod("remind").getAnnotation(Scheduled.class);
    assertThat(defaultOf(rem.fixedDelayString())).isEqualTo(3_600_000L);
    assertThat(defaultOf(rem.initialDelayString())).isEqualTo(300_000L);
  }

  @Test
  @DisplayName("一轮放回只调 releaseExpired、一轮提醒只调 remindWaiting；出错只记日志不往外抛（调度器不停）")
  void callsService() {
    ReconDiffService s = Mockito.mock(ReconDiffService.class);
    ReconDiffJobs jobs = new ReconDiffJobs(s);
    jobs.release();
    Mockito.verify(s).releaseExpired();
    Mockito.verifyNoMoreInteractions(s);
    Mockito.reset(s);
    Mockito.when(s.remindWaiting()).thenThrow(new IllegalStateException("x"));
    jobs.remind();
    Mockito.verify(s).remindWaiting();
    Mockito.verifyNoMoreInteractions(s);
  }
}
