package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * 机器检查（crm-review-scope-gate-flaky#1）：测试连接池不能回到"空闲 0 + 管家 30 秒"。
 *
 * <p>HikariCP 7.0.2 / 7.1.0 在 minimum-idle 为 0 时有竞态：8 个线程同时借、池里有刚还回的空闲连接时，建连接的任务看到"等的人 ≤ 空闲"就不建，
 * 最后一个借的人又以为有任务在排，池停在 7 个、1 个线程一直等到 connectionTimeout（30 秒）。并发闸门只等 20 秒（契约 H 的
 * "不同的链同时发起都成功"在 CI 上就这样红过）。留 1 个空闲后，管家每轮都会给卡住的线程补建；管家默认 30 秒一轮，要压到闸门等待以内。
 */
class TestPoolConfigTest {
  /** 并发闸门（testsupport/LockWaits）等排队的时间 */
  static final long GATE_WAIT_MS = 20_000;

  /** 不合格的地方；空表示合格 */
  static List<String> problems(Object minimumIdle, String housekeepingPeriodMs) {
    List<String> out = new ArrayList<>();
    if (!(minimumIdle instanceof Integer m) || m < 1) {
      out.add("application-test.yml 的 spring.datasource.hikari.minimum-idle 要 ≥ 1（现在 " + minimumIdle + "）：为 0 时卡住的线程没人给建连接");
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

  @SuppressWarnings("unchecked")
  static Object minimumIdleInTestProfile() throws Exception {
    try (InputStream in = TestPoolConfigTest.class.getResourceAsStream("/application-test.yml")) {
      Map<String, Object> root = new Yaml().load(in);
      Map<String, Object> spring = (Map<String, Object>) root.get("spring");
      Map<String, Object> ds = (Map<String, Object>) spring.get("datasource");
      Map<String, Object> hikari = (Map<String, Object>) ds.get("hikari");
      return hikari.get("minimum-idle");
    }
  }

  @Test
  @DisplayName("测试连接池：minimum-idle ≥ 1，管家周期 ≤ 闸门等待的四分之一（HikariCP 空闲 0 时等连接的线程会没人给建）")
  void poolConfig() throws Exception {
    assertThat(problems(minimumIdleInTestProfile(), System.getProperty("com.zaxxer.hikari.housekeeping.periodMs"))).isEmpty();
  }

  @Test
  @DisplayName("绕过用例：空闲 0、没设管家周期、管家周期太长、写成字符串，检查都要报")
  void rejectsBypasses() {
    assertThat(problems(0, "1000")).hasSize(1);
    assertThat(problems(1, null)).hasSize(1);
    assertThat(problems(1, "30000")).hasSize(1);
    assertThat(problems("1", "1000")).hasSize(1);
    assertThat(problems(null, null)).hasSize(2);
    assertThat(problems(1, "1000")).isEmpty();
  }
}
