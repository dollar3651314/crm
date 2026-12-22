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
 *
 * <p>快捷选项（LB-2；PR #18 产品审查 🟡3）：{@code span} = all / today / 7d / 30d，按服务器日算（不用浏览器的日期，免得跨时区差一天）；
 * 和自定义的 from / to 只能给一个。"全部"在不同列表意思不同，由调用方定：审计日志是最近 12 个月（受 12 个月上限），
 * 通知中心是真的不限时间（LB-2 例外，见 {@link #ofAllowingAll}）。不限时间时 {@link #from()} 是 null。
 */
public record DayRange(LocalDate from, LocalDate to, LocalDateTime startUtc, LocalDateTime endUtc) {
  public static final int DEFAULT_DAYS = 30;
  public static final int MAX_MONTHS = 12;
  public static final String ALL = "all";
  public static final String TODAY = "today";
  public static final String D7 = "7d";
  public static final String D30 = "30d";
  /** 不限时间时查询用的下界（早于系统上线） */
  static final LocalDateTime BEGINNING_UTC = LocalDateTime.of(2000, 1, 1, 0, 0);

  /** 旧用法：没有快捷选项，默认近 30 天 */
  public static DayRange of(String from, String to, Clock clock) {
    return of(null, from, to, clock, D30, false);
  }

  /** 有快捷选项；span、from、to 都空时用近 30 天；"全部" = 最近 12 个月（审计日志） */
  public static DayRange of(String span, String from, String to, Clock clock) {
    return of(span, from, to, clock, D30, false);
  }

  /**
   * 第 6 批 B6-9"前端显式发"约定：span、from、to 都空 = 不按时间筛（返回 null；同一个接口还有别的页面在用，不能悄悄变成近 30 天），
   * 给了就按 {@link #of(String, String, String, Clock)} 的规则（"全部" = 最近 12 个月、自定义最长 12 个月）。
   */
  public static DayRange ofOptional(String span, String from, String to, Clock clock) {
    if ((span == null || span.isBlank()) && (from == null || from.isBlank()) && (to == null || to.isBlank())) return null;
    return of(span, from, to, clock);
  }

  /** 有快捷选项；span、from、to 都空时用"全部"，"全部" = 真的不限时间（通知中心，LB-2 例外：和铃铛的全部未读、"全部标已读"同一口径） */
  public static DayRange ofAllowingAll(String span, String from, String to, Clock clock) {
    return of(span, from, to, clock, ALL, true);
  }

  private static DayRange of(String span, String from, String to, Clock clock, String defaultSpan, boolean unboundedAll) {
    LocalDate today = ServerTime.serverDay(clock.instant());
    boolean custom = !(from == null || from.isBlank()) || !(to == null || to.isBlank());
    if (span != null && !span.isBlank() && custom) throw new BizException(400, "BAD_RANGE", "快捷时间和自定义日期只能选一个");
    if (!custom) {
      String sp = span == null || span.isBlank() ? defaultSpan : span.strip();
      LocalDate f = switch (sp) {
        case TODAY -> today;
        case D7 -> today.minusDays(6);
        case D30 -> today.minusDays(DEFAULT_DAYS - 1);
        case ALL -> unboundedAll ? null : today.minusMonths(MAX_MONTHS);
        default -> throw new BizException(400, "BAD_RANGE", "快捷时间只能是 all、today、7d、30d");
      };
      if (f == null) return new DayRange(null, today, BEGINNING_UTC, utc(ServerTime.dayEndUtc(today)));
      return new DayRange(f, today, utc(ServerTime.dayStartUtc(f)), utc(ServerTime.dayEndUtc(today)));
    }
    LocalDate t = to == null || to.isBlank() ? today : day(to);
    LocalDate f = from == null || from.isBlank() ? t.minusDays(DEFAULT_DAYS - 1) : day(from);
    if (f.isAfter(t)) throw new BizException(400, "BAD_RANGE", "开始日期不能晚于结束日期");
    if (f.isBefore(t.minusMonths(MAX_MONTHS))) {
      throw new BizException(400, "RANGE_TOO_LONG", "时间范围最长 12 个月", Map.<String, Object>of("months", MAX_MONTHS));
    }
    return new DayRange(f, t, utc(ServerTime.dayStartUtc(f)), utc(ServerTime.dayEndUtc(t)));
  }

  /** 拼进 WHERE 的时间条件（col 是 UTC 的 DATETIME 列）："AND col >= ? AND col < ?"；参数见 {@link #args()} */
  public String sql(String col) {
    return " AND " + col + " >= ? AND " + col + " < ?";
  }

  /** {@link #sql} 的两个参数：起点（含）、终点（不含），UTC */
  public java.util.List<Object> args() {
    return java.util.List.of(startUtc, endUtc);
  }

  /** 列表 stats 里回实际起止（服务器日，页面写"x 至 y（服务器日期）"）；r 是 null（没按时间筛）就原样返回 */
  public static Map<String, Object> withRange(Map<String, Object> stats, DayRange r) {
    if (r == null) return stats;
    Map<String, Object> m = new java.util.LinkedHashMap<>(stats);
    m.put("from", r.from() == null ? null : r.from().toString());
    m.put("to", r.to().toString());
    return m;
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
