package app.crm.common.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * crm-demo-env#3：测试服上灌演示数据时一次 Redis 调用出错，注册就回 503 LIMITER_UNAVAILABLE，日志里没有任何原因。
 * 这里核：偶发故障（超时、连不上）重试一次；写满（OOM）不重试；"60 秒一次"重试时不把自己第一次写进去的当成"太频繁"；
 * 每次不可用都记 WARN（异常类名 + 打码截短的原因，不带键名里的邮箱）。
 */
class FixedWindowLimiterRetryTest {
  StringRedisTemplate redis;
  ValueOperations<String, String> ops;
  FixedWindowLimiter limiter;
  ListAppender<ILoggingEvent> logs;
  Logger logger;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    redis = mock(StringRedisTemplate.class);
    ops = mock(ValueOperations.class);
    when(redis.opsForValue()).thenReturn(ops);
    limiter = new FixedWindowLimiter(redis, Clock.fixed(Instant.parse("2026-12-29T06:40:33Z"), ZoneOffset.UTC));
    limiter.retryPauseMs = 1;
    logger = (Logger) LoggerFactory.getLogger(FixedWindowLimiter.class);
    logs = new ListAppender<>();
    logs.start();
    logger.addAppender(logs);
  }

  @AfterEach
  void tearDown() {
    logger.detachAppender(logs);
  }

  @SuppressWarnings("unchecked")
  private org.mockito.stubbing.OngoingStubbing<Long> incr() {
    RedisScript<Long> script = any();
    return when(redis.execute(script, anyList(), anyString()));
  }

  String warns() {
    return String.join("\n", logs.list.stream().filter(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN).map(ILoggingEvent::getFormattedMessage).toList());
  }

  @Test
  @DisplayName("超时一次：重试成功、照常计数放行，记一条\"重试一次\"的 WARN（带异常类名）")
  @SuppressWarnings("unchecked")
  void 超时一次重试成功() {
    incr().thenThrow(new QueryTimeoutException("Redis command timed out")).thenReturn(1L);
    FixedWindowLimiter.Result r = limiter.hit("vc:probe:register:m:1.2.3.4", 10, Duration.ofMinutes(1));
    assertThat(r.allowed()).isTrue();
    assertThat(r.count()).isEqualTo(1);
    verify(redis, times(2)).execute(any(RedisScript.class), anyList(), anyString());
    assertThat(warns()).contains("重试一次").contains("org.springframework.dao.QueryTimeoutException").contains("Redis command timed out");
  }

  @Test
  @DisplayName("连不上两次：抛 Unavailable（调用方转 503），只试两次，WARN 写明不可用和原因")
  @SuppressWarnings("unchecked")
  void 连不上两次不可用() {
    incr().thenThrow(new RedisConnectionFailureException("Unable to connect to redis:6379"));
    assertThatThrownBy(() -> limiter.hit("vc:ip:1.2.3.4:m", 10, Duration.ofMinutes(1))).isInstanceOf(FixedWindowLimiter.Unavailable.class);
    verify(redis, times(2)).execute(any(RedisScript.class), anyList(), anyString());
    assertThat(warns()).contains("限流服务（Redis）不可用").contains("RedisConnectionFailureException").contains("Unable to connect to redis:6379");
  }

  @Test
  @DisplayName("写满（OOM）：不重试，直接不可用，另记 ERROR")
  @SuppressWarnings("unchecked")
  void 写满不重试() {
    incr().thenThrow(new RedisSystemException("OOM command not allowed when used memory > 'maxmemory'", null));
    assertThatThrownBy(() -> limiter.hit("vc:ip:1.2.3.4:m", 10, Duration.ofMinutes(1))).isInstanceOf(FixedWindowLimiter.Unavailable.class);
    verify(redis, times(1)).execute(any(RedisScript.class), anyList(), anyString());
    assertThat(logs.list.stream().anyMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.ERROR && e.getFormattedMessage().contains("写满"))).isTrue();
  }

  @Test
  @DisplayName("60 秒一次：第一次超时其实已经写进去了，重试时读回自己的记号 → 仍算放行；读回别人的 → 太频繁")
  void once重试不误判() {
    // 第一次 SET 写进去的值就是调用里生成的记号：从 setIfAbsent 的参数里取出来，让 GET 回它
    org.mockito.ArgumentCaptor<String> token = org.mockito.ArgumentCaptor.forClass(String.class);
    when(ops.get(anyString())).thenAnswer(inv -> token.getAllValues().get(0));
    when(ops.setIfAbsent(anyString(), token.capture(), any(Duration.class))).thenThrow(new QueryTimeoutException("timed out")).thenReturn(false);
    assertThat(limiter.once("vc:gap:a@example.test", Duration.ofSeconds(60))).isTrue();

    when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenThrow(new QueryTimeoutException("timed out")).thenReturn(false);
    when(ops.get(anyString())).thenReturn("别人的记号");
    assertThat(limiter.once("vc:gap:a@example.test", Duration.ofSeconds(60))).isFalse();

    // 不重试的正常路径：键已存在 → false，不读回
    when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(false);
    org.mockito.Mockito.clearInvocations(ops);
    assertThat(limiter.once("vc:gap:b@example.test", Duration.ofSeconds(60))).isFalse();
    verify(ops, times(0)).get(anyString());
    verify(ops, times(1)).setIfAbsent(eq("vc:gap:b@example.test:" + (Instant.parse("2026-12-29T06:40:33Z").toEpochMilli() / 60_000)), anyString(), any(Duration.class));
  }

  @Test
  @DisplayName("WARN 里的原因：类名链、邮箱和长数字打码、换行去掉、截到 160 字")
  void 原因打码截短() {
    String d = FixedWindowLimiter.Unavailable.describe(new RedisSystemException("wrap",
        new IllegalStateException("ERR key vc:gap:wei@demo.example.test:29435 customer 123456789\n" + "x".repeat(300))));
    assertThat(d).startsWith("org.springframework.data.redis.RedisSystemException ← java.lang.IllegalStateException：");
    assertThat(d).doesNotContain("wei@demo.example.test").contains("<邮箱>").doesNotContain("123456789").contains("<数字>").doesNotContain("\n");
    assertThat(d.substring(d.indexOf('：') + 1)).hasSizeLessThanOrEqualTo(161);
  }
}
