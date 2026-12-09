package app.crm.common.time;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** crm 的时钟：一律 UTC（技术方案 3.3）。业务代码从这里取"现在"，测试换成可设定时钟（AC 里"可设定时钟"的用例）。 */
@Configuration
public class ClockConfig {
  @Bean
  public Clock clock() {
    return Clock.systemUTC();
  }

  /** 库里 DATETIME(3) 存的 UTC 墙上时间 */
  public static LocalDateTime utc(Clock clock) {
    return LocalDateTime.ofInstant(Instant.now(clock), ZoneOffset.UTC);
  }
}
