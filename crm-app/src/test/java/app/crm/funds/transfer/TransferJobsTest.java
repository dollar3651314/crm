package app.crm.funds.transfer;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.scheduling.config.Task;
import org.springframework.scheduling.support.ScheduledMethodRunnable;
import org.springframework.test.context.ActiveProfiles;

/** B3-5：两条划转定时任务真的接上调度器，且默认频率 / 首轮延迟符合技术方案 5.4。 */
@SpringBootTest(properties = {
    "crm.transfer.stale-scan-ms=3600000", "crm.transfer.stale-scan-initial-delay-ms=3600000",
    "crm.transfer.unknown-query-ms=3600000", "crm.transfer.unknown-query-initial-delay-ms=3600000",
    "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-transfer-jobs"})
@ActiveProfiles("test")
class TransferJobsTest {
  static final String STALE = "app.crm.funds.transfer.TransferJobs#markStale";
  static final String QUERY = "app.crm.funds.transfer.TransferJobs#queryUnknown";

  @Autowired ApplicationContext ctx;

  Map<String, Task> registered() {
    Map<String, Task> out = new HashMap<>();
    for (ScheduledTaskHolder h : ctx.getBeansOfType(ScheduledTaskHolder.class).values()) {
      for (ScheduledTask st : h.getScheduledTasks()) {
        Runnable r = st.getTask().getRunnable();
        String name = r instanceof ScheduledMethodRunnable m
            ? AopUtils.getTargetClass(m.getTarget()).getName() + "." + m.getMethod().getName() : r.toString();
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
  @DisplayName("两条划转任务都登记；处理中超 30 秒每分钟扫、状态不明每 5 分钟查，首轮都不超过 60 秒")
  void jobsAreScheduled() throws Exception {
    assertThat(new TreeSet<>(registered().keySet())).contains(STALE, QUERY);
    for (String job : new String[] {STALE, QUERY}) {
      Class<?> c = Class.forName(job.substring(0, job.indexOf('#')));
      Method m = c.getDeclaredMethod(job.substring(job.indexOf('#') + 1));
      Scheduled s = m.getAnnotation(Scheduled.class);
      assertThat(s).as(job + " 带 @Scheduled").isNotNull();
      assertThat(defaultOf(s.initialDelayString())).as(job + " 首轮延迟").isBetween(1L, 60_000L);
      long fixed = defaultOf(s.fixedDelayString());
      if (STALE.equals(job)) assertThat(fixed).isEqualTo(60_000L);
      else assertThat(fixed).isEqualTo(300_000L);
    }
  }
}
