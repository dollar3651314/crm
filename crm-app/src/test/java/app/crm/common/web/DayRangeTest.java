package app.crm.common.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 快捷时间的毫秒级边界（PR #18 测试审查 🟢1：审查人的探针收成正式用例；时钟注入，不用 sleep）。服务器日 = 纽约时间 + 7 小时：
 * 冬令时一天从 UTC 22:00 开始，美国夏令时期间从 UTC 21:00 开始。范围是 [startUtc, endUtc)。
 */
class DayRangeTest {
  static Clock at(String instant) {
    return Clock.fixed(Instant.parse(instant), ZoneOffset.UTC);
  }

  static boolean in(DayRange r, String utc) {
    LocalDateTime t = LocalDateTime.ofInstant(Instant.parse(utc), ZoneOffset.UTC);
    return !t.isBefore(r.startUtc()) && t.isBefore(r.endUtc());
  }

  @Test
  @DisplayName("冬令时：服务器日 2026-12-09 从 2026-12-08T22:00:00.000Z 开始；前一毫秒不在\"今天\"、在\"近 7 天\"；近 7 天下界 2026-12-02T22:00:00.000Z 含、前一毫秒不含；结束是下一天开始（不含）")
  void 冬令时边界() {
    Clock c = at("2026-12-09T08:00:00Z");
    DayRange today = DayRange.of(DayRange.TODAY, null, null, c);
    assertThat(today.from()).isEqualTo(LocalDate.of(2026, 12, 9));
    assertThat(in(today, "2026-12-08T22:00:00.000Z")).isTrue();
    assertThat(in(today, "2026-12-08T21:59:59.999Z")).isFalse();
    assertThat(in(today, "2026-12-09T21:59:59.999Z")).isTrue();
    assertThat(in(today, "2026-12-09T22:00:00.000Z")).isFalse();
    DayRange d7 = DayRange.of(DayRange.D7, null, null, c);
    assertThat(d7.from()).isEqualTo(LocalDate.of(2026, 12, 3));
    assertThat(in(d7, "2026-12-08T21:59:59.999Z")).isTrue();
    assertThat(in(d7, "2026-12-02T22:00:00.000Z")).isTrue();
    assertThat(in(d7, "2026-12-02T21:59:59.999Z")).isFalse();
  }

  @Test
  @DisplayName("美国夏令时开始那天（2026-03-08）：服务器日 2026-03-09 从 2026-03-08T21:00:00.000Z 开始，前一毫秒是前一天")
  void 夏令时边界() {
    DayRange today = DayRange.of(DayRange.TODAY, null, null, at("2026-03-09T05:00:00Z"));
    assertThat(today.from()).isEqualTo(LocalDate.of(2026, 3, 9));
    assertThat(in(today, "2026-03-08T21:00:00.000Z")).isTrue();
    assertThat(in(today, "2026-03-08T20:59:59.999Z")).isFalse();
    DayRange before = DayRange.of(DayRange.TODAY, null, null, at("2026-03-08T20:59:59.999Z"));
    assertThat(before.from()).isEqualTo(LocalDate.of(2026, 3, 8));
  }

  @Test
  @DisplayName("时钟正好在服务器日零点前一毫秒，\"今天\"是前一天；到零点那一毫秒换成新的一天；\"全部\" = 今天往前推 12 个月（含）")
  void 零点前后() {
    assertThat(DayRange.of(DayRange.TODAY, null, null, at("2026-12-09T21:59:59.999Z")).from()).isEqualTo(LocalDate.of(2026, 12, 9));
    assertThat(DayRange.of(DayRange.TODAY, null, null, at("2026-12-09T22:00:00.000Z")).from()).isEqualTo(LocalDate.of(2026, 12, 10));
    DayRange all = DayRange.of(DayRange.ALL, null, null, at("2026-12-09T08:00:00Z"));
    assertThat(all.from()).isEqualTo(LocalDate.of(2025, 12, 9));
    assertThat(all.to()).isEqualTo(LocalDate.of(2026, 12, 9));
    assertThat(DayRange.ofAllowingAll(DayRange.ALL, null, null, at("2026-12-09T08:00:00Z")).from()).as("通知中心的全部不限时间").isNull();
  }
}
