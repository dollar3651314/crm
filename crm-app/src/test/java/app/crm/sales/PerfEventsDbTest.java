package app.crm.sales;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.customer.api.Customers;
import app.crm.sales.api.PerfEvents;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import app.crm.arch.TestRows;
import app.crm.testsupport.MutableClock;
import app.crm.testsupport.TestClockConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * 第 3 批 B3-3 我方登记：sales 的 api 写业绩事件（perf_event，只增不改，唯一 (event_type, source_id)）。
 * 表在外包 B3-3 的 V24 里建：本分支单独基于 staging 时这个类红，合进外包分支后绿。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-perf-events")
@ActiveProfiles("test")
@Import(TestClockConfig.class)
@org.junit.jupiter.api.extension.ExtendWith(TestRows.CleanupAfterClass.class)
class PerfEventsDbTest {
  @Autowired
  PerfEvents perf;
  @Autowired
  Customers customers;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  MutableClock clock;
  /** 本类造的销售（边界用例用），收尾先删分配段再删员工 */
  final List<Long> staff = new java.util.ArrayList<>();

  /*
   * crm-a-batch#2#4：类结束删掉能删的行（TestRows.CleanupAfterClass）（没写业绩事件的客户、员工；写了业绩事件的客户被只增表 perf_event 的外键挡住、留下，存量名单 3 行不变）。
   * 时钟样本是共用表、别的类也读（#294 第 2 轮 CI 红就是残留样本），本类前后都清。
   */
  @BeforeEach
  void setUp() {
    jdbc.update("DELETE FROM clock_sample");
  }

  @AfterEach
  void tearDown() {
    jdbc.update("DELETE FROM clock_sample");
    for (Long s : staff) {
      jdbc.update("DELETE FROM sales_assignment_log WHERE sales_id = ?", s);
      jdbc.update("DELETE FROM staff WHERE id = ?", s);
    }
    staff.clear();
    clock.set(Instant.parse("2026-12-09T08:00:00Z"));
  }

