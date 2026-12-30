package archfixture.amountbound;

import app.crm.common.money.Amounts;
import java.math.BigDecimal;

/** 正例：查了上限；只查正负的不算金额规则 */
public class WithAmounts {
  static void check(BigDecimal amount) {
    if (amount == null || amount.signum() <= 0 || amount.scale() > 2) throw new IllegalArgumentException("金额不对");
    Amounts.requireNotTooLarge(amount);
  }

  static boolean positive(BigDecimal v) {
    return v.signum() > 0;
  }
}
