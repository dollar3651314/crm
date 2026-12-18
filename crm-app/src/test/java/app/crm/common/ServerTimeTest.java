package app.crm.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.time.ServerTime;
import app.crm.common.time.ServerTime.Pass;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

/** 服务器时间换算（技术方案 10.1～10.3，说明书 34 的 T- 规则），断言写死时刻。 */
class ServerTimeTest {

  @Test
  void 冬令GMT加2_夏令GMT加3() {
    assertThat(ServerTime.offsetHours(Instant.parse("2026-12-09T10:00:00Z"))).isEqualTo(2);
    assertThat(ServerTime.offsetHours(Instant.parse("2026-07-01T10:00:00Z"))).isEqualTo(3);
    assertThat(ServerTime.toWall(Instant.parse("2026-12-09T22:00:00Z"))).isEqualTo(LocalDateTime.parse("2026-12-10T00:00:00"));
    assertThat(ServerTime.serverDay(Instant.parse("2026-12-09T21:59:59Z"))).isEqualTo(LocalDate.parse("2026-12-09"));
    assertThat(ServerTime.serverDay(Instant.parse("2026-12-09T22:00:00Z"))).isEqualTo(LocalDate.parse("2026-12-10"));
  }

  @Test
  void 夏令时结束那天08点出现两遍_要说明是第几遍() {
    LocalDateTime wall = LocalDateTime.parse("2026-11-01T08:30:00");
    assertThat(ServerTime.toUtc(wall, Pass.FIRST)).isEqualTo(Instant.parse("2026-11-01T05:30:00Z"));
    assertThat(ServerTime.toUtc(wall, Pass.SECOND)).isEqualTo(Instant.parse("2026-11-01T06:30:00Z"));
    assertThatThrownBy(() -> ServerTime.toUtc(wall, null)).hasMessageContaining("两遍");
    // 那一天 25 小时（T-10）
    LocalDate day = LocalDate.parse("2026-11-01");
    assertThat(Duration.between(ServerTime.dayStartUtc(day), ServerTime.dayEndUtc(day)).toHours()).isEqualTo(25);
  }

  @Test
  void 夏令时开始那天09点不存在_那天23小时() {
    assertThatThrownBy(() -> ServerTime.toUtc(LocalDateTime.parse("2027-03-14T09:30:00"), null)).hasMessageContaining("不存在");
    LocalDate day = LocalDate.parse("2027-03-14");
    assertThat(ServerTime.dayStartUtc(day)).isEqualTo(Instant.parse("2027-03-13T22:00:00Z"));
    assertThat(Duration.between(ServerTime.dayStartUtc(day), ServerTime.dayEndUtc(day)).toHours()).isEqualTo(23);
  }

  @Test
  void MT5秒数是墙上时间当UTC数() {
    assertThat(ServerTime.fromMt5Seconds(Instant.parse("2026-12-09T10:00:00Z").getEpochSecond())).isEqualTo(LocalDateTime.parse("2026-12-09T10:00:00"));
  }

  @Test
  void UTC换成MT5秒数_冬令加2小时_夏令加3小时_切换前后各一秒() {
    Instant winter = Instant.parse("2026-12-17T08:00:00Z");
    assertThat(ServerTime.toMt5Seconds(winter)).isEqualTo(winter.getEpochSecond() + 2 * 3600);
    Instant summer = Instant.parse("2026-07-01T08:00:00Z");
    assertThat(ServerTime.toMt5Seconds(summer)).isEqualTo(summer.getEpochSecond() + 3 * 3600);
    // 夏令时结束（2026-11-01 06:00Z）：前一秒按 +3、这一刻起按 +2；墙上时间 08:59:59 之后又回到 08:00:00
    Instant before = Instant.parse("2026-11-01T05:59:59Z");
    Instant at = Instant.parse("2026-11-01T06:00:00Z");
    assertThat(ServerTime.toMt5Seconds(before)).isEqualTo(before.getEpochSecond() + 3 * 3600);
    assertThat(ServerTime.toMt5Seconds(at)).isEqualTo(at.getEpochSecond() + 2 * 3600);
    assertThat(ServerTime.fromMt5Seconds(ServerTime.toMt5Seconds(at))).isEqualTo(LocalDateTime.parse("2026-11-01T08:00:00"));
  }
  @Test
  void AC_12_51_夏令时结束那天08点两遍都算冻结_07点59分59秒和09点整不算() {
    // 2026-11-01：服务器 08:00 第一遍 = UTC 05:00，第二遍 = UTC 06:00；09:00 = UTC 07:00
    assertThat(ServerTime.inDstEndHour(Instant.parse("2026-11-01T04:59:59Z"))).as("07:59:59").isFalse();
    assertThat(ServerTime.inDstEndHour(Instant.parse("2026-11-01T05:00:00Z"))).as("08:00 第一遍").isTrue();
    assertThat(ServerTime.inDstEndHour(Instant.parse("2026-11-01T05:59:59Z"))).as("08:59:59 第一遍").isTrue();
    assertThat(ServerTime.inDstEndHour(Instant.parse("2026-11-01T06:00:00Z"))).as("08:00 第二遍").isTrue();
    assertThat(ServerTime.inDstEndHour(Instant.parse("2026-11-01T06:59:59Z"))).as("08:59:59 第二遍").isTrue();
    assertThat(ServerTime.inDstEndHour(Instant.parse("2026-11-01T07:00:00Z"))).as("09:00:00").isFalse();
    // 平常日子的 08 点、夏令时开始那天的 08 点都不冻结
    assertThat(ServerTime.inDstEndHour(Instant.parse("2026-12-09T06:30:00Z"))).isFalse();
    assertThat(ServerTime.inDstEndHour(Instant.parse("2027-03-14T06:30:00Z"))).isFalse();
  }
}
