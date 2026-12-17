package app.crm.common.time;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;

/**
 * MT5 服务器时间（技术方案 3.3、10.1～10.3；说明书 34 的 T- 规则）。规则 NY_PLUS_7：纽约时间 + 7 小时，冬令 GMT+2、夏令 GMT+3，
 * 按美国夏令时切换（Amos 2026-12-07 定）。服务器日 = 服务器墙上时间的日期，从 00:00 起。
 * <ul>
 *   <li>UTC → 墙上时间：唯一。</li>
 *   <li>墙上时间 → UTC：夏令时结束那天 08:00～08:59 有两个可能（第一遍 GMT+3、第二遍 GMT+2），调用方要说明是哪一遍；
 *       开始那天 09:00～09:59 不存在（直接从 08:59:59 跳到 10:00:00）。</li>
 * </ul>
 * 比较一律用 UTC（技术方案 3.3），本类只做换算。
 */
public final class ServerTime {
  private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");

  /** 墙上时间落在重复的那一小时时，取第一遍还是第二遍。 */
  public enum Pass { FIRST, SECOND }

  private ServerTime() {}

  /** 某一刻的服务器时区偏移（小时）：2 或 3。 */
  public static int offsetHours(Instant utc) {
    return NEW_YORK.getRules().getOffset(utc).getTotalSeconds() / 3600 + 7;
  }

  public static LocalDateTime toWall(Instant utc) {
    return LocalDateTime.ofInstant(utc, ZoneOffset.ofHours(offsetHours(utc)));
  }

  public static LocalDate serverDay(Instant utc) {
    return toWall(utc).toLocalDate();
  }

  /**
   * 墙上时间 → UTC。落在不存在的那一小时抛异常；落在重复的那一小时按 pass 取（pass 为空时也抛异常，逼调用方想清楚）。
   */
  public static Instant toUtc(LocalDateTime wall, Pass pass) {
    Instant asGmt3 = wall.toInstant(ZoneOffset.ofHours(3));
    Instant asGmt2 = wall.toInstant(ZoneOffset.ofHours(2));
    boolean ok3 = offsetHours(asGmt3) == 3;
    boolean ok2 = offsetHours(asGmt2) == 2;
    if (ok3 && ok2) {
      if (pass == null) throw new IllegalArgumentException("墙上时间 " + wall + " 在夏令时结束那一小时里出现两遍，要说明是第几遍");
      return pass == Pass.FIRST ? asGmt3 : asGmt2;
    }
    if (ok3) return asGmt3;
    if (ok2) return asGmt2;
    throw new IllegalArgumentException("墙上时间 " + wall + " 不存在（夏令时开始那一小时被跳过）");
  }

  /** 服务器日的起点（含）：那天墙上 00:00 对应的 UTC。00:00 不会落在切换的那一小时里。 */
  public static Instant dayStartUtc(LocalDate day) {
    return toUtc(day.atStartOfDay(), null);
  }

  /** 服务器日的终点（不含）= 下一天的起点。切换日是 23 或 25 小时（T-8、T-10）。 */
  public static Instant dayEndUtc(LocalDate day) {
    return dayStartUtc(day.plusDays(1));
  }

  /**
   * 夏令时结束那天服务器 08:00～08:59（两遍都算）：会产生生效时刻的人工确认要禁（34 的 T-11，S-Q32）。
   * 那天 = 服务器日起点的偏移是 3、终点的偏移是 2（GMT+3 → GMT+2）；墙上时间 08 点那一小时在 UTC 里是连续两个小时。
   */
  public static boolean inDstEndHour(Instant utc) {
    LocalDateTime wall = toWall(utc);
    if (wall.getHour() != 8) return false;
    LocalDate day = wall.toLocalDate();
    return offsetHours(dayStartUtc(day)) == 3 && offsetHours(dayEndUtc(day)) == 2;
  }

  /**
   * UTC 时刻 → MT5 的时间秒数（"墙上时间当 UTC 数出来的秒数"），给 {@code deal/get_page} 这类按服务器时间查的接口用（技术方案 4.2 第 4 条
   * "墙上时间按 10.3 换算"、10.3"UTC → 墙上时间唯一"）。和 mt5-sim {@code ServerClock.toServerSeconds} 同一口径：UTC 秒 + 当时的偏移（2 或 3 小时）。
   */
  public static long toMt5Seconds(Instant utc) {
    return toWall(utc).toEpochSecond(ZoneOffset.UTC);
  }

  /** MT5 给的时间（"墙上时间当 UTC 数出来的秒数"）→ 墙上时间。 */
  public static LocalDateTime fromMt5Seconds(long serverSeconds) {
    return LocalDateTime.ofEpochSecond(serverSeconds, 0, ZoneOffset.UTC);
  }
}
