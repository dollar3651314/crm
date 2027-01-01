package app.crm.monitor.internal;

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
 * B6-7（经验"定时扫描写了没接定时器"）：运行监控每分钟一轮的任务真的登记进调度器；生产默认 1 分钟一轮、首轮 1 分钟。
 * 测试 profile 把间隔和首轮都调成 1 小时（只为不和用例抢，不是关掉），这里也核对登记的是这个值。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b67-monitor-job"})
@ActiveProfiles("test")
class MonitorJobRegisteredTest {
  @Autowired ApplicationContext ctx;

  static long defaultOf(String placeholder) {
    return Long.parseLong(placeholder.substring(placeholder.lastIndexOf(':') + 1, placeholder.length() - 1));
  }

  @Test
  @DisplayName("MonitorJob#run 登记为固定间隔任务；生产默认 1 分钟一轮、首轮 1 分钟")
  void registered() throws Exception {
    List<FixedDelayTask> found = new ArrayList<>();
    for (ScheduledTaskHolder h : ctx.getBeansOfType(ScheduledTaskHolder.class).values()) {
      for (ScheduledTask st : h.getScheduledTasks()) {
        Runnable r = st.getTask().getRunnable();
        // 新版 Spring 会把方法包一层（toString 仍是"类名.方法名"），两种都认
        String name = r instanceof ScheduledMethodRunnable m ? AopUtils.getTargetClass(m.getTarget()).getName() + "." + m.getMethod().getName() : r.toString();
        if (name.equals(MonitorJob.class.getName() + ".run") && st.getTask() instanceof FixedDelayTask f) found.add(f);
      }
    }
    assertThat(found).as("运行监控任务登记了一次").hasSize(1);
    assertThat(found.get(0).getIntervalDuration().toMillis()).as("测试 profile 的间隔").isEqualTo(3_600_000L);
    Scheduled s = MonitorJob.class.getDeclaredMethod("run").getAnnotation(Scheduled.class);
    assertThat(defaultOf(s.fixedDelayString())).isEqualTo(60_000L);
    assertThat(defaultOf(s.initialDelayString())).isEqualTo(60_000L);
  }

  @Test
  @DisplayName("crm-batch-b#1：和钱相关的 7 个定时任务都登记进了\"定时任务太久没跑成\"（间隔取的是测试 profile 里 @Scheduled 同一个占位符的值）")
  void moneyJobsWatched() {
    app.crm.common.monitor.JobRuns runs = ctx.getBean(app.crm.common.monitor.JobRuns.class);
    assertThat(runs.jobs()).extracting(app.crm.common.monitor.JobRuns.Job::name).containsExactly("COMMISSION_CALC", "SETTLEMENT_GATES", "TRANSFER_STALE_SCAN",
        "TRANSFER_UNKNOWN_QUERY", "WITHDRAW_PAYOUT_QUERY", "WITHDRAW_PAYOUT_REDISPATCH", "WITHDRAW_PAYOUT_RETRY");
    assertThat(runs.jobs()).allSatisfy(j -> assertThat(j.interval().toMillis()).as(j.name()).isPositive());
  }

  @Test
  @DisplayName("#329 审查 🟢4：登记时用的占位符（构造函数 @Value）和 @Scheduled 里的是同一批、默认值一字不差（两处手写同一个数字，改一处漏一处就对不上）")
  void moneyJobDefaultsMatch() throws ClassNotFoundException {
    for (String n : java.util.List.of("app.crm.rebate.internal.CommissionCalcJob", "app.crm.rebate.internal.SettlementJob", "app.crm.funds.transfer.TransferJobs",
        "app.crm.funds.withdraw.WithdrawalPayoutJob", "app.crm.payment.deposit.TopUpReconScan")) {
      Class<?> c = Class.forName(n); // 有的类不是 public，按名字取
      java.util.Map<String, String> sched = new java.util.TreeMap<>(), ctor = new java.util.TreeMap<>();
      for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
        org.springframework.scheduling.annotation.Scheduled a = m.getAnnotation(org.springframework.scheduling.annotation.Scheduled.class);
        if (a == null) continue;
        for (String ph : java.util.List.of(a.fixedDelayString(), a.fixedRateString(), a.initialDelayString())) placeholder(ph, sched);
      }
      for (java.lang.reflect.Constructor<?> k : c.getDeclaredConstructors()) {
        for (java.lang.reflect.Parameter p : k.getParameters()) {
          org.springframework.beans.factory.annotation.Value v = p.getAnnotation(org.springframework.beans.factory.annotation.Value.class);
          if (v != null && !v.value().contains("enabled")) placeholder(v.value(), ctor);
        }
      }
      assertThat(sched).as(c.getSimpleName()).isNotEmpty();
      assertThat(ctor).as(c.getSimpleName() + "：构造函数登记用的占位符和默认值 = @Scheduled 里的").isEqualTo(sched);
    }
  }

  /** "${key:default}" → key=default 放进 out（空串不放） */
  private static void placeholder(String ph, java.util.Map<String, String> out) {
    if (ph == null || ph.isEmpty()) return;
    assertThat(ph).startsWith("${").endsWith("}").contains(":");
    String body = ph.substring(2, ph.length() - 1);
    out.put(body.substring(0, body.indexOf(':')), body.substring(body.indexOf(':') + 1));
  }
}
