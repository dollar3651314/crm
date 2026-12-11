package app.crm.notify.mail;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.notify.internal.MailOutbox;
import app.crm.testsupport.TestClockConfig;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * 测试里邮件发送任务不自己跑（PR #15 测试审查 🟡4，C57 找根因）：以前 initialDelay 写死 5 秒，测试配置只把间隔改成 1 小时，
 * 每个上下文起来 5 秒后后台照样发一轮，和用例里手动 flush 抢同一封信（Reset2faTest.AC_14_63 偶发收到 0 封）。
 * 这里单独起一个新上下文（token-file 和别的用例类不同），上下文刚起来就放一封待发的信，故意等到起来后 7 秒还看它没被动过。
 * 改之前（initialDelay = 5000）这条会失败：信在第 5 秒被后台取走。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-mail-scheduler")
@ActiveProfiles("test")
@Import({TestClockConfig.class, MailOutboxSchedulerTest.Started.class})
class MailOutboxSchedulerTest {

  /** 记下上下文刷新完的时刻：@Scheduled 的任务就是这时排上的，initialDelay 从这时算 */
  @TestConfiguration
  static class Started {
    static volatile long at;

    @EventListener(ContextRefreshedEvent.class)
    void refreshed() {
      if (at == 0) at = System.currentTimeMillis();
    }
  }

  @Autowired
  MailOutbox mail;
  @Autowired
  JdbcTemplate jdbc;

  @Test
  @DisplayName("PR #15 测试审查 🟡4：上下文起来 7 秒内，后台发送任务一次都不跑——刚起来时放进去的待发信 7 秒后还是待发、一次都没试过")
  void 测试里后台发送任务不自己跑() throws Exception {
    assertThat(Started.at).as("上下文刷新的时刻").isPositive();
    long age = System.currentTimeMillis() - Started.at;
    assertThat(age).as("要在后台第一轮（以前是起来后 5 秒）之前放进待发信，否则这条测不出来").isLessThan(4_000);
    String to = "sched" + System.nanoTime() + "@example.test";
    mail.enqueueRaw("TEST", to, "主题", "正文");
    while (System.currentTimeMillis() < Started.at + 7_000) Thread.sleep(100);
    Map<String, Object> row = jdbc.queryForMap("SELECT status, attempts FROM mail_outbox WHERE to_addr = ?", to);
    assertThat(row.get("status")).as("起来 7 秒后这封信还没被后台动过").isEqualTo("PENDING");
    assertThat(((Number) row.get("attempts")).intValue()).isZero();
    jdbc.update("UPDATE mail_outbox SET status = 'FAILED' WHERE to_addr = ?", to);
  }
}
