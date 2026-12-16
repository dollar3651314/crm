package app.crm.tradeacct;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.customer.api.Customers;
import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.scheduling.config.Task;
import org.springframework.scheduling.support.ScheduledMethodRunnable;
import org.springframework.test.context.ActiveProfiles;

/**
 * 🔴G / R-03-09 / R-15-07：恢复扫描真的接上了定时器——不只测扫描方法本身。
 * <ol>
 *   <li>容器里登记的定时任务（{@link ScheduledTaskHolder}）里有 {@code MtOpenJob.run}、{@code MtLeverageJob.run}；</li>
 *   <li>它们的 {@code @Scheduled} 主配置默认值：每分钟一轮、启动后 ≤ 60 秒跑第一轮（以前开户扫描默认 3600000 = 启动 1 小时后才跑）；
 *       {@code application.yml} 没有把它们改回 1 小时（测试配置单独设 1 小时，让用例手动调）；</li>
 *   <li>直接调这两个任务一次，停在半路的单真的被推进了（任务体调的就是扫描）。</li>
 * </ol>
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-mt-jobs", "mt.gateway.token=test-token"})
@ActiveProfiles("test")
class MtRecoveryJobsTest {
  static final Set<String> JOBS = Set.of("app.crm.tradeacct.internal.MtOpenJob#run", "app.crm.tradeacct.internal.MtLeverageJob#run");

  @Autowired
  ApplicationContext ctx;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  Customers customers;

  /** 容器里所有登记了的定时任务：类#方法 → 任务 */
  Map<String, Task> registered() {
    Map<String, Task> out = new HashMap<>();
    for (ScheduledTaskHolder h : ctx.getBeansOfType(ScheduledTaskHolder.class).values()) {
      for (ScheduledTask st : h.getScheduledTasks()) {
        // Spring 6.2+ 把 ScheduledMethodRunnable 包进 Task.OutcomeTrackingRunnable，toString 仍是“声明类.方法名”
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
    // ${key:default}
    int colon = placeholder.lastIndexOf(':');
    return Long.parseLong(placeholder.substring(colon + 1, placeholder.length() - 1));
  }

  static String keyOf(String placeholder) {
    return placeholder.substring(2, placeholder.lastIndexOf(':'));
  }

  @Test
  @DisplayName("两个恢复扫描都登记成定时任务；主配置每分钟一轮、启动后 ≤ 60 秒第一轮，application.yml 没改回 1 小时")
  void jobsAreScheduled() throws Exception {
    assertThat(new TreeSet<>(registered().keySet())).as("容器里登记的定时任务").containsAll(JOBS);
    String mainYml = RepoFiles.mainApplicationYml();
    for (String job : JOBS) {
      Class<?> c = Class.forName(job.substring(0, job.indexOf('#')));
      Method m = c.getDeclaredMethod("run");
      Scheduled s = m.getAnnotation(Scheduled.class);
      assertThat(s).as(job + " 带 @Scheduled").isNotNull();
      assertThat(defaultOf(s.fixedDelayString())).as(job + " 每轮间隔默认值（毫秒）").isLessThanOrEqualTo(60_000);
      assertThat(defaultOf(s.initialDelayString())).as(job + " 第一轮延迟默认值（毫秒）").isBetween(1L, 60_000L);
      String key = keyOf(s.initialDelayString());
      String leaf = key.substring(key.lastIndexOf('.') + 1);
      assertThat(mainYml).as("application.yml 不要覆盖 " + key + "（测试配置里另设）").doesNotContain(leaf);
    }
  }

  @Test
  @DisplayName("AC-03-53 / AC-15-54 调一次两个定时任务：改杠杆、开户停在发送中超 30 秒的都转不明（开户的号池也跟着转）")
  void jobsRunTheScans() throws Exception {
    String email = "jobs" + System.nanoTime() + "@example.test";
    long cid = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "定时任务用例", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 13, 5, 0)));
    long login = jdbc.queryForObject("SELECT MIN(login) FROM mt_login_pool WHERE status = 'FREE'", Long.class);
    LocalDateTime old = LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(2);
    jdbc.update("UPDATE mt_login_pool SET status = 'SENT', reserved_at = ?, sent_at = ? WHERE login = ?", old, old, login);
    jdbc.update("INSERT INTO mt_leverage_order (order_no, customer_id, login, from_leverage, to_leverage, status, created_at, approved_at, sent_at)"
        + " VALUES ('LEV-T-JOB', ?, 8299999, 100, 200, 'SENDING', ?, ?, ?)", cid, old, old, old);
    jdbc.update("INSERT INTO mt_open_order (order_no, customer_id, group_name, leverage, status, login, created_at, sent_at) VALUES ('OPN-T-JOB', ?, 'real\\\\standard', 100, 'SENDING', ?, ?, ?)",
        cid, login, old, old);
    try {
      Map<String, Task> tasks = registered();
      for (String job : JOBS) tasks.get(job).getRunnable().run();
      assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE order_no = 'LEV-T-JOB'", String.class)).isEqualTo("UNKNOWN");
      assertThat(jdbc.queryForObject("SELECT status FROM mt_open_order WHERE order_no = 'OPN-T-JOB'", String.class)).isEqualTo("UNKNOWN");
      assertThat(jdbc.queryForObject("SELECT status FROM mt_login_pool WHERE login = ?", String.class, login)).isEqualTo("UNKNOWN");
    } finally {
      jdbc.update("DELETE FROM mt_leverage_order WHERE order_no = 'LEV-T-JOB'");
      jdbc.update("DELETE FROM mt_open_order WHERE order_no = 'OPN-T-JOB'");
      jdbc.update("UPDATE mt_login_pool SET status = 'FREE', reserved_at = NULL, sent_at = NULL, used_at = NULL, void_reason = NULL WHERE login = ?", login);
      jdbc.update("DELETE FROM customer_notice WHERE customer_id = ?", cid);
      jdbc.update("DELETE FROM customer WHERE id = ?", cid);
    }
  }
}
