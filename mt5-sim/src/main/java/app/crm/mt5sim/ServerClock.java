package app.crm.mt5sim;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.springframework.stereotype.Component;

/**
 * MT5 服务器时间。MT5 的时间字段是"服务器墙上时间当作 UTC 数出来的秒数"（不是真正的 UTC 秒），
 * 所以 deal 的 Time、按时间段查询的 from / to 都用这个口径。
 * 规则：NY_PLUS_7（纽约 + 7 小时：冬令 GMT+2、夏令 GMT+3，按美国夏令时切换；Amos 2026-12-07 已定，默认就用它）、
 * GMT+2 这样的固定偏移、或任何时区名（只给测试对比用）。
 * 测试可以把时钟定住或往前拨（/sim/clock）。
 */
@Component
public class ServerClock {
  private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
  private final String rule;
  private volatile Clock clock = Clock.systemUTC();

  public ServerClock(SimProperties props) {
    this.rule = props.timeRule() == null ? "NY_PLUS_7" : props.timeRule();
  }

  public Instant nowUtc() {
    return clock.instant();
  }

  /** 某一刻的服务器时区偏移（秒）。 */
  public int offsetSeconds(Instant utc) {
    if ("NY_PLUS_7".equals(rule)) {
      return NEW_YORK.getRules().getOffset(utc).getTotalSeconds() + 7 * 3600;
    }
    if (rule.startsWith("GMT")) {
      return ZoneOffset.of(rule.substring(3)).getTotalSeconds();
    }
    return ZoneId.of(rule).getRules().getOffset(utc).getTotalSeconds();
  }

  /** UTC 时刻 → MT5 服务器时间秒数。 */
  public long toServerSeconds(Instant utc) {
    return utc.getEpochSecond() + offsetSeconds(utc);
  }

  public long nowServerSeconds() {
    return toServerSeconds(nowUtc());
  }

  public long nowServerMillis() {
    Instant now = nowUtc();
    return now.toEpochMilli() + offsetSeconds(now) * 1000L;
  }

  public String rule() {
    return rule;
  }

  public void fixAt(Instant utc) {
    clock = Clock.fixed(utc, ZoneOffset.UTC);
  }

  public void advance(Duration d) {
    clock = Clock.offset(clock, d);
  }

  public void useSystem() {
    clock = Clock.systemUTC();
  }
}
