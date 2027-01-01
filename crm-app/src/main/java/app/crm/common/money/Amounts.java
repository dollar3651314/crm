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

  /** 金额写法不对时 extra.reason（crm-accept-fix#1） */
  public static final String FORMAT = "FORMAT";
  /** 整数部分最多几位：多于 10 位的照样解析，交给 {@link #requirePositive} 报 TOO_LARGE（提示里有上限）；再长就是乱填，直接报写法不对 */
  static final int INT_DIGITS_MAX = 20;
  /** 小数部分最多几位：3～8 位照样解析，交给调用方报"最多两位小数" */
  static final int FRACTION_DIGITS_MAX = 8;

  /**
   * 严格解析人填的金额（crm-accept-fix#1，整体验收 🟡1：门户划转收了 "1e0"、"1e-2"、全角 "１"，后台调账收了 "1e1"）：
   * 去掉首尾空白后只认 [-]半角数字[.半角数字]——整数部分 1～{@value #INT_DIGITS_MAX} 位、小数部分 1～{@value #FRACTION_DIGITS_MAX} 位；
   * 科学计数、全角数字、别的语言的数字、正号、千分位逗号、".5"、"1."、空都拒：400 {@code AMOUNT_INVALID}，{@code extra.reason = FORMAT}。
   * 负号照收（交给调用方按"必须大于 0"报，提示不变）。只管写法，大小、小数位由调用方（{@link #requirePositive} 等）查。
   * 所有收人填金额的入口都经这里（清单见项目地图「金额写法」；JSON 里的 BigDecimal 字段用 {@link Strict}）。
   */
  public static BigDecimal parse(String raw) {
    if (raw == null) throw badFormat();
    String s = raw.strip();
    if (!wellFormed(s)) throw badFormat();
    return new BigDecimal(s);
  }

  /** 写法对不对（不抛错；给只想判断的地方用，例如系统参数） */
  public static boolean wellFormed(String s) {
    if (s == null) return false;
    int i = 0, n = s.length();
    if (i < n && s.charAt(i) == '-') i++;
    int intStart = i;
    while (i < n && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
    int intDigits = i - intStart;
    if (intDigits < 1 || intDigits > INT_DIGITS_MAX) return false;
    if (i == n) return true;
    if (s.charAt(i) != '.') return false;
    i++;
    int fracStart = i;
    while (i < n && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
    int fracDigits = i - fracStart;
    return i == n && fracDigits >= 1 && fracDigits <= FRACTION_DIGITS_MAX;
  }

  public static BizException badFormat() {
    return new BizException(400, AMOUNT_INVALID, "金额格式不对：只能填半角数字和小数点，例如 100 或 100.50", Map.of("reason", FORMAT));
  }

  /**
   * JSON 请求体里 BigDecimal 金额字段的严格解析：{@code @JsonDeserialize(using = Amounts.Strict.class)}。
   * 字符串和数字两种写法都按原文走 {@link #parse}（数字 1e1、1E1 照样拒，不先变成 10）；写法不对抛的 {@link BizException}
   * 由 {@code ApiExceptionHandler} 从"请求格式不对"里取出来，照样回 400 AMOUNT_INVALID reason=FORMAT
   */
  public static final class Strict extends tools.jackson.databind.ValueDeserializer<BigDecimal> {
    @Override
    public BigDecimal deserialize(tools.jackson.core.JsonParser p, tools.jackson.databind.DeserializationContext ctx) {
      tools.jackson.core.JsonToken t = p.currentToken();
      if (t == tools.jackson.core.JsonToken.VALUE_STRING || t == tools.jackson.core.JsonToken.VALUE_NUMBER_INT
          || t == tools.jackson.core.JsonToken.VALUE_NUMBER_FLOAT) return parse(p.getString());
      throw badFormat();
    }
  }

  public static BizException tooLarge() {
    return new BizException(400, AMOUNT_INVALID, "金额太大，单笔最多 " + MAX.toPlainString(),
        Map.of("reason", TOO_LARGE, "max", MAX.toPlainString()));
  }
}
