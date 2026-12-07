package app.crm.mt5sim;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 服务器时间：默认"纽约 + 7 小时"（冬令 GMT+2、夏令 GMT+3，跟美国夏令时切换）；也可以固定偏移或用时区名。 */
class ServerClockTest {
  private static ServerClock clock(String rule) {
    return new ServerClock(new SimProperties(1, rule, List.of(), Map.of(), 1000, false, null));
  }

  @Test
  void 纽约加7小时() {
    ServerClock c = clock("NY_PLUS_7");
    assertThat(c.offsetSeconds(Instant.parse("2026-01-15T12:00:00Z"))).isEqualTo(2 * 3600);
    assertThat(c.offsetSeconds(Instant.parse("2026-07-01T12:00:00Z"))).isEqualTo(3 * 3600);
    // 2026 年美国 3 月 8 日进夏令时、欧洲 3 月 29 日：中间这段两种规则差一小时
    assertThat(c.offsetSeconds(Instant.parse("2026-03-20T12:00:00Z"))).isEqualTo(3 * 3600);
    assertThat(clock("Europe/Athens").offsetSeconds(Instant.parse("2026-03-20T12:00:00Z"))).isEqualTo(2 * 3600);
  }

  @Test
  void 纽约下午5点就是服务器的0点() {
    ServerClock c = clock("NY_PLUS_7");
    // 冬令：纽约 17:00 = UTC 22:00 = 服务器 00:00
    long server = c.toServerSeconds(Instant.parse("2026-12-07T22:00:00Z"));
    assertThat(Math.floorMod(server, 86400)).isZero();
    // 夏令：纽约 17:00 = UTC 21:00 = 服务器 00:00
    long summer = c.toServerSeconds(Instant.parse("2026-07-07T21:00:00Z"));
    assertThat(Math.floorMod(summer, 86400)).isZero();
  }

  @Test
  void 夏令时切换时刻() {
    ServerClock c = clock("NY_PLUS_7");
    // 2026-03-08 美国凌晨 2 点（= 07:00 UTC）切夏令时：服务器时间从 08:59:59 直接跳到 10:00:00
    Instant before = Instant.parse("2026-03-08T06:59:59Z");
    Instant at = Instant.parse("2026-03-08T07:00:00Z");
    assertThat(c.offsetSeconds(before)).isEqualTo(2 * 3600);
    assertThat(c.offsetSeconds(at)).isEqualTo(3 * 3600);
    assertThat(Math.floorMod(c.toServerSeconds(before), 86400)).isEqualTo(8 * 3600 + 59 * 60 + 59);
    assertThat(Math.floorMod(c.toServerSeconds(at), 86400)).isEqualTo(10 * 3600);
    // 2026-11-01 美国凌晨 2 点夏令（= 06:00 UTC）切回冬令：服务器时间 08:59:59 之后又是 08:00:00（同一小时出现两次）
    assertThat(Math.floorMod(c.toServerSeconds(Instant.parse("2026-11-01T05:59:59Z")), 86400)).isEqualTo(8 * 3600 + 59 * 60 + 59);
    assertThat(Math.floorMod(c.toServerSeconds(Instant.parse("2026-11-01T06:00:00Z")), 86400)).isEqualTo(8 * 3600);
  }

  @Test
  void 固定偏移() {
    ServerClock c = clock("GMT+2");
    assertThat(c.offsetSeconds(Instant.parse("2026-07-01T12:00:00Z"))).isEqualTo(2 * 3600);
  }
}
