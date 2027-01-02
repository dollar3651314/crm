package app.crm.common.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.common.metrics.DisplayMetrics.Span;
import java.math.BigDecimal;
import java.time.LocalDate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 界面改版 PR2 的口径（Q2、Q5、Q6、认证通过率）：一处改、这里守着 */
class DisplayMetricsTest {
  static BigDecimal d(String s) {
    return new BigDecimal(s);
  }

  @Test
  @DisplayName("Q2 变化百分比：一位小数四舍五入；上一段 0 / 没有 → null；上一段负数按绝对值做分母（净入金从 −20 变 −30 是 −50%）")
  void changePct() {
    assertThat(DisplayMetrics.changePct(d("15.00"), d("7.50"))).isEqualTo("100.0");
    assertThat(DisplayMetrics.changePct(d("1"), d("3"))).isEqualTo("-66.7");
    assertThat(DisplayMetrics.changePct(d("2"), d("3"))).isEqualTo("-33.3");
    assertThat(DisplayMetrics.changePct(d("10.05"), d("10"))).as("0.5 进位").isEqualTo("0.5");
    assertThat(DisplayMetrics.changePct(d("-30"), d("-20"))).isEqualTo("-50.0");
    assertThat(DisplayMetrics.changePct(d("5"), d("0.00"))).isNull();
    assertThat(DisplayMetrics.changePct(d("0"), d("0"))).isNull();
    assertThat(DisplayMetrics.changePct(d("5"), null)).isNull();
  }

  @Test
  @DisplayName("时间段：今天比昨天全天；近 7 天（含今天）比上一个 7 天；本月比上月同期")
  void spans() {
    LocalDate t = LocalDate.of(2027, 1, 20);
    assertThat(DisplayMetrics.current(Span.TODAY, t)).isEqualTo(new DisplayMetrics.Days(t, t));
    assertThat(DisplayMetrics.previous(Span.TODAY, t)).isEqualTo(new DisplayMetrics.Days(t.minusDays(1), t.minusDays(1)));
    assertThat(DisplayMetrics.current(Span.D7, t)).isEqualTo(new DisplayMetrics.Days(LocalDate.of(2027, 1, 14), t));
    assertThat(DisplayMetrics.previous(Span.D7, t)).isEqualTo(new DisplayMetrics.Days(LocalDate.of(2027, 1, 7), LocalDate.of(2027, 1, 13)));
    assertThat(DisplayMetrics.current(Span.MONTH, t)).isEqualTo(new DisplayMetrics.Days(LocalDate.of(2027, 1, 1), t));
    assertThat(DisplayMetrics.previous(Span.MONTH, t)).isEqualTo(new DisplayMetrics.Days(LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 20)));
    assertThat(Span.of(null)).isEqualTo(Span.TODAY);
    assertThat(Span.of("")).isEqualTo(Span.TODAY);
    assertThat(Span.of("7d")).isEqualTo(Span.D7);
    assertThat(Span.of("month")).isEqualTo(Span.MONTH);
    assertThat(Span.of("30d")).isNull();
  }

  @Test
  @DisplayName("Q5 上月同期：上月没有这一天（3-31、闰年 3-30）取上月最后一天；1 号只比上月 1 号")
  void samePeriodLastMonth() {
    assertThat(DisplayMetrics.samePeriodLastMonth(LocalDate.of(2027, 3, 31))).isEqualTo(new DisplayMetrics.Days(LocalDate.of(2027, 2, 1), LocalDate.of(2027, 2, 28)));
    assertThat(DisplayMetrics.samePeriodLastMonth(LocalDate.of(2028, 3, 30))).isEqualTo(new DisplayMetrics.Days(LocalDate.of(2028, 2, 1), LocalDate.of(2028, 2, 29)));
    assertThat(DisplayMetrics.samePeriodLastMonth(LocalDate.of(2027, 5, 1))).isEqualTo(new DisplayMetrics.Days(LocalDate.of(2027, 4, 1), LocalDate.of(2027, 4, 1)));
    assertThat(DisplayMetrics.samePeriodLastMonth(LocalDate.of(2027, 1, 20))).isEqualTo(new DisplayMetrics.Days(LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 20)));
  }

  @Test
  @DisplayName("Q6 浮动盈亏 = 净值 − 余额 − 信用（信用没有按 0）；净值或余额取不到 → null；认证通过率分母 0 → null")
  void floatingAndRate() {
    assertThat(DisplayMetrics.floatingPl(d("601.00"), d("500.00"), d("100.00"))).isEqualByComparingTo("1.00");
    assertThat(DisplayMetrics.floatingPl(d("450.00"), d("500.00"), null)).isEqualByComparingTo("-50.00");
    assertThat(DisplayMetrics.floatingPl(d("450.00"), d("500.00"), null).toPlainString()).isEqualTo("-50.00");
    assertThat(DisplayMetrics.floatingPl(null, d("500.00"), d("0"))).isNull();
    assertThat(DisplayMetrics.floatingPl(d("1"), null, d("0"))).isNull();
    assertThat(DisplayMetrics.ratePct(1, 3)).isEqualTo("33.3");
    assertThat(DisplayMetrics.ratePct(2, 3)).isEqualTo("66.7");
    assertThat(DisplayMetrics.ratePct(0, 0)).isNull();
    assertThat(DisplayMetrics.money(d("1.005"))).isEqualTo("1.01");
  }
}
