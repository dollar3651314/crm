package app.crm.common.web;

import app.crm.common.error.BizException;
import app.crm.common.time.ServerTime;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Map;

/**
 * 列表的时间筛选（说明书 35 的 LB-2 / AC-35-02）：按服务器日（yyyy-MM-dd），默认近 30 天（含今天），自定义最长 12 个月
 * （开始日不早于结束日往前推 12 个月那一天；2025-12-01～2026-12-09 超了，提示"最长 12 个月"，AC-35-02）。
 * 结束日是"含"：查到那天服务器时间 24:00（不含）为止。返回的起止都是 UTC（和表里的 *_utc、created_at 列比）。
 */
public record DayRange(LocalDate from, LocalDate to, LocalDateTime startUtc, LocalDateTime endUtc) {
  public static final int DEFAULT_DAYS = 30;
  public static final int MAX_MONTHS = 12;

  public static DayRange of(String from, String to, Clock clock) {
    LocalDate today = ServerTime.serverDay(clock.instant());
    LocalDate t = to == null || to.isBlank() ? today : day(to);
    LocalDate f = from == null || from.isBlank() ? t.minusDays(DEFAULT_DAYS - 1) : day(from);
    if (f.isAfter(t)) throw new BizException(400, "BAD_RANGE", "开始日期不能晚于结束日期");
    if (f.isBefore(t.minusMonths(MAX_MONTHS))) {
      throw new BizException(400, "RANGE_TOO_LONG", "时间范围最长 12 个月", Map.<String, Object>of("months", MAX_MONTHS));
    }
    return new DayRange(f, t, utc(ServerTime.dayStartUtc(f)), utc(ServerTime.dayEndUtc(t)));
  }

  /** 今天（服务器日）的起点，UTC：统计卡"今天"用 */
  public static LocalDateTime todayStartUtc(Clock clock) {
    return utc(ServerTime.dayStartUtc(ServerTime.serverDay(clock.instant())));
  }

  private static LocalDate day(String s) {
    try {
      return LocalDate.parse(s.strip());
    } catch (DateTimeParseException e) {
      throw new BizException(400, "BAD_RANGE", "日期格式是 yyyy-MM-dd");
    }
  }

  private static LocalDateTime utc(Instant i) {
    return LocalDateTime.ofInstant(i, ZoneOffset.UTC);
  }
}
