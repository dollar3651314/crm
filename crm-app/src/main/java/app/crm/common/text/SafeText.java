package app.crm.common.text;

import java.util.regex.Pattern;

/**
 * 看不见、会改显示方向、能伪造换行的字（第 1 批 D3b 从 {@code admin.auth.Reset2faService} 挪到 common：邮件模板在 notify 模块里渲染，
 * 模块边界不许 notify 调 admin 的内部类；规则和行为一个字没改，Reset2faService 原来的 BAD_OPERATOR_CHAR、visible、clip 都转到这里）。
 * 规则的来历（PR #14、#15、#16 的审查）见 Reset2faService 的注释。
 */
public final class SafeText {
  private SafeText() {}

  /** 不许的字：控制、格式（方向控制、零宽）、行段分隔符、单独的代理码元、私用区、未分配码位、看不见的填充字、U+034F */
  public static final Pattern BAD_CHAR =
      Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}\\p{Cs}\\p{Co}\\p{Cn}\\u3164\\u115F\\u1160\\uFFA0\\u2800\\u034F]");
  /** 组合附加符最多连着几个（越南文分解写法要 2 个；再多就是 Zalgo 叠字） */
  public static final int MAX_COMBINING_RUN = 3;
  public static final Pattern COMBINING_RUN = Pattern.compile("\\p{M}{" + (MAX_COMBINING_RUN + 1) + ",}");

  /**
   * 第一个不合格的字（BAD_CHAR 里的、或连着超过 MAX_COMBINING_RUN 个组合附加符的开头），写成 U+XXXX；都合格返回 null。
   * 和后台员工名、驳回原因（admin.auth 的 checkChars / ApprovalAdminService.text）同一套规则，给不能依赖 admin 内部类的模块用
   * （KYC 驳回的逐项原因，PR #25 联合审查 🟡2）。多行文字调用前先把换行换成空格。
   */
  public static String firstBad(String value) {
    if (value == null) return null;
    java.util.regex.Matcher m = BAD_CHAR.matcher(value);
    if (m.find()) return String.format("U+%04X", value.codePointAt(m.start()));
    java.util.regex.Matcher c = COMBINING_RUN.matcher(value);
    if (c.find()) return String.format("U+%04X", value.codePointAt(c.start()));
    return null;
  }

  /**
   * 不许的字、过长的组合附加符串换成看得见的 \\uXXXX（BMP 以外写成 \\u{XXXXX}）；反斜杠本身写成 \\\\。
   * 输出里每个反斜杠都开头一个转义，所以同一个值只能转一次。
   */
  public static String visible(String s) {
    if (s == null) return null;
    StringBuilder b = new StringBuilder();
    int run = 0;
    for (int c : s.codePoints().toArray()) {
      String ch = new String(Character.toChars(c));
      boolean mark = ch.matches("\\p{M}");
      run = mark ? run + 1 : 0;
      if (c == '\\') b.append("\\\\");
      else if (BAD_CHAR.matcher(ch).matches() || run > MAX_COMBINING_RUN) b.append(c > 0xFFFF ? String.format("\\u{%X}", c) : String.format("\\u%04X", c));
      else b.appendCodePoint(c);
    }
    return b.toString();
  }

  /** 按字（码点）截到 max 个，截了在末尾加"…"；不把 visible 转出来的 \\uXXXX、\\u{…}、\\\\ 截成半截 */
  public static String clip(String s, int max) {
    if (s == null) return null;
    String t = s.strip();
    if (t.codePointCount(0, t.length()) <= max) return t;
    int cut = t.offsetByCodePoints(0, max);
    for (int i = 0; i < cut; ) {
      int len = 1;
      if (t.charAt(i) == '\\' && i + 1 < t.length()) {
        char n = t.charAt(i + 1);
        if (n == '\\') len = 2;
        else if (n == 'u' && i + 2 < t.length() && t.charAt(i + 2) == '{') len = Math.max(t.indexOf('}', i) + 1 - i, 1);
        else if (n == 'u') len = Math.min(6, t.length() - i);
      } else len = Character.charCount(t.codePointAt(i));
      if (i + len > cut) {
        cut = i;
        break;
      }
      i += len;
    }
    return t.substring(0, cut) + "…";
  }
}
