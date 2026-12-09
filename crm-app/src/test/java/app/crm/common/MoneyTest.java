package app.crm.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.money.Money;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 金额口径（说明书 34 的 M- 规则、技术方案 3.2）。这里是 common 的单元测试（TC 级）；对应的 AC（AC-34-51～56）随用到它的业务批次验。
 */
class MoneyTest {

  @Test
  void 外部原始金额四舍五入到分() {
    assertThat(Money.fromProvider("100.123456")).isEqualByComparingTo("100.12");
    assertThat(Money.fromProvider("99.995")).isEqualByComparingTo("100.00");
    assertThat(Money.fromProvider("99.995").scale()).isEqualTo(2);
  }

  @Test
  void 人填的金额最多两位小数() {
    assertThatThrownBy(() -> Money.parseInput("10.005")).hasMessage("金额最多两位小数");
    assertThatThrownBy(() -> Money.parseInput("0")).hasMessage("金额要大于 0");
    assertThatThrownBy(() -> Money.parseInput("abc")).hasMessage("金额格式不对");
    assertThat(Money.parseInput("10.50")).isEqualByComparingTo("10.5").extracting(BigDecimal::scale).isEqualTo(2);
    assertThat(Money.parseInput("10.500")).isEqualByComparingTo("10.50");
  }

  @Test
  void 佣金先乘后除_HALF_UP() {
    assertThat(Money.commission(3700, new BigDecimal("6.00"))).isEqualByComparingTo("2.22");
    assertThat(Money.commission(1, new BigDecimal("6.00"))).isEqualByComparingTo("0.00");
    assertThat(Money.commission(3300, new BigDecimal("6.25"))).isEqualByComparingTo("2.06");
    assertThat(Money.commission(100, new BigDecimal("0.40"))).isEqualByComparingTo("0.00");
    assertThat(Money.round(new BigDecimal("-2.065"))).isEqualByComparingTo("-2.07");
  }

  @Test
  void 汇总直接相加不再取整() {
    var three = List.of(new BigDecimal("2.06"), new BigDecimal("2.06"), new BigDecimal("2.06"));
    assertThat(Money.sum(three)).isEqualByComparingTo("6.18");
  }
}
