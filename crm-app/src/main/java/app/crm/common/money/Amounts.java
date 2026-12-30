package app.crm.common.money;

import app.crm.common.error.BizException;
import java.math.BigDecimal;
import java.util.Map;

/**
 * 资金金额的统一校验（crm-regression-fix-a#1 X09：调账、划转填 20 位数字回 500）。
 * 资金金额列都是 DECIMAL(18,2)，超过的金额以前一路走到写库才报错（500，调账单号已经分出去、跳号）；
 * 现在在入口就拒：400 {@code AMOUNT_INVALID}，{@code extra.reason = TOO_LARGE}、{@code extra.max} 给前端拼提示。
 */
public final class Amounts {
  /** 单笔金额上限（和系统参数的金额上限同一个数） */
  public static final BigDecimal MAX = new BigDecimal("9999999999.99");
  public static final String AMOUNT_INVALID = "AMOUNT_INVALID";
  public static final String TOO_LARGE = "TOO_LARGE";

  private Amounts() {}

  /** 必填、&gt; 0、最多两位小数、不超过 {@link #MAX}；返回原值 */
  public static BigDecimal requirePositive(BigDecimal amount) {
    if (amount == null || amount.signum() <= 0 || amount.scale() > 2) {
      throw new BizException(400, AMOUNT_INVALID, "金额必须大于 0、最多两位小数");
    }
    requireNotTooLarge(amount);
    return amount;
  }

  /** 只查上限（其余规则由调用方自己查） */
  public static void requireNotTooLarge(BigDecimal amount) {
    if (amount != null && amount.compareTo(MAX) > 0) throw tooLarge();
  }

  public static BizException tooLarge() {
    return new BizException(400, AMOUNT_INVALID, "金额太大，单笔最多 " + MAX.toPlainString(),
        Map.of("reason", TOO_LARGE, "max", MAX.toPlainString()));
  }
}
