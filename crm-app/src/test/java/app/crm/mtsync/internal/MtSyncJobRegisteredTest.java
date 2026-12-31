package app.crm.mtsync.internal;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.mtsync.api.MtSync;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.scheduling.support.ScheduledMethodRunnable;
import org.springframework.test.context.ActiveProfiles;

/**
 * crm-sync-stale#1（测试经理 🟡19）：MT5 定时同步登记进了调度器；生产（不带 test profile 读 application.yml）启动后 1 分钟跑第一轮、15 分钟一轮。
 * 以前首轮默认 1 小时（本来是给测试用的，生产也跟着用了），测试服跟着 staging 频繁重启，一直等不到第一轮。
 * 测试 profile 首轮另设 1 小时（只为不和用例抢，不是关掉），这里也核对登记的是这个值。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-sync-job"})
@ActiveProfiles("test")
class MtSyncJobRegisteredTest {
  @Autowired ApplicationContext ctx;

  /** 只读配置用的空环境的来源类（不能加 @Configuration：嵌套的 @Configuration 会让 @SpringBootTest 只起它、不起整个应用） */
  static class NoBeans {}

  @Test
  @DisplayName("MtSyncJob#run 登记为固定间隔任务，用 MtSync 里的占位符；测试 profile 首轮 1 小时、间隔 15 分钟")
  void registered() throws Exception {
    List<FixedDelayTask> found = new ArrayList<>();
    for (ScheduledTaskHolder h : ctx.getBeansOfType(ScheduledTaskHolder.class).values()) {
      for (ScheduledTask st : h.getScheduledTasks()) {
        Runnable r = st.getTask().getRunnable();
        String name = r instanceof ScheduledMethodRunnable m ? AopUtils.getTargetClass(m.getTarget()).getName() + "." + m.getMethod().getName() : r.toString();
        if (name.equals(MtSyncJob.class.getName() + ".run") && st.getTask() instanceof FixedDelayTask f) found.add(f);
      }
    }
    assertThat(found).as("定时同步登记了一次").hasSize(1);
    assertThat(found.get(0).getIntervalDuration().toMillis()).isEqualTo(900_000L);
    assertThat(found.get(0).getInitialDelayDuration().toMillis()).as("测试 profile 首轮").isEqualTo(3_600_000L);
    Scheduled s = MtSyncJob.class.getDeclaredMethod("run").getAnnotation(Scheduled.class);
    assertThat(s.fixedDelayString()).isEqualTo(MtSync.POLL_MS);
    assertThat(s.initialDelayString()).as("和运行监控'同步太久没成功'用同一个占位符").isEqualTo(MtSync.INITIAL_DELAY_MS);
  }

  @Test
  @DisplayName("生产配置（不带 test profile，读 application.yml）：启动后 1 分钟跑第一轮（≤ 5 分钟），15 分钟一轮")
  void productionDefaults() {
    try (ConfigurableApplicationContext c = new SpringApplicationBuilder(NoBeans.class).web(WebApplicationType.NONE).bannerMode(Banner.Mode.OFF).logStartupInfo(false).run()) {
      var env = c.getEnvironment();
      long first = Long.parseLong(env.resolvePlaceholders(MtSync.INITIAL_DELAY_MS));
      assertThat(first).as("首轮延迟（毫秒）").isEqualTo(60_000L).isLessThanOrEqualTo(300_000L);
      assertThat(Long.parseLong(env.resolvePlaceholders(MtSync.POLL_MS))).isEqualTo(900_000L);
    }
  }
}
