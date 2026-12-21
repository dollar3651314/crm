package app.crm.nightly.internal;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.nightly.api.NightlyOps;
import java.time.LocalDate;
import java.time.LocalDateTime;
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
 * B6-1（经验"定时扫描写了没接定时器"）：夜间任务链的每分钟一轮真的登记进调度器；生产默认每分钟一轮、首轮 60 秒内。
 * 测试 profile 把间隔和首轮都调成 1 小时（只为不和用例抢，不是关掉），这里也核对登记的是这个值。另带"这一轮推进哪几天"的规则。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b61-nightly-job"})
@ActiveProfiles("test")
class NightlyChainJobRegisteredTest {
  @Autowired ApplicationContext ctx;

  static long defaultOf(String placeholder) {
    return Long.parseLong(placeholder.substring(placeholder.lastIndexOf(':') + 1, placeholder.length() - 1));
  }

  @Test
  @DisplayName("NightlyChainJob#run 登记为固定间隔任务；生产默认 60 秒一轮、首轮 60 秒（测试 profile 1 小时，来自配置）")
  void registered() throws Exception {
    List<FixedDelayTask> found = new ArrayList<>();
    for (ScheduledTaskHolder h : ctx.getBeansOfType(ScheduledTaskHolder.class).values()) {
      for (ScheduledTask st : h.getScheduledTasks()) {
        Runnable r = st.getTask().getRunnable();
        String name = r instanceof ScheduledMethodRunnable m ? AopUtils.getTargetClass(m.getTarget()).getName() + "." + m.getMethod().getName() : r.toString();
        if (name.equals(NightlyChainJob.class.getName() + ".run") && st.getTask() instanceof FixedDelayTask f) found.add(f);
      }
    }
    assertThat(found).as("夜间任务链登记了一次").hasSize(1);
    assertThat(found.get(0).getIntervalDuration().toMillis()).as("测试 profile 的间隔").isEqualTo(3_600_000L);
    Scheduled s = NightlyChainJob.class.getDeclaredMethod("run").getAnnotation(Scheduled.class);
    assertThat(defaultOf(s.fixedDelayString())).isEqualTo(60_000L);
    assertThat(defaultOf(s.initialDelayString())).isBetween(1L, 60_000L);
  }

  @Test
  @DisplayName("这一轮推进哪几天：00:19 不做前一天、00:20 起做；更早没关闸的天照做（不设回看窗口）；正在跑 / 等重跑的天照做；今天不做")
  void dueDays() {
    LocalDate today = LocalDate.of(2027, 5, 10);
    LocalDate y = today.minusDays(1);
    LocalDate old = today.minusDays(400);
    assertThat(NightlyChainService.dueDays(today.atTime(0, 19), List.of(), List.of())).isEmpty();
    assertThat(NightlyChainService.dueDays(today.atTime(0, 20), List.of(), List.of())).containsExactly(y);
    assertThat(NightlyChainService.dueDays(today.atTime(0, 19), List.of(old, y), List.of(today.minusDays(3), today)))
        .as("00:19：前一天不做（openOlder 里的前一天也不算），更早的照做；今天不做").containsExactly(old, today.minusDays(3));
    assertThat(NightlyChainService.dueDays(LocalDateTime.of(today, java.time.LocalTime.of(23, 0)), List.of(old), List.of(y)))
        .containsExactly(old, y);
    assertThat(NightlyOps.STEP_NAMES).hasSize(NightlyOps.STEPS);
  }
}
