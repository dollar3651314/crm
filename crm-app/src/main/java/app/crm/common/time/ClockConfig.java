package app.crm.common.time;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * crm 的时钟：一律 UTC（技术方案 3.3）。业务代码从这里取"现在"，测试换成可设定时钟（AC 里"可设定时钟"的用例）。
 *
 * <p><b>毫秒精度</b>（crm-clock-millis#1）：库里的时刻都是 DATETIME(3)，MySQL 按毫秒四舍五入存。拿微秒、纳秒的"现在"写进去再拿它比
 * （例如同步时 {@code synced_at < now} 标"已删除"），不足半毫秒时库里的值比"现在"小，同一轮刚写的行被当成旧的——demo-seed
 * "30 秒内没同步到 MT5 组和品种"就是这样（品种被当场标成已删除）。所以注入的时钟按毫秒走（{@link Clock#tick}），
 * {@link #utc} 再截一次毫秒（测试换上的可设定时钟可能带亚毫秒）。机器检查：arch/ClockMillisTest。
 */
@Configuration
public class ClockConfig {
  @Bean
  public Clock clock() {
    return Clock.tick(Clock.systemUTC(), Duration.ofMillis(1));
  }

  /** 库里 DATETIME(3) 存的 UTC 墙上时间，截到毫秒（和库里存的一致，见类说明） */
  public static LocalDateTime utc(Clock clock) {
    return LocalDateTime.ofInstant(Instant.now(clock), ZoneOffset.UTC).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
  }
}
