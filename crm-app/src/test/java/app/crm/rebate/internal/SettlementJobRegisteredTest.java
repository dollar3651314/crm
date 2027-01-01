package app.crm.rebate.internal;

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
 * B5-3（经验"定时扫描写了没接定时器"）：日结任务真的登记进调度器；生产默认每分钟一轮、首轮 60 秒内。
 * 第 6 批 B6-1 起它只预建日闸，结前一天交给夜间任务链（{@code NightlyChainJobRegisteredTest} 核对链的任务登记了）；{@link #onlyPreparesGates} 核对它不再结。
 * 测试 profile 把间隔和首轮都调成 1 小时（只为不和用例抢，不是关掉），这里也核对登记的是这个值。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b53-job"})
@ActiveProfiles("test")
class SettlementJobRegisteredTest {
  @Autowired ApplicationContext ctx;

  static long defaultOf(String placeholder) {
    return Long.parseLong(placeholder.substring(placeholder.lastIndexOf(':') + 1, placeholder.length() - 1));
  }

  @Test
  @DisplayName("SettlementJob#run（预建日闸）登记为固定间隔任务；生产默认 60 秒一轮、首轮 60 秒")
  void registered() throws Exception {
    List<FixedDelayTask> found = new ArrayList<>();
    for (ScheduledTaskHolder h : ctx.getBeansOfType(ScheduledTaskHolder.class).values()) {
      for (ScheduledTask st : h.getScheduledTasks()) {
        Runnable r = st.getTask().getRunnable();
        // 新版 Spring 会把方法包一层（toString 仍是"类名.方法名"），两种都认
        String name = r instanceof ScheduledMethodRunnable m ? AopUtils.getTargetClass(m.getTarget()).getName() + "." + m.getMethod().getName() : r.toString();
        if (name.equals(SettlementJob.class.getName() + ".run") && st.getTask() instanceof FixedDelayTask f) found.add(f);
      }
    }
    assertThat(found).as("日结任务登记了一次").hasSize(1);
    assertThat(found.get(0).getIntervalDuration().toMillis()).as("测试 profile 的间隔").isEqualTo(3_600_000L);
    Scheduled s = SettlementJob.class.getDeclaredMethod("run").getAnnotation(Scheduled.class);
    assertThat(defaultOf(s.fixedDelayString())).isEqualTo(60_000L);
    assertThat(defaultOf(s.initialDelayString())).isBetween(1L, 60_000L);
  }

  @Test
  @DisplayName("B6-1：SettlementJob 一轮只预建今天、明天的日闸，不补拉、不结（结前一天是夜间任务链第 ①、② 步）")
  void onlyPreparesGates() {
    app.crm.rebate.api.SettlementOps ops = org.mockito.Mockito.mock(app.crm.rebate.api.SettlementOps.class);
    new SettlementJob(ops, new app.crm.common.monitor.JobRuns(java.time.Clock.systemUTC()), 60_000L, 60_000L).run();
    org.mockito.Mockito.verify(ops).prepareGates();
    org.mockito.Mockito.verifyNoMoreInteractions(ops);
  }
}
