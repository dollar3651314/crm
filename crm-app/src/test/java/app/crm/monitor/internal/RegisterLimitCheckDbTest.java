package app.crm.monitor.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import app.crm.common.error.BizException;
import app.crm.common.monitor.MonitorCounts;
import app.crm.common.param.SystemParams;
import app.crm.identity.internal.PortalRegisterIpLimit;
import app.crm.testsupport.MutableClock;
import app.crm.testsupport.TestClockConfig;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * crm-a-batch#1#9（#304 审查 🟡1）：注册按地址上限改成后台系统参数后改了马上生效；被挡下的地址每小时一条提醒（写明地址段、挡了几次、现在的上限）。
 * 令牌文件单独一个（arch/OpsTokenFileIsolationTest）；时间放在 2032 年，和别的用例的计数小时、Redis 窗口错开。
 * 上限直接写 sys_param（后台接口的确认、审计、范围由 {@code SystemParamsTest} 测），前后恢复。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-reg-limit")
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class RegisterLimitCheckDbTest {
  static final Instant T0 = Instant.parse("2032-05-06T07:10:00Z");

  @Autowired MutableClock clock;
  @Autowired PortalRegisterIpLimit ipLimit;
  @Autowired RegisterLimitCheck check;
  @Autowired SystemParams params;
  @Autowired MonitorCounts counts;
  @Autowired StringRedisTemplate redis;
  @Autowired JdbcTemplate jdbc;

  String ip;
  List<Map<String, Object>> savedParams;

  @BeforeEach
  void setUp() {
    savedParams = jdbc.queryForList("SELECT * FROM sys_param WHERE param_key IN (?, ?)", SystemParams.REGISTER_IP_PER_HOUR, SystemParams.REGISTER_IP_PER_DAY);
    clean();
    ip = "198.51.100." + (1 + (int) (System.nanoTime() % 250));
  }

  @AfterEach
  void clean() {
    jdbc.update("DELETE FROM sys_param WHERE param_key IN (?, ?)", SystemParams.REGISTER_IP_PER_HOUR, SystemParams.REGISTER_IP_PER_DAY);
    if (savedParams != null) {
      for (Map<String, Object> r : savedParams) {
        jdbc.update("INSERT INTO sys_param (param_key, param_value, updated_at, updated_by) VALUES (?,?,?,?)", r.get("param_key"), r.get("param_value"), r.get("updated_at"),
            r.get("updated_by"));
      }
      savedParams = null;
    }
    params.refresh();
    jdbc.update("DELETE FROM mt_alert WHERE category = ?", RegisterLimitCheck.T_REG);
    jdbc.update("DELETE FROM mail_outbox WHERE kind = 'MONITOR_ALERT'");
    counts.flush();
    jdbc.update("DELETE FROM monitor_count");
    var keys = redis.keys("vc:reg-ok:*");
    if (keys != null && !keys.isEmpty()) redis.delete(keys);
    clock.set(T0);
  }

  void limits(int hour, int day) {
    jdbc.update("DELETE FROM sys_param WHERE param_key IN (?, ?)", SystemParams.REGISTER_IP_PER_HOUR, SystemParams.REGISTER_IP_PER_DAY);
    jdbc.update("INSERT INTO sys_param (param_key, param_value, updated_at, updated_by) VALUES (?, ?, UTC_TIMESTAMP(3), NULL), (?, ?, UTC_TIMESTAMP(3), NULL)",
        SystemParams.REGISTER_IP_PER_HOUR, String.valueOf(hour), SystemParams.REGISTER_IP_PER_DAY, String.valueOf(day));
    params.refresh();
  }

  BizException blocked() {
    return catchThrowableOfType(BizException.class, () -> ipLimit.check(ip));
  }

  List<Map<String, Object>> alerts() {
    return jdbc.queryForList("SELECT status, level, title_zh, body_zh, open_key FROM mt_alert WHERE category = ? ORDER BY id", RegisterLimitCheck.T_REG);
  }

  long mails() {
    return jdbc.queryForObject("SELECT COUNT(DISTINCT subject) FROM mail_outbox WHERE kind = 'MONITOR_ALERT'", Long.class);
  }

  @Test
  @DisplayName("主流程：同一地址注册成功 2 个 → 后台把每小时上限从 1000 改成 2（不重启）马上被挡 → 挡 3 次 → 一条提醒写明地址、3 次、每小时 2 个；同一小时不重复")
  void 改了马上生效并提醒() {
    ipLimit.record(ip);
    ipLimit.record(ip);
    assertThatCode(() -> ipLimit.check(ip)).as("测试配置 .env 1000：不挡").doesNotThrowAnyException();
    limits(2, 30);
    for (int i = 0; i < 3; i++) {
      BizException e = blocked();
      assertThat(e).as("第 %d 次", i + 1).isNotNull();
      assertThat(e.status()).isEqualTo(429);
      assertThat(e.code()).isEqualTo("REGISTER_IP_LIMITED");
      assertThat(e.extra()).containsEntry("limit", 2L).containsEntry("window", "hour");
    }
    check.check();
    List<Map<String, Object>> a = alerts();
    assertThat(a).hasSize(1);
    LocalDateTime hour = LocalDateTime.of(2032, 5, 6, 7, 0);
    assertThat(a.get(0).get("open_key")).isEqualTo("MON:MON_REG_IP:" + ip + "@" + hour);
    assertThat(a.get(0).get("level")).isEqualTo("MEDIUM");
    assertThat((String) a.get(0).get("title_zh")).contains(ip).contains("已挡 3 次");
    assertThat((String) a.get(0).get("body_zh")).contains("每小时 2 个").contains("每天 30 个").contains("设置 › 系统参数");
    assertThat(mails()).isEqualTo(1);
    // 同一小时再挡、再判：还是这一条、不再发信
    blocked();
    check.check();
    assertThat(alerts()).hasSize(1);
    assertThat(mails()).isEqualTo(1);
    // 调高（推介会）：马上不挡
    limits(10, 30);
    assertThatCode(() -> ipLimit.check(ip)).doesNotThrowAnyException();
  }

  @Test
  @DisplayName("按小时去重：下一个小时还被挡（这次是每天的上限）→ 新的一条、上一小时那条自动关；没被挡的地址不提醒；IPv6 按 /64 写地址段")
  void 每小时一条() {
    limits(2, 2);
    ipLimit.record(ip);
    ipLimit.record(ip);
    blocked();
    check.check();
    assertThat(alerts()).hasSize(1);
    clock.set(T0.plus(Duration.ofHours(1)));
    BizException e = blocked();
    assertThat(e).isNotNull();
    assertThat(e.extra()).containsEntry("window", "day");
    String v6 = "2001:db8:77:88::5";
    limits(1, 2);
    ipLimit.record(v6);
    catchThrowableOfType(BizException.class, () -> ipLimit.check("2001:db8:77:88::9"));
    check.check();
    List<Map<String, Object>> a = alerts();
    assertThat(a).extracting(m -> m.get("status") + " " + m.get("open_key")).containsExactly(
        "ACK MON:MON_REG_IP:" + ip + "@2032-05-06T07:00",
        "OPEN MON:MON_REG_IP:" + ip + "@2032-05-06T08:00",
        "OPEN MON:MON_REG_IP:2001:db8:77:88::/64@2032-05-06T08:00");
    assertThat((String) a.get(1).get("title_zh")).contains("已挡 1 次");
  }
}
