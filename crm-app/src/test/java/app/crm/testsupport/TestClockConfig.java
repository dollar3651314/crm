package app.crm.testsupport;

import java.time.Instant;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/** 把 crm 的时钟换成可设定时钟（@Import 它的用例共用一个 Spring 上下文） */
@TestConfiguration
public class TestClockConfig {
  @Bean
  @Primary
  public MutableClock mutableClock() {
    return new MutableClock(Instant.parse("2026-12-09T08:00:00Z"));
  }
}
