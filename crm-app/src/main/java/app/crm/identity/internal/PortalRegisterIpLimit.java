package app.crm.identity.internal;

import app.crm.common.error.BizException;
import app.crm.common.monitor.MonitorCounts;
import app.crm.common.param.SystemParams;
import app.crm.common.ratelimit.FixedWindowLimiter;
import app.crm.common.web.ClientIp;
import java.time.Duration;
import java.util.Map;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 注册按来源地址限数（crm-a-batch#1#6，遗留 crm-a-batch-1 第 5 条；挡"一个地址注册一堆账号去占证件上传名额"）：
 * 同一个地址（IPv4 一个地址、IPv6 一个 /64，{@link ClientIp#rateKey}）每小时、每天<b>注册成功</b>的账号数到了上限，再注册（含发注册验证码）回 429
 * {@code REGISTER_IP_LIMITED}，门户按中英文显示"这个网络注册的账号太多了，请 x 分钟 / 小时后再试"。
 * <p>地址取 {@link ClientIp#of}：前面有代理时 Nginx 已按 {@code CRM_REAL_IP_FROM} 换成真实地址再整个覆盖 X-Forwarded-For，这里算的就是客户的真实地址。
 * <p>只数成功的（验证码错、邮箱已占用不算）：先看（{@link FixedWindowLimiter#peek}）、成功后再记一次。几个请求同时卡在上限前一起成功，
 * 会多出几个（不加锁，宁松勿卡正常客户；目的只是挡成批注册）。固定窗口（整点、UTC 零点换窗口），窗口交界处最多短时间内到两倍。
 * <p>键在 {@code vc:} 下面：e2e 的 {@code resetRateLimits} 一起清。Redis 不可用：查的时候 503（和发码一样不放行），
 * 记的时候只写日志（账号已经建好了，不能因为记不上回失败）。
 * <p><b>上限是后台系统参数</b>（crm-a-batch#1#9，#304 审查 🟡1）：{@link SystemParams#registerIpPerHour} / {@link SystemParams#registerIpPerDay}，
 * 超管在"设置 › 系统参数"改（要原因、勾确认、记高危审计），1 秒内生效、不用重启；后台没设过时用 .env 的 {@code CRM_REGISTER_IP_PER_HOUR} /
 * {@code CRM_REGISTER_IP_PER_DAY}（默认值的理由写在 application.yml），第一次启动时导入一次。
 * <p><b>被拒要让运维看得见</b>（同一条审查）：每拒一次按网段 / 地址记一次 {@link MonitorCounts}（只在内存里加，每分钟写库），运行监控每分钟看这一小时
 * 被拒过的地址，每个地址每小时一条提醒（写明地址段、这一小时到发现时挡了几次、现在的上限和去哪改）。
 */
@Component
public class PortalRegisterIpLimit {
  static final String PREFIX = "vc:reg-ok:";
  private static final Duration HOUR = Duration.ofHours(1);
  private static final Duration DAY = Duration.ofDays(1);

  private final FixedWindowLimiter limiter;
  private final SystemParams params;
  private final MonitorCounts counts;

  public PortalRegisterIpLimit(FixedWindowLimiter limiter, SystemParams params, MonitorCounts counts) {
    this.limiter = limiter;
    this.params = params;
    this.counts = counts;
  }

  /** 注册（和发注册验证码）之前：这个地址这一小时、这一天注册成功的数到了上限就拒 */
  public void check(String ip) {
    String k = ClientIp.rateKey(ip);
    long perHour = params.registerIpPerHour();
    long perDay = params.registerIpPerDay();
    try {
      if (limiter.peek(PREFIX + "h:" + k, HOUR) >= perHour) throw blocked(ip, limited("hour", limiter.secondsLeft(HOUR)));
      if (limiter.peek(PREFIX + "d:" + k, DAY) >= perDay) throw blocked(ip, limited("day", limiter.secondsLeft(DAY)));
    } catch (FixedWindowLimiter.Unavailable e) {
      throw new BizException(503, "LIMITER_UNAVAILABLE", "系统繁忙，请稍后再试");
    }
  }

  /** 被拒记一次监控计数（网段 + 限数的地址；同一网段下的地址个数有上限，见 {@link MonitorCounts#hitLaterUnder}） */
  private BizException blocked(String ip, BizException e) {
    if (counts != null) counts.hitLaterUnder(MonitorCounts.REG_IP_NET + ClientIp.wideKey(ip), MonitorCounts.REG_IP + ClientIp.rateKey(ip));
    return e;
  }

  /** 注册成功（事务已提交）后记一次 */
  public void record(String ip) {
    String k = ClientIp.rateKey(ip);
    try {
      limiter.hit(PREFIX + "h:" + k, params.registerIpPerHour(), HOUR);
      limiter.hit(PREFIX + "d:" + k, params.registerIpPerDay(), DAY);
    } catch (FixedWindowLimiter.Unavailable e) {
      // 原因 Unavailable 自己已经记了 WARN
      LoggerFactory.getLogger(PortalRegisterIpLimit.class).warn("注册成功了，但记不上按地址的注册数（Redis 不可用），这一个不计入上限");
    }
  }

  /** 回应里只带窗口和多久后再试，不带上限数（crm-a-batch#1#11，#304 复审 🟢1：门户文案用不到，带上等于告诉成批注册的人"一个地址能注册几个"） */
  private static BizException limited(String window, long seconds) {
    long minutes = Math.max(1, (seconds + 59) / 60);
    return new BizException(429, "REGISTER_IP_LIMITED", "这个网络注册的账号太多了，请 " + minutes + " 分钟后再试",
        Map.of("retryAfter", seconds, "window", window));
  }
}
