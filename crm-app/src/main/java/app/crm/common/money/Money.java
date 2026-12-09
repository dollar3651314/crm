package app.crm.common.money;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 金额口径（技术方案 3.2，说明书 34 的 M-1～M-7）：USD 金额一律 {@code BigDecimal}、2 位小数；四舍五入用 {@link RoundingMode#HALF_UP}
 * （负数按绝对值进位：-2.065 → -2.07）；汇总直接相加、不再取整。不用 double。
 */
public final class Money {
  public static final int SCALE = 2;

  private Money() {}

  /** 人填的金额（出金、调账）：最多 2 位小数、大于 0，否则拒绝（M-6："金额最多两位小数"）。 */
  public static BigDecimal parseInput(String text) {
    BigDecimal v;
    try {
      v = new BigDecimal(text.trim());
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("金额格式不对");
    }
    if (v.stripTrailingZeros().scale() > SCALE) throw new IllegalArgumentException("金额最多两位小数");
    if (v.signum() <= 0) throw new IllegalArgumentException("金额要大于 0");
    return v.setScale(SCALE, RoundingMode.UNNECESSARY);
  }

  /** 外部给的原始金额（TopUP 回调实付，可能 6 位以上小数）：四舍五入到分（M-5：100.123456 → 100.12，99.995 → 100.00）。 */
  public static BigDecimal fromProvider(String raw) {
    return new BigDecimal(raw.trim()).setScale(SCALE, RoundingMode.HALF_UP);
  }

  /**
   * 一条佣金明细：HALF_UP(成交量原值 × 每手额度 ÷ 10000, 2)，先乘后除（技术方案 3.2；F22：3700 × 6.00 ÷ 10000 = 2.22）。
   * 成交量原值 = 手数 × 10000【推断，上线前实测 T7】。
   */
  public static BigDecimal commission(long volumeRaw, BigDecimal ratePerLot) {
    return BigDecimal.valueOf(volumeRaw).multiply(ratePerLot).divide(BigDecimal.valueOf(10000), SCALE, RoundingMode.HALF_UP);
  }

  /** 四舍五入到分（HALF_UP）。 */
  public static BigDecimal round(BigDecimal v) {
    return v.setScale(SCALE, RoundingMode.HALF_UP);
  }

  /** 汇总：明细直接相加，不再取整（M-3）。 */
  public static BigDecimal sum(Iterable<BigDecimal> items) {
    BigDecimal s = BigDecimal.ZERO.setScale(SCALE);
    for (BigDecimal x : items) s = s.add(x);
    return s;
  }
}
