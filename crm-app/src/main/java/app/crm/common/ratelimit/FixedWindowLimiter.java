package app.crm.common.ratelimit;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 按动作的限流（技术方案 11.7 第 ② 层）：Redis 固定窗口。窗口按 crm 时钟的整分钟 / 整点小时切（10:00:00～10:00:59 是一个窗口），
 * 键 = 前缀 + 窗口序号，所以"按整分钟、整点小时算"和测试里拨时钟都对得上。
 * Redis 不可用时抛 {@link Unavailable}，由调用方决定放行（登录）还是拒绝（发验证码，11.7）。
 */
@Component
public class FixedWindowLimiter {
  /** 加一并取值，第一次加时设过期（窗口长度 + 60 秒余量） */
  private static final DefaultRedisScript<Long> INCR = new DefaultRedisScript<>(
      "local n = redis.call('INCR', KEYS[1]) if n == 1 then redis.call('EXPIRE', KEYS[1], ARGV[1]) end return n", Long.class);

  /** 结果：放不放行、这个窗口里已经算了几次、离窗口结束还有几秒 */
  public record Result(boolean allowed, long count, long retryAfterSeconds) {}

  /** Redis 出故障（连不上、超时） */
  public static class Unavailable extends RuntimeException {
    public Unavailable(Throwable cause) {
      super("限流服务不可用", cause, false, false);
      if (full(cause)) LoggerFactory.getLogger(FixedWindowLimiter.class).error("Redis 写满了（maxmemory，noeviction 不清键）：限次计数写不进去，按限流服务不可用处理");
    }

    /** Redis 回 OOM（写满、不清键）：要人看一下，不只是偶发连不上 */
    static boolean full(Throwable t) {
      for (Throwable c = t; c != null; c = c.getCause()) if (c.getMessage() != null && c.getMessage().contains("OOM")) return true;
      return false;
    }
  }

  private final StringRedisTemplate redis;
  private final Clock clock;

  public FixedWindowLimiter(StringRedisTemplate redis, Clock clock) {
    this.redis = redis;
    this.clock = clock;
  }

  /** 记一次并判断：这个窗口里算上这次超过 limit 就不放行（被拦下的也算一次） */
  public Result hit(String prefix, long limit, Duration window) {
    long w = window.toMillis();
    long now = clock.millis();
    long idx = now / w;
    long retry = Math.max(1, ((idx + 1) * w - now + 999) / 1000);
    Long n;
    try {
      n = redis.execute(INCR, List.of(prefix + ":" + idx), String.valueOf(window.toSeconds() + 60));
    } catch (RuntimeException e) {
      throw new Unavailable(e);
    }
    long c = n == null ? 0 : n;
    return new Result(c <= limit, c, retry);
  }

  /** 只看不记：这个窗口里已经算了几次 */
  public long peek(String prefix, Duration window) {
    long idx = clock.millis() / window.toMillis();
    try {
      String v = redis.opsForValue().get(prefix + ":" + idx);
      return v == null ? 0 : Long.parseLong(v);
    } catch (RuntimeException e) {
      throw new Unavailable(e);
    }
  }

  /**
   * "60 秒内只能一次"：键不存在才写上并返回 true（SET NX EX）。
   * <p>窗口序号按 crm 时钟算（和 {@link #hit} 一样），过期时间给两倍窗口：用例把表拨快 61 秒，新窗口的键就是新的；
   * 生产时钟照常走，效果仍是"60 秒内只放一次"。
   */
  public boolean once(String key, Duration ttl) {
    long idx = clock.millis() / ttl.toMillis();
    try {
      return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key + ":" + idx, "1", ttl.multipliedBy(2)));
    } catch (RuntimeException e) {
      throw new Unavailable(e);
    }
  }
}
