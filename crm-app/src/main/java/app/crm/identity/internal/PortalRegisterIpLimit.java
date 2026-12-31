package app.crm.identity.internal;

import app.crm.common.error.BizException;
import app.crm.common.ratelimit.FixedWindowLimiter;
import app.crm.common.web.ClientIp;
import java.time.Duration;
import java.util.Map;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 注册按来源地址限数（crm-a-batch#1#6，遗留 crm-a-batch-1 第 5 条；挡"一个地址注册一堆账号去占证件上传名额"）：
 * 同一个地址（IPv4 一个地址、IPv6 一个 /64，{@link ClientIp#rateKey}）每小时、每天<b>注册成功</b>的账号数到了上限，再注册（含发注册验证码）回 429
 * {@code REGISTER_IP_LIMITED}，门户按中英文显示"这个网络注册的账号太多了，请 x 分钟 / 小时后再试"。
 * <p>地址取 {@link ClientIp#of}：前面有代理时 Nginx 已按 {@code CRM_REAL_IP_FROM} 换成真实地址再整个覆盖 X-Forwarded-For，这里算的就是客户的真实地址。
 * <p>只数成功的（验证码错、邮箱已占用不算）：先看（{@link FixedWindowLimiter#peek}）、成功后再记一次。几个请求同时卡在上限前一起成功，
 * 会多出几个（不加锁，宁松勿卡正常客户；目的只是挡成批注册）。固定窗口（整点、UTC 零点换窗口），窗口交界处最多短时间内到两倍。
 * <p>键在 {@code vc:} 下面：e2e 的 {@code resetRateLimits} 一起清。上限在 application.yml {@code crm.portal.register}（环境变量
 * {@code CRM_REGISTER_IP_PER_HOUR} / {@code CRM_REGISTER_IP_PER_DAY}），默认值的理由写在那里。Redis 不可用：查的时候 503（和发码一样不放行），
 * 记的时候只写日志（账号已经建好了，不能因为记不上回失败）。
 */
@Component
public class PortalRegisterIpLimit {
  static final String PREFIX = "vc:reg-ok:";
  private static final Duration HOUR = Duration.ofHours(1);
  private static final Duration DAY = Duration.ofDays(1);

  private final FixedWindowLimiter limiter;
  private final long perHour;
  private final long perDay;

  public PortalRegisterIpLimit(FixedWindowLimiter limiter, @Value("${crm.portal.register.ip-per-hour}") long perHour,
      @Value("${crm.portal.register.ip-per-day}") long perDay) {
    if (perHour < 1 || perDay < perHour) throw new IllegalStateException("crm.portal.register.ip-per-hour 要 ≥ 1、ip-per-day 要 ≥ ip-per-hour（现在 " + perHour + " / " + perDay + "）");
    this.limiter = limiter;
    this.perHour = perHour;
    this.perDay = perDay;
  }

  /** 注册（和发注册验证码）之前：这个地址这一小时、这一天注册成功的数到了上限就拒 */
  public void check(String ip) {
    String k = ClientIp.rateKey(ip);
    try {
      if (limiter.peek(PREFIX + "h:" + k, HOUR) >= perHour) throw limited(perHour, "hour", limiter.secondsLeft(HOUR));
      if (limiter.peek(PREFIX + "d:" + k, DAY) >= perDay) throw limited(perDay, "day", limiter.secondsLeft(DAY));
    } catch (FixedWindowLimiter.Unavailable e) {
      throw new BizException(503, "LIMITER_UNAVAILABLE", "系统繁忙，请稍后再试");
    }
  }

  /** 注册成功（事务已提交）后记一次 */
  public void record(String ip) {
    String k = ClientIp.rateKey(ip);
    try {
      limiter.hit(PREFIX + "h:" + k, perHour, HOUR);
      limiter.hit(PREFIX + "d:" + k, perDay, DAY);
    } catch (FixedWindowLimiter.Unavailable e) {
      // 原因 Unavailable 自己已经记了 WARN
      LoggerFactory.getLogger(PortalRegisterIpLimit.class).warn("注册成功了，但记不上按地址的注册数（Redis 不可用），这一个不计入上限");
    }
  }

  private static BizException limited(long limit, String window, long seconds) {
    long minutes = Math.max(1, (seconds + 59) / 60);
    return new BizException(429, "REGISTER_IP_LIMITED", "这个网络注册的账号太多了，请 " + minutes + " 分钟后再试",
        Map.of("retryAfter", seconds, "limit", limit, "window", window));
  }
}
