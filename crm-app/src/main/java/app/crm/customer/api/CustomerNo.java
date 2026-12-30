package app.crm.customer.api;

import java.util.Locale;
import java.util.Optional;
import java.util.random.RandomGenerator;
import java.util.regex.Pattern;

/**
 * 客户号（C162：对外编号不可推算；Amos 2026-12-13 定第 2 批就换）。
 *
 * <p><b>格式</b>：{@code C} + 10 个随机字符 + 1 个校验字符，共 12 个字符，如 {@code C8M3QZ7KD2X6}。
 * 字符集是 Crockford Base32（{@code 0-9} 和去掉 {@code I L O U} 的大写字母，共 32 个）。随机部分 50 位，由调用方给的
 * {@link RandomGenerator}（生产是 {@code SecureRandom}）生成：<b>不含日期、序号，也不由自增 id 推出</b>，看多少个号都推不出注册量和先后。
 * 列 {@code customer_no VARCHAR(16)} 不能改宽（迁移白名单只许 ADD），邮件变量 {@code customerNo} 也截在 16，所以定 12 个字符。
 *
 * <p><b>校验字符</b>：Luhn mod 32，只算随机的 10 个字符。任何一个字符抄错都能查出；相邻两个字符对调<b>除 0↔Z 外</b>都能查出
 * （N 是偶数时 0 和 N−1 对调后校验和不变，这是 Luhn mod N 的已知性质；{@code CustomerNoTest} 全量枚举并单独断言这个例外）。
 *
 * <p><b>给人看</b>：{@link #display} 4-4-4 分段（{@code C8M3 QZ7K D2XH}，14 个字符）。<b>输入</b>：{@link #normalize} 只给"专门输入客户号"的地方用
 * （去空格和连字符、转大写、O→0、I/L→1，再验校验字符）；混合搜索框要先 normalize 成功才按客户号查，不成功按别的字段查——
 * 不能把规范化套在邮箱、姓名上（《项目地图》约定）。
 *
 * <p><b>旧号</b>：第 2 批之前的 {@code KH-服务器日-序号} 只在测试数据里有，<b>不改写、并存</b>：{@link #normalize}、{@link #isValid} 照认，
 * {@link #display} 原样返回。新号永远以 {@code C} 开头、不含连字符，不会和旧号、权限点 {@code KH-01}、推广码 {@code IB…} 混。
 *
 * <p><b>客户号不是身份凭证</b>：谁拿到它都不能凭它登录、改资料、重置密码；门户接口没有一个以客户号作入参（{@code ExternalIdLeakContractTest}）。
 * 挡不住的：客户号本身被客户自己泄露出去后，别人知道"这个号存在"——号里没有别的信息，所以只泄露存在与否。
 */
public final class CustomerNo {
  /** Crockford Base32：没有 I L O U */
  public static final String ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
  public static final char PREFIX = 'C';
  /** 随机部分的字符数（50 位） */
  public static final int RANDOM_CHARS = 10;
  /** 规范形式的长度：前缀 + 随机 + 校验 */
  public static final int LENGTH = 1 + RANDOM_CHARS + 1;
  /** 输入超过这么长直接不认（不做无谓的处理） */
  static final int INPUT_MAX = 64;

  private static final int N = ALPHABET.length();
  private static final Pattern NEW = Pattern.compile("C[0-9A-HJKMNP-TV-Z]{" + (RANDOM_CHARS + 1) + "}");
  /** 旧格式 KH-yyMMdd-序号（序号至少 6 位；列宽 16 决定了实际最多 6 位） */
  private static final Pattern OLD = Pattern.compile("KH-\\d{6}-\\d{6,}");

  private CustomerNo() {}

  /** 生成一个新号（规范形式）。{@code random} 生产用 {@code SecureRandom}；测试可以给固定种子 */
  public static String generate(RandomGenerator random) {
    StringBuilder body = new StringBuilder(RANDOM_CHARS);
    for (int i = 0; i < RANDOM_CHARS; i++) body.append(ALPHABET.charAt(random.nextInt(N)));
    return PREFIX + body.toString() + checkChar(body);
  }

  /** 随机部分的校验字符（Luhn mod 32） */
  static char checkChar(CharSequence body) {
    int factor = 2;
    int sum = 0;
    for (int i = body.length() - 1; i >= 0; i--) {
      int addend = factor * ALPHABET.indexOf(body.charAt(i));
      factor = factor == 2 ? 1 : 2;
      sum += addend / N + addend % N;
    }
    return ALPHABET.charAt((N - sum % N) % N);
  }

  /** 随机部分 + 校验字符是否对得上 */
  static boolean checkOk(CharSequence bodyWithCheck) {
    int factor = 1;
    int sum = 0;
    for (int i = bodyWithCheck.length() - 1; i >= 0; i--) {
      int v = ALPHABET.indexOf(bodyWithCheck.charAt(i));
      if (v < 0) return false;
      int addend = factor * v;
      factor = factor == 2 ? 1 : 2;
      sum += addend / N + addend % N;
    }
    return sum % N == 0;
  }

  /** 新格式（规范形式、校验字符对） */
  public static boolean isNew(String no) {
    return no != null && NEW.matcher(no).matches() && checkOk(no.substring(1));
  }

  /** 旧格式 KH-日期-序号（只在第 2 批之前的测试数据里有） */
  public static boolean isOld(String no) {
    return no != null && OLD.matcher(no).matches();
  }

  /** 库里存的形式是否有效（新、旧两种都认） */
  public static boolean isValid(String no) {
    return isNew(no) || isOld(no);
  }

  /**
   * 把人输入的客户号变成库里存的形式；不像客户号就返回空（调用方按"不是客户号"处理，不查库）。
   * 只给专门输入客户号的地方用，见类说明。
   */
  public static Optional<String> normalize(String input) {
    if (input == null || input.length() > INPUT_MAX) return Optional.empty();
    // 全角（输入法全角模式打的 Ｃ８Ｍ３…、全角空格、全角连字符）先折成半角（crm-regression-fix-b#1 第 5 项：后台搜客户号全角搜不到）
    String t = java.text.Normalizer.normalize(input, java.text.Normalizer.Form.NFKC).strip().toUpperCase(Locale.ROOT);
    if (isOld(t)) return Optional.of(t);
    StringBuilder b = new StringBuilder(LENGTH);
    for (int i = 0; i < t.length(); i++) {
      char c = t.charAt(i);
      if (c == ' ' || c == '-' || c == ' ' || c == '\t') continue;
      if (c == 'O') c = '0';
      else if (c == 'I' || c == 'L') c = '1';
      b.append(c);
    }
    String n = b.toString();
    return isNew(n) ? Optional.of(n) : Optional.empty();
  }

  /** 给人看：新号 4-4-4 分段；旧号和认不出的原样返回 */
  public static String display(String no) {
    if (!isNew(no)) return no;
    return no.substring(0, 4) + " " + no.substring(4, 8) + " " + no.substring(8);
  }
}
