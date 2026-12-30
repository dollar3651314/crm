package app.crm.common.money;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.error.BizException;
import app.crm.common.param.SystemParams;
import java.math.BigDecimal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** crm-regression-fix-a#1 X09：资金金额统一上限（金额列 DECIMAL(18,2)；以前超长金额一路走到写库 500） */
class AmountsTest {

  private static void tooLarge(String v) {
    assertThatThrownBy(() -> Amounts.requirePositive(new BigDecimal(v))).isInstanceOfSatisfying(BizException.class, e -> {
      assertThat(e.status()).isEqualTo(400);
      assertThat(e.code()).isEqualTo("AMOUNT_INVALID");
      assertThat(e.extra()).containsEntry("reason", "TOO_LARGE").containsEntry("max", "9999999999.99");
    });
  }

  private static void invalid(BigDecimal v) {
    assertThatThrownBy(() -> Amounts.requirePositive(v)).isInstanceOfSatisfying(BizException.class, e -> {
      assertThat(e.status()).isEqualTo(400);
      assertThat(e.code()).isEqualTo("AMOUNT_INVALID");
      assertThat(e.extra()).doesNotContainKey("reason");
    });
  }

  @Test
  @DisplayName("上限 9999999999.99 放行、多 0.01 拒；20 位数字、科学计数法写的大数都拒，400 AMOUNT_INVALID reason=TOO_LARGE 带 max")
  void upperBound() {
    assertThat(Amounts.requirePositive(new BigDecimal("9999999999.99"))).isEqualByComparingTo("9999999999.99");
    assertThat(Amounts.requirePositive(new BigDecimal("0.01"))).isEqualByComparingTo("0.01");
    tooLarge("10000000000.00");
    tooLarge("12345678901234567890");
    tooLarge("1E+25");
    Amounts.requireNotTooLarge(null);
    Amounts.requireNotTooLarge(new BigDecimal("9999999999.99"));
  }

  @Test
  @DisplayName("空、0、负数、3 位小数照旧 AMOUNT_INVALID（不带 TOO_LARGE）")
  void basicRules() {
    invalid(null);
    invalid(BigDecimal.ZERO);
    invalid(new BigDecimal("-1"));
    invalid(new BigDecimal("1.001"));
  }

  @Test
  @DisplayName("系统参数的金额上限和资金上限是同一个数")
  void sameAsSystemParams() {
    assertThat(SystemParams.AMOUNT_MAX).isSameAs(Amounts.MAX);
  }
}
