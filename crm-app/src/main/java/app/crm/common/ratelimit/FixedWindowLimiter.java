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

  /**
   * Redis 出故障（连不上、超时）。每次都记一条 WARN（crm-demo-env#3：测试服上灌数中途 503 LIMITER_UNAVAILABLE，日志里一条原因都没有，查不出来）：
   * 只写异常类名链和根因的简短说明（邮箱、长数字打码，截到 160 字），不写键名、计数、请求内容。写满（OOM）另记 ERROR。
   */
  public static class Unavailable extends RuntimeException {
    public Unavailable(Throwable cause) {
      super("限流服务不可用", cause, false, false);
      org.slf4j.Logger log = LoggerFactory.getLogger(FixedWindowLimiter.class);
      log.warn("限流服务（Redis）不可用，按各调用方的口径处理（发验证码、注册等回 503，登录放行）：{}", describe(cause));
      if (full(cause)) log.error("Redis 写满了（maxmemory，noeviction 不清键）：限次计数写不进去，按限流服务不可用处理");
    }

    /** 日志用的原因：类名链（最外层 → 根因，最多 5 层）+ 根因信息（打码、截短） */
    static String describe(Throwable t) {
      StringBuilder names = new StringBuilder();
      Throwable root = t;
      int depth = 0;
      for (Throwable c = t; c != null && depth < 5; c = c.getCause(), depth++) {
        if (depth > 0) names.append(" ← ");
        names.append(c.getClass().getName());
        root = c;
      }
      String msg = root == null || root.getMessage() == null ? "" : root.getMessage();
      msg = msg.replaceAll("[^\\s@]+@[^\\s@]+", "<邮箱>").replaceAll("\\d{6,}", "<数字>").replaceAll("[\\r\\n\\t]+", " ").strip();
      if (msg.length() > 160) msg = msg.substring(0, 160) + "…";
      return names + (msg.isEmpty() ? "" : "：" + msg);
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
    String key = prefix + ":" + idx;
    String ttl = String.valueOf(window.toSeconds() + 60);
    Long n = retryOnce(() -> redis.execute(INCR, List.of(key), ttl));
    long c = n == null ? 0 : n;
    return new Result(c <= limit, c, retry);
  }

  /** 离这个窗口结束还有几秒（至少 1，和 {@link #hit} 回的 retryAfterSeconds 一样算；只看不记时给"多久后再试"用） */
  public long secondsLeft(Duration window) {
    long w = window.toMillis();
    long now = clock.millis();
    return Math.max(1, ((now / w + 1) * w - now + 999) / 1000);
  }

  /** 只看不记：这个窗口里已经算了几次 */
  public long peek(String prefix, Duration window) {
    long idx = clock.millis() / window.toMillis();
    String v = retryOnce(() -> redis.opsForValue().get(prefix + ":" + idx));
    return v == null ? 0 : Long.parseLong(v);
  }

  /**
   * "60 秒内只能一次"：键不存在才写上并返回 true（SET NX EX）。
   * <p>窗口序号按 crm 时钟算（和 {@link #hit} 一样），过期时间给两倍窗口：用例把表拨快 61 秒，新窗口的键就是新的；
   * 生产时钟照常走，效果仍是"60 秒内只放一次"。
   */
  public boolean once(String key, Duration ttl) {
    long idx = clock.millis() / ttl.toMillis();
    String k = key + ":" + idx;
    // 值写一个这次独有的记号：第一次超时其实已经写进去了的话，重试时 SET NX 回 false，读回来是自己的记号就还算"这次放行"（不误判成"太频繁"）
    String mine = java.util.UUID.randomUUID().toString();
    int[] tries = {0};
    return retryOnce(() -> {
      tries[0]++;
      if (Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(k, mine, ttl.multipliedBy(2)))) return true;
      return tries[0] > 1 && mine.equals(redis.opsForValue().get(k));
    });
  }

  /** 一次 Redis 调用 */
  @FunctionalInterface
  interface Attempt<T> {
    T run();
  }

  /** 第一次失败后等多久再试（毫秒）；用例改小 */
  long retryPauseMs = 200;

  /**
   * 连不上、超时这类偶发故障重试一次再算"不可用"（crm-demo-env#3：测试服上一次 Redis 调用出错就让注册 503）。
   * 写满（OOM）、脚本错误这类重试也没用的不重试。重试的代价：第一次超时其实已经加上了的话，这个窗口多算一次（只会更严，不会放宽限次）。
   */
  <T> T retryOnce(Attempt<T> a) {
    try {
      return a.run();
    } catch (RuntimeException first) {
      if (!transientFailure(first)) throw new Unavailable(first);
      LoggerFactory.getLogger(FixedWindowLimiter.class).warn("限流服务（Redis）调用失败，{} 毫秒后重试一次：{}", retryPauseMs, Unavailable.describe(first));
      try {
        Thread.sleep(retryPauseMs);
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        throw new Unavailable(first);
      }
      try {
        return a.run();
      } catch (RuntimeException second) {
        throw new Unavailable(second);
      }
    }
  }

  /** 偶发故障：超时、连不上（Spring 的 Transient… 和连接失败）。写满（OOM，Spring 转成 RedisSystemException）、脚本错误都不在这两类里，不重试 */
  static boolean transientFailure(Throwable e) {
    return e instanceof org.springframework.dao.TransientDataAccessException || e instanceof org.springframework.data.redis.RedisConnectionFailureException;
  }
}
