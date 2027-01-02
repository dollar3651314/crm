package app.crm.common.metrics;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;

/**
 * 界面改版 PR2（crm-ui-refresh#7，产品《改版需求说明-后端展示项》）新增展示项的口径，<b>集中在这一处</b>：
 * 第 5 节 6 条待定口径（Q1～Q6）Amos 没回复，按产品默认做；他改了以后只改这里（和这里点名的 SQL 片段）。
 *
 * <ul>
 *   <li>Q1 今日返佣 = 今天（服务器日）成交产生的佣金明细合计，按成交的服务器日 {@link #COMMISSION_DAY_COLUMN} 归日，
 *       状态 {@link #COMMISSION_STATUS_SQL}（含待结算、已结、冻结的）；不是第二天 00:20 入账的日结数。</li>
 *   <li>Q2 较昨日 % = (今天 − 昨天全天) ÷ 昨天全天，保留 1 位；昨天是 0 → null（页面"—"），{@link #changePct}。
 *       切"近 7 天 / 本月"时和上一段比（上一个 7 天 / 上月同期，{@link #previous}）。</li>
 *   <li>Q3 本月 Top 5 IB = 本月每个 IB 本人那一层的佣金明细合计（状态同 Q1），倒序取 {@link #TOP_IB_LIMIT}，并列按 IB 客户号升序。</li>
 *   <li>Q4 IB 本月入金 = 名下交易账号所属客户的净入金（入金含冲正 − 已完成出金），一个客户只算一次；{@link #IB_DEPOSIT_MINUS_WITHDRAW}。</li>
 *   <li>Q5 IB 本月手数较上月 = 和上月同期（1 号到今天同一日，上月没有这一天取上月最后一天）比，{@link #samePeriodLastMonth}。</li>
 *   <li>Q6 门户浮动盈亏 = 净值 − 余额 − 信用（没有信用按 0），{@link #floatingPl}。</li>
 * </ul>
 * 金额一律两位小数、四舍五入（同日报 {@code DailyReportService.money}），{@link #money}。
 */
public final class DisplayMetrics {
  private DisplayMetrics() {}

  /** Q1 / Q3：佣金明细按哪个日子归日（成交的服务器日；要改成"进哪天的日结单"就换成 settle_day） */
  public static final String COMMISSION_DAY_COLUMN = "ci.server_day";
  /** Q1 / Q3：算哪些状态的佣金明细（默认全部：待结算 PENDING、已结 SETTLED、冻结的都算；只算已结就改成 ci.status = 'SETTLED'） */
  public static final String COMMISSION_STATUS_SQL = "1 = 1";
  /** Q3：看板排几名 */
  public static final int TOP_IB_LIMIT = 5;
  /** Q4：IB 本月入金要不要减掉出金（默认减：净入金） */
  public static final boolean IB_DEPOSIT_MINUS_WITHDRAW = true;
  /** 近 30 天趋势（含今天） */
  public static final int TREND_DAYS = 30;
  /** 门户 IB 首页每日佣金折线（含今天） */
  public static final int IB_DAILY_DAYS = 14;

  /** 看板的时间段：今天 / 近 7 天 / 本月（服务器日） */
  public enum Span {
    TODAY, D7, MONTH;

    /** {@code today|7d|month}，空 = 今天；别的值 null（调用方回 400） */
    public static Span of(String s) {
      if (s == null || s.isBlank() || "today".equals(s)) return TODAY;
      if ("7d".equals(s)) return D7;
      if ("month".equals(s)) return MONTH;
      return null;
    }
  }

  /** 一段服务器日（含两头） */
  public record Days(LocalDate from, LocalDate to) {
    public boolean contains(LocalDate d) {
      return !d.isBefore(from) && !d.isAfter(to);
    }
  }

  /** 这一段（含今天） */
  public static Days current(Span span, LocalDate today) {
    return switch (span) {
      case TODAY -> new Days(today, today);
      case D7 -> new Days(today.minusDays(6), today);
      case MONTH -> new Days(today.withDayOfMonth(1), today);
    };
  }

  /** Q2：拿来比的上一段：昨天全天 / 上一个 7 天 / 上月同期 */
  public static Days previous(Span span, LocalDate today) {
    return switch (span) {
      case TODAY -> new Days(today.minusDays(1), today.minusDays(1));
      case D7 -> new Days(today.minusDays(13), today.minusDays(7));
      case MONTH -> samePeriodLastMonth(today);
    };
  }

  /** Q5：上月同期 = 上月 1 号到上月同一日（上月没有这一天 → 上月最后一天） */
  public static Days samePeriodLastMonth(LocalDate today) {
    LocalDate first = today.withDayOfMonth(1).minusMonths(1);
    int day = Math.min(today.getDayOfMonth(), first.lengthOfMonth());
    return new Days(first, first.withDayOfMonth(day));
  }

  /** Q2 / Q5：变化百分比，一位小数四舍五入；上一段是 0（或没有）→ null（页面"—"） */
  public static String changePct(BigDecimal cur, BigDecimal prev) {
    if (cur == null || prev == null || prev.signum() == 0) return null;
    return cur.subtract(prev).multiply(BigDecimal.valueOf(100)).divide(prev.abs(), 1, RoundingMode.HALF_UP).toPlainString();
  }

  /** 比例（百分数，一位小数）；分母 0 → null */
  public static String ratePct(long num, long den) {
    if (den <= 0) return null;
    return BigDecimal.valueOf(num).multiply(BigDecimal.valueOf(100)).divide(BigDecimal.valueOf(den), 1, RoundingMode.HALF_UP).toPlainString();
  }

  /** Q6：浮动盈亏 = 净值 − 余额 − 信用；净值或余额取不到 → null */
  public static BigDecimal floatingPl(BigDecimal equity, BigDecimal balance, BigDecimal credit) {
    if (equity == null || balance == null) return null;
    return equity.subtract(balance).subtract(credit == null ? BigDecimal.ZERO : credit).setScale(2, RoundingMode.HALF_UP);
  }

  /** 金额两位小数、四舍五入 */
  public static String money(BigDecimal v) {
    return (v == null ? BigDecimal.ZERO : v).setScale(2, RoundingMode.HALF_UP).toPlainString();
  }
}
