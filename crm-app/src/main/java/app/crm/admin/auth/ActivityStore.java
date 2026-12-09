package app.crm.admin.auth;

import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * 后台会话的"最后活动时刻"（技术方案 8.1 空闲过期）：每次请求写进 Redis（精确到毫秒）；库里 {@code last_active_at} 最多 1 分钟落一次，
 * 只在 Redis 丢了（重启、出故障）时兜底，这时可能提前最多 59 秒判空闲，记一条警告。
 */
@Component
class ActivityStore {
  private static final Logger log = LoggerFactory.getLogger(ActivityStore.class);
  private static final Duration TTL = Duration.ofHours(13);
  private final StringRedisTemplate redis;

  ActivityStore(StringRedisTemplate redis) {
    this.redis = redis;
  }

  private static String key(String sessionHash) {
    return "adm:act:" + sessionHash;
  }

  /** Redis 里的最后活动时刻；没有或 Redis 出故障返回 null（调用方用库里的兜底） */
  Instant get(String sessionHash) {
    try {
      String v = redis.opsForValue().get(key(sessionHash));
      if (v == null) log.warn("会话的最后活动时刻 Redis 里没有，按库里的兜底（可能提前最多 59 秒判空闲）");
      return v == null ? null : Instant.ofEpochMilli(Long.parseLong(v));
    } catch (RuntimeException e) {
      log.warn("Redis 读不到会话的最后活动时刻，按库里的兜底：{}", e.getClass().getName());
      return null;
    }
  }

  void set(String sessionHash, Instant at) {
    try {
      redis.opsForValue().set(key(sessionHash), String.valueOf(at.toEpochMilli()), TTL);
    } catch (RuntimeException e) {
      log.warn("Redis 写不进会话的最后活动时刻：{}", e.getClass().getName());
    }
  }

  void remove(String sessionHash) {
    try {
      redis.delete(key(sessionHash));
    } catch (RuntimeException e) {
      log.warn("Redis 删不掉会话的最后活动时刻：{}", e.getClass().getName());
    }
  }
}
