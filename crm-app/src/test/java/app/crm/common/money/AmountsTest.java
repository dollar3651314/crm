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

  private static void badFormat(String raw) {
    assertThatThrownBy(() -> Amounts.parse(raw)).as("[" + raw + "]").isInstanceOfSatisfying(BizException.class, e -> {
      assertThat(e.status()).isEqualTo(400);
      assertThat(e.code()).isEqualTo("AMOUNT_INVALID");
      assertThat(e.extra()).containsEntry("reason", "FORMAT");
      assertThat(e.getMessage()).contains("半角数字");
    });
    assertThat(Amounts.wellFormed(raw == null ? null : raw.strip())).as("wellFormed [" + raw + "]").isFalse();
  }

  @Test
  @DisplayName("crm-accept-fix#1 严格写法：半角数字、可选小数点、首尾空白去掉放行（负号交给调用方按 >0 拒，太大交给上限）；"
      + "科学计数、全角 / 别的语言的数字、正号、千分位、.5、1.、中间空格、十六进制、NaN、空都 400 AMOUNT_INVALID reason=FORMAT；整数 21 位、小数 9 位也拒")
  void strictParse() {
    assertThat(Amounts.parse("100")).isEqualByComparingTo("100");
    assertThat(Amounts.parse("100.50").toPlainString()).isEqualTo("100.50");
    assertThat(Amounts.parse(" 0.01 ")).isEqualByComparingTo("0.01");
    assertThat(Amounts.parse("007")).isEqualByComparingTo("7");
    assertThat(Amounts.parse("-5")).isEqualByComparingTo("-5");
    assertThat(Amounts.parse("12345678901234567890")).as("20 位照样解析，交给上限报 TOO_LARGE").isEqualByComparingTo("12345678901234567890");
    assertThat(Amounts.parse("1.00000001")).as("8 位小数照样解析，交给调用方报小数位").isEqualByComparingTo("1.00000001");
    invalid(Amounts.parse("1.001"));
    tooLarge(Amounts.parse("12345678901234567890").toPlainString());
    for (String raw : new String[] {"1e0", "1e-2", "1E1", "1e1", "1E+25", "\uFF11", "\uFF11\uFF10\uFF10", "\u0661", "\u0967", "+1", "1,000", ".5", "1.", "",
        "   ", "1 0", "1. 5", "0x10", "NaN", "Infinity", "-", "--1", "1..2", "1.2.3", "\u00A01", "123456789012345678901", "1.123456789", "１.５"}) {
      badFormat(raw);
    }
    badFormat(null);
  }

  @Test
  @DisplayName("系统参数的金额上限和资金上限是同一个数")
  void sameAsSystemParams() {
    assertThat(SystemParams.AMOUNT_MAX).isSameAs(Amounts.MAX);
  }
}
