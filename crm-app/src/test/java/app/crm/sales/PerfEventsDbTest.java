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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * 第 3 批 B3-3 我方登记：sales 的 api 写业绩事件（perf_event，只增不改，唯一 (event_type, source_id)）。
 * 表在外包 B3-3 的 V24 里建：本分支单独基于 staging 时这个类红，合进外包分支后绿。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-perf-events")
@ActiveProfiles("test")
class PerfEventsDbTest {
  @Autowired
  PerfEvents perf;
  @Autowired
  Customers customers;
  @Autowired
  JdbcTemplate jdbc;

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
    assertThat(perf.record(PerfEvents.DEPOSIT, src, c, null, null, at, new BigDecimal("100.12"))).isTrue();
    assertThat(perf.record(PerfEvents.FIRST_DEPOSIT, src, c, null, null, at, new BigDecimal("100.12"))).isTrue();
    assertThat(perf.record(PerfEvents.DEPOSIT, src, c, null, null, at, new BigDecimal("999.00"))).isFalse();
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
    assertThat(perf.record(PerfEvents.DEPOSIT_REVERSED, src, c, null, null, at, new BigDecimal("-100.12"))).isTrue();
    assertThat(perf.record(PerfEvents.FIRST_DEPOSIT_REVERSED, src, c, null, null, at, new BigDecimal("-100.12"))).isTrue();
    assertThat(perf.record(PerfEvents.DEPOSIT_REVERSED, src, c, null, null, at, new BigDecimal("-100.12"))).isFalse();
    List<Map<String, Object>> r = jdbc.queryForList("SELECT event_type, amount FROM perf_event WHERE source_id = ? ORDER BY event_type", src);
    assertThat(r).extracting(m -> m.get("event_type")).containsExactly("DEPOSIT_REVERSED", "FIRST_DEPOSIT_REVERSED");
    for (Map<String, Object> m : r) assertThat((BigDecimal) m.get("amount")).isEqualByComparingTo("-100.12");
  }

  @Test
  @DisplayName("类型、来源为空或超长：抛错、不写")
  void badInput() {
    long c = customer();
    Instant at = Instant.parse("2026-12-17T03:04:05Z");
    assertThatThrownBy(() -> perf.record("", "S1-" + c, c, null, null, at, BigDecimal.ONE)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> perf.record(PerfEvents.DEPOSIT, "x".repeat(65), c, null, null, at, BigDecimal.ONE)).isInstanceOf(IllegalArgumentException.class);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM perf_event WHERE customer_id = ?", Long.class, c)).isZero();
  }
}
