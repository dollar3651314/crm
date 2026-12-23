package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySource;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.test.context.ActiveProfiles;

/**
 * 机器检查（crm-review-scope-gate-flaky#1；#190 审查 🟡2 改成读上下文里真正生效的值）：测试连接池不能回到"空闲 0 + 管家 30 秒"。
 *
 * <p>HikariCP 7.0.2 / 7.1.0 在 minimum-idle 为 0 时有竞态：8 个线程同时借、池里有刚还回的空闲连接时，建连接的任务看到"等的人 ≤ 空闲"就不建，
 * 最后一个借的人又以为有任务在排，池停在 7 个、1 个线程一直等到 connectionTimeout（30 秒）。并发闸门只等 20 秒。留 1 个空闲后，管家每轮都会给
 * 卡住的线程补建；管家默认 30 秒一轮，要压到闸门等待以内。
 *
 * <p>以前读 application-test.yml 原文，驼峰写法（minimumIdle）、@TestPropertySource、环境变量都能绕过；现在读测试上下文里 {@link HikariDataSource}
 * 的 {@code getMinimumIdle()}，不管值从哪儿来都按最后生效的核。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-pool-config")
@ActiveProfiles("test")
class TestPoolConfigTest {
  /** 并发闸门（testsupport/LockWaits）等排队的时间 */
  static final long GATE_WAIT_MS = 20_000;

  @Autowired
  DataSource dataSource;

  /** 不合格的地方；空表示合格 */
  static List<String> problems(int minimumIdle, String housekeepingPeriodMs) {
    List<String> out = new ArrayList<>();
    if (minimumIdle < 1) {
      out.add("测试连接池 minimum-idle 要 ≥ 1（现在生效的是 " + minimumIdle + "）：为 0 时卡住的线程没人给建连接");
    }
    long period;
    try {
      period = Long.parseLong(String.valueOf(housekeepingPeriodMs));
    } catch (NumberFormatException e) {
      period = 30_000;
    }
    if (period > GATE_WAIT_MS / 4) {
      out.add("surefire 要设 com.zaxxer.hikari.housekeeping.periodMs ≤ " + GATE_WAIT_MS / 4 + "（现在 " + housekeepingPeriodMs
          + "，没设按默认 30000）：管家补建连接要在并发闸门等待以内");
    }
    return out;
  }

  /** 按 Spring 的规则把这些配置源（排前面的优先）绑成连接池，返回生效的 minimum-idle：和上下文建池走同一套绑定（宽松名字、优先级） */
  static int boundMinimumIdle(Iterable<ConfigurationPropertySource> sources) {
    HikariDataSource ds = new HikariDataSource();
    try {
      new Binder(sources).bind("spring.datasource.hikari", Bindable.ofInstance(ds));
      return ds.getMinimumIdle();
    } finally {
      ds.close();
    }
  }

  @Test
  @DisplayName("测试上下文里真正生效的连接池：minimum-idle ≥ 1，管家周期 ≤ 闸门等待的四分之一（HikariCP 空闲 0 时等连接的线程会没人给建）")
  void poolConfig() throws Exception {
    HikariDataSource hikari = dataSource.unwrap(HikariDataSource.class);
    assertThat(problems(hikari.getMinimumIdle(), System.getProperty("com.zaxxer.hikari.housekeeping.periodMs"))).isEmpty();
  }

  @Test
  @DisplayName("绕过用例：驼峰写法 minimumIdle、优先级更高的配置源（@TestPropertySource 同理）、环境变量 SPRING_DATASOURCE_HIKARI_MINIMUMIDLE 改成 0 都要报；没设管家周期、周期太长也报")
  void rejectsBypasses() {
    MapConfigurationPropertySource yml = new MapConfigurationPropertySource(Map.of("spring.datasource.hikari.minimum-idle", "1",
        "spring.datasource.hikari.maximum-pool-size", "10"));
    assertThat(problems(boundMinimumIdle(List.of(yml)), "1000")).as("对照：yml 写 1").isEmpty();
    // 驼峰写法（审查实测原来读 yml 原文时这条没红）
    assertThat(problems(boundMinimumIdle(List.of(new MapConfigurationPropertySource(Map.of("spring.datasource.hikari.minimumIdle", "0")))), "1000"))
        .as("驼峰 minimumIdle: 0").hasSize(1);
    // 优先级更高的配置源盖过 yml（@TestPropertySource、@SpringBootTest(properties) 都排在 yml 前面）
    MapConfigurationPropertySource override = new MapConfigurationPropertySource(Map.of("spring.datasource.hikari.minimum-idle", "0"));
    assertThat(problems(boundMinimumIdle(List.of(override, yml)), "1000")).as("更高优先级的配置源写 0").hasSize(1);
    // 环境变量（Spring 按宽松名字认 SPRING_DATASOURCE_HIKARI_MINIMUMIDLE）
    // （配置源名字要是 systemEnvironment，Spring 才按环境变量的宽松名字认；顺序和真上下文一样：环境变量在 yml 前面）
    MutablePropertySources envAndYml = new MutablePropertySources();
    envAndYml.addLast(new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
        Map.of("SPRING_DATASOURCE_HIKARI_MINIMUMIDLE", "0")));
    envAndYml.addLast(new MapPropertySource("yml", Map.of("spring.datasource.hikari.minimum-idle", "1")));
    assertThat(problems(boundMinimumIdle(ConfigurationPropertySources.from(envAndYml)), "1000")).as("环境变量写 0").hasSize(1);
    // 管家周期
    assertThat(problems(1, null)).as("没设管家周期").hasSize(1);
    assertThat(problems(1, "30000")).as("管家周期 30 秒").hasSize(1);
  }
}
