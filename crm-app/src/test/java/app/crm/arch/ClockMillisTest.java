package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.common.time.ClockConfig;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 机器检查（crm-clock-millis#1，C165 ③）：业务代码拿到的"现在"一定是毫秒精度。
 *
 * <p>库里的时刻都是 DATETIME(3)（MySQL 按毫秒四舍五入存），拿亚毫秒的"现在"写进去再比，不足半毫秒时库里的值比"现在"小。
 * 同类第 4 次：前三次在 FundTxServiceImpl.insert、ApprovalCenter.now、RebateService.now 各自截毫秒；第 4 次是 MT5 同步把刚写的品种
 * 当场标成已删除（demo-seed"30 秒内没同步到 MT5 组和品种"）。现在统一在 {@link ClockConfig}：注入的时钟按毫秒走、{@code utc()} 截毫秒，
 * 这里钉住两处，谁改回去就红。
 */
class ClockMillisTest {
  @Test
  @DisplayName("注入的时钟（ClockConfig.clock()）读出来的纳秒部分都是整毫秒：连读 2000 次，没有一次带亚毫秒")
  void injectedClockIsMillis() {
    Clock c = new ClockConfig().clock();
    assertThat(c.getZone()).isEqualTo(ZoneOffset.UTC);
    for (int i = 0; i < 2000; i++) {
      Instant t = c.instant();
      assertThat(t.getNano() % 1_000_000).as("第 %d 次读到 %s", i, t).isZero();
    }
  }

  @Test
  @DisplayName("ClockConfig.utc() 截到毫秒：时钟本身带亚毫秒（例如测试换上的可设定时钟停在 …:00.000400）也一样")
  void utcTruncatesToMillis() {
    Clock sub = Clock.fixed(Instant.parse("2026-12-29T21:20:30.000400Z"), ZoneOffset.UTC);
    assertThat(ClockConfig.utc(sub)).isEqualTo(LocalDateTime.of(2026, 12, 29, 21, 20, 30));
    Clock up = Clock.fixed(Instant.parse("2026-12-29T21:20:30.123999999Z"), ZoneOffset.UTC);
    assertThat(ClockConfig.utc(up)).isEqualTo(LocalDateTime.of(2026, 12, 29, 21, 20, 30, 123_000_000));
  }
}
