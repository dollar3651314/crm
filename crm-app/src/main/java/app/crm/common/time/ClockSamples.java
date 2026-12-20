package app.crm.common.time;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 时钟取样（技术方案 10.5"取样"、3.12 {@code clock_sample}；第 5 批派工前我方先给，Amos 2026-12-20 定 Q2 A）。
 * 表 {@code clock_sample} 归 common，只经这里写；取样的定时任务在 mtsync（{@code ClockSampleJob}，调网关 {@code time/server}），
 * 把 crm 时钟的发出时刻 t1、收到时刻 t2 和 MT5 返回的墙上时间交给 {@link #record}。
 *
 * <ul>
 *   <li>偏差 = UTC(w) − (t1 + t2) / 2（毫秒），{@link #skewMillis}；往返超过 {@link #MAX_RTT} 的样本丢掉、不记。</li>
 *   <li>w 落在夏令时结束那一小时（两个可能的 UTC）时，取离 (t1 + t2) / 2 近的那个；落在开始那天不存在的那一小时，
 *       说明 MT5 时区配置和规则不一致（10.1），样本丢掉、记一条错误日志（提醒在"待统一修复清单"，第 5 批 B5-5 前补）。</li>
 *   <li>保留 30 天：写新样本时删 30 天前的。</li>
 * </ul>
 */
@Component
public class ClockSamples {
  private static final Logger log = LoggerFactory.getLogger(ClockSamples.class);
  /** 往返超过这么久的样本丢掉（10.5） */
  public static final Duration MAX_RTT = Duration.ofSeconds(2);
  /** 样本保留多久（3.12） */
  public static final Duration KEEP = Duration.ofDays(30);

  /** 一条样本：取样时刻（crm 时钟 UTC，(t1 + t2) / 2）、往返、偏差（毫秒，正数 = MT5 时钟比 crm 快） */
  public record Sample(LocalDateTime sampledAtUtc, int rttMs, long skewMs) {}

  private final JdbcTemplate jdbc;
  private final Clock clock;

  public ClockSamples(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  /**
   * 偏差（纯计算）：mt5Seconds 是 {@code /api/time/server} 的 {@code Time}（墙上时间当 UTC 数出来的秒数，{@link ServerTime#fromMt5Seconds}）。
   * 墙上时间在重复的那一小时取离中点近的那遍；不存在的那一小时抛 {@link IllegalArgumentException}。
   */
  public static long skewMillis(Instant t1, Instant t2, long mt5Seconds) {
    Instant mid = mid(t1, t2);
    LocalDateTime wall = ServerTime.fromMt5Seconds(mt5Seconds);
    Instant first = ServerTime.toUtc(wall, ServerTime.Pass.FIRST);
    Instant second = ServerTime.toUtc(wall, ServerTime.Pass.SECOND);
    Instant utc = Math.abs(Duration.between(mid, first).toMillis()) <= Math.abs(Duration.between(mid, second).toMillis()) ? first : second;
    return Duration.between(mid, utc).toMillis();
  }

  static Instant mid(Instant t1, Instant t2) {
    return t1.plusMillis(Duration.between(t1, t2).toMillis() / 2);
  }

  /**
   * 记一条样本。往返超过 2 秒、t2 早于 t1、墙上时间不存在 → 不记，返回空。
   * tzMinutes 是 {@code TimeZone}（分钟），含不含夏令时未查到（10.1），只记录不参与计算；拿不到传 null。
   */
  public Optional<Sample> record(Instant t1, Instant t2, long mt5Seconds, Integer tzMinutes) {
    long rtt = Duration.between(t1, t2).toMillis();
    if (rtt < 0 || rtt > MAX_RTT.toMillis()) {
      log.info("时钟取样丢掉：往返 {} 毫秒（超过 {} 毫秒或为负）", rtt, MAX_RTT.toMillis());
      return Optional.empty();
    }
    long skew;
    try {
      skew = skewMillis(t1, t2, mt5Seconds);
    } catch (IllegalArgumentException e) {
      log.error("时钟取样丢掉：MT5 返回的墙上时间不合规则（MT5 时区配置可能和纽约 + 7 小时不一致，技术方案 10.1）：{}", e.getMessage());
      return Optional.empty();
    }
    LocalDateTime at = utc(mid(t1, t2));
    jdbc.update("INSERT INTO clock_sample (sampled_at_utc, mt5_server_time, mt5_tz_minutes, rtt_ms, skew_ms) VALUES (?, ?, ?, ?, ?)", at,
        ServerTime.fromMt5Seconds(mt5Seconds), tzMinutes, (int) rtt, skew);
    jdbc.update("DELETE FROM clock_sample WHERE sampled_at_utc < ?", utc(Instant.now(clock).minus(KEEP)));
    return Optional.of(new Sample(at, (int) rtt, skew));
  }

  /** 最近一条样本（按取样时刻）；一条都没有返回空 */
  public Optional<Sample> latest() {
    List<Sample> l = jdbc.query("SELECT sampled_at_utc, rtt_ms, skew_ms FROM clock_sample ORDER BY sampled_at_utc DESC, id DESC LIMIT 1",
        (rs, n) -> new Sample(rs.getObject(1, LocalDateTime.class), rs.getInt(2), rs.getLong(3)));
    return l.stream().findFirst();
  }

  private static LocalDateTime utc(Instant t) {
    return LocalDateTime.ofInstant(t, ZoneOffset.UTC);
  }
}