  private long sales(String name) {
    String email = "perf-sales-" + System.nanoTime() + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at)"
        + " SELECT ?,?,?, id, 'ACTIVE', ?, ? FROM role ORDER BY id LIMIT 1", email, email, name, "$2a$10$abcdefghijklmnopqrstuv", LocalDateTime.of(2026, 12, 17, 2, 0));
    long id = jdbc.queryForObject("SELECT id FROM staff WHERE email_lc = ?", Long.class, email);
    staff.add(id);
    return id;
  }

  private long customer() {
    String email = "perf-" + System.nanoTime() + "@example.test";
    return customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "业绩客户",
        null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 17, 2, 0)));
  }

  @Test
  @DisplayName("写入金和首次入金两条：字段照传，event_mt5_utc = 事件时刻（UTC），server_day 按事件时刻算；同一 (类型, 来源) 再写返回 false、不多一行")
  void recordThenDuplicate() {
    long c = customer();
    String src = "DEP-" + System.nanoTime();
    Instant at = Instant.parse("2026-12-17T03:04:05Z");
    assertThat(perf.record(PerfEvents.DEPOSIT, src, c, at, new BigDecimal("100.12"))).isTrue();
    assertThat(perf.record(PerfEvents.FIRST_DEPOSIT, src, c, at, new BigDecimal("100.12"))).isTrue();
    assertThat(perf.record(PerfEvents.DEPOSIT, src, c, at, new BigDecimal("999.00"))).isFalse();
    List<Map<String, Object>> r = jdbc.queryForList(
        "SELECT event_type, customer_id, sales_id, team_id, DATE_FORMAT(event_mt5_utc, '%Y-%m-%d %H:%i:%s') AS at_utc, CAST(server_day AS CHAR) AS day, amount"
            + " FROM perf_event WHERE source_id = ? ORDER BY event_type", src);
    assertThat(r).extracting(m -> m.get("event_type")).containsExactly("DEPOSIT", "FIRST_DEPOSIT");
    for (Map<String, Object> m : r) {
      assertThat(((Number) m.get("customer_id")).longValue()).isEqualTo(c);
      assertThat(m.get("sales_id")).isNull();
      assertThat(m.get("team_id")).isNull();
      assertThat(m.get("at_utc")).isEqualTo("2026-12-17 03:04:05");
      assertThat(m.get("day")).isEqualTo(String.valueOf(app.crm.common.time.ServerTime.serverDay(at)));
      assertThat((BigDecimal) m.get("amount")).isEqualByComparingTo("100.12");
    }
  }

  @Test
  @DisplayName("B3-4 冲正：入金冲正、首次入金冲正两条负数照写（amount = −金额，source_id = 被冲正的入金单号）；同一笔再冲正返回 false、不多一行")
  void reversedNegative() {
    long c = customer();
    String src = "DEP-" + System.nanoTime();
    Instant at = Instant.parse("2026-12-17T05:00:00Z");
    assertThat(perf.record(PerfEvents.DEPOSIT_REVERSED, src, c, at, new BigDecimal("-100.12"))).isTrue();
    assertThat(perf.record(PerfEvents.FIRST_DEPOSIT_REVERSED, src, c, at, new BigDecimal("-100.12"))).isTrue();
    assertThat(perf.record(PerfEvents.DEPOSIT_REVERSED, src, c, at, new BigDecimal("-100.12"))).isFalse();
    List<Map<String, Object>> r = jdbc.queryForList("SELECT event_type, amount FROM perf_event WHERE source_id = ? ORDER BY event_type", src);
    assertThat(r).extracting(m -> m.get("event_type")).containsExactly("DEPOSIT_REVERSED", "FIRST_DEPOSIT_REVERSED");
    for (Map<String, Object> m : r) assertThat((BigDecimal) m.get("amount")).isEqualByComparingTo("-100.12");
  }

  /**
   * crm-a-batch#2#4（#294 审查 🟡4）主流程：换销售 → 换之后发生的入金、出金、平仓、首个真实账号记给新销售，之前的记给原销售，边界按同一把 MT5 时钟判。
   * 偏差故意不是 0（+7.3 秒）：按 crm 时钟判（改动前出金完成、冲正、恢复补记的写法）在"之后 1 秒"那几条会记给原销售；把成交时刻再加偏差也会记错。
   */
  @Test
  @DisplayName("crm-a-batch#2#4：换销售边界 T 前后各 1 秒——入金 / 出金（现在发生，recordNow）、平仓（MT5 成交时刻，record）、首个真实账号（crm 时钟记的发出时刻，recordAtCrmTime）都按 MT5 时钟归属；记录时刻是 crm 时钟")
  void boundaryUsesMt5Clock() {
    long c = customer();
    long a = sales("原销售");
    long b = sales("新销售");
    LocalDateTime t = LocalDateTime.of(2026, 12, 17, 6, 0, 10);
    jdbc.update("INSERT INTO sales_assignment_log (customer_id, sales_id, source, effective_from_mt5_utc, effective_to_mt5_utc, created_at) VALUES (?,?,'POOL',NULL,?,?)",
        c, a, t, t);
    jdbc.update("INSERT INTO sales_assignment_log (customer_id, sales_id, source, effective_from_mt5_utc, effective_to_mt5_utc, created_at) VALUES (?,?,'HANDOVER',?,NULL,?)",
        c, b, t, t);
    // MT5 比 crm 快 7.3 秒
    jdbc.update("INSERT INTO clock_sample (sampled_at_utc, mt5_server_time, rtt_ms, skew_ms) VALUES (?, ?, 0, 7300)",
        LocalDateTime.of(2026, 12, 17, 5, 59, 0), LocalDateTime.of(2026, 12, 17, 8, 59, 7));
    String k = "B-" + System.nanoTime() + "-";

    // crm 06:00:01.700 → MT5 06:00:09.000 = T − 1 秒
    clock.set(Instant.parse("2026-12-17T06:00:01.700Z"));
    assertThat(perf.recordNow(PerfEvents.DEPOSIT, k + "D1", c, new BigDecimal("10.00"))).isTrue();
    assertThat(perf.recordNow(PerfEvents.WITHDRAW, k + "W1", c, new BigDecimal("-5.00"))).isTrue();
    // crm 06:00:03.700 → MT5 06:00:11.000 = T + 1 秒
    clock.set(Instant.parse("2026-12-17T06:00:03.700Z"));
    assertThat(perf.recordNow(PerfEvents.DEPOSIT, k + "D2", c, new BigDecimal("20.00"))).isTrue();
    assertThat(perf.recordNow(PerfEvents.WITHDRAW, k + "W2", c, new BigDecimal("-6.00"))).isTrue();
    // 平仓按 MT5 成交时刻原样（现在已经过了 T，成交在 T 前 1 秒的照样记给原销售；不再加偏差）
    assertThat(perf.record(PerfEvents.CLOSE, k + "C1", c, t.minusSeconds(1).toInstant(java.time.ZoneOffset.UTC), new BigDecimal("0.10"))).isTrue();
    assertThat(perf.record(PerfEvents.CLOSE, k + "C2", c, t.plusSeconds(1).toInstant(java.time.ZoneOffset.UTC), new BigDecimal("0.20"))).isTrue();
    // 首个真实账号：crm 时钟记的发出时刻，换成 MT5 时钟（+7.3 秒、取整到秒）再找段
    assertThat(perf.recordAtCrmTime(PerfEvents.FIRST_ACCOUNT, k + "F1", c, Instant.parse("2026-12-17T06:00:01.700Z"), BigDecimal.ONE)).isTrue();
    assertThat(perf.recordAtCrmTime(PerfEvents.FIRST_ACCOUNT, k + "F2", c, Instant.parse("2026-12-17T06:00:03.700Z"), BigDecimal.ONE)).isTrue();

    Map<String, Long> who = new java.util.TreeMap<>();
    Map<String, String> when = new java.util.TreeMap<>();
    for (Map<String, Object> m : jdbc.queryForList("SELECT source_id, sales_id, DATE_FORMAT(event_mt5_utc, '%H:%i:%s') AS at_utc,"
        + " DATE_FORMAT(created_at, '%H:%i:%s.%f') AS created FROM perf_event WHERE source_id LIKE ?", k + "%")) {
      String id = ((String) m.get("source_id")).substring(k.length());
      who.put(id, ((Number) m.get("sales_id")).longValue());
      when.put(id, (String) m.get("at_utc"));
      if (id.equals("D2")) assertThat((String) m.get("created")).as("记录时刻 = crm 时钟（不是 MT5 时钟）").startsWith("06:00:03.700");
    }
    assertThat(who).as("T 前 1 秒记给原销售、T 后 1 秒记给新销售").containsExactlyInAnyOrderEntriesOf(Map.of(
        "D1", a, "W1", a, "C1", a, "F1", a, "D2", b, "W2", b, "C2", b, "F2", b));
    assertThat(when).containsExactlyInAnyOrderEntriesOf(Map.of(
        "D1", "06:00:09", "W1", "06:00:09", "C1", "06:00:09", "F1", "06:00:09", "D2", "06:00:11", "W2", "06:00:11", "C2", "06:00:11", "F2", "06:00:11"));
  }

  @Test
  @DisplayName("类型、来源为空或超长：抛错、不写")
  void badInput() {
    long c = customer();
    Instant at = Instant.parse("2026-12-17T03:04:05Z");
    assertThatThrownBy(() -> perf.record("", "S1-" + c, c, at, BigDecimal.ONE)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> perf.record(PerfEvents.DEPOSIT, "x".repeat(65), c, at, BigDecimal.ONE)).isInstanceOf(IllegalArgumentException.class);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM perf_event WHERE customer_id = ?", Long.class, c)).isZero();
  }
}
