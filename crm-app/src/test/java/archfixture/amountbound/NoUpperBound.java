package archfixture.amountbound;

import java.math.BigDecimal;

/** 反例：只查 &gt; 0 和两位小数，没查上限 */
public class NoUpperBound {
  static void check(BigDecimal amount) {
    if (amount == null || amount.signum() <= 0 || amount.scale() > 2) throw new IllegalArgumentException("金额不对");
  }
}
