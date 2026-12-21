package app.crm.customer.api;

/**
 * 打码名（第 2 批 B1，PR-③ 方案 G1、G6、G12）：给"别人"看一个客户时只给这个——推荐人条、"我的"里的推荐人、IB 收到的新客户通知。
 * 规则：姓名的第一个字母或数字 + {@code **}（"Rina" → {@code R**}、"张三" → {@code 张**}）；没填姓名就用邮箱 @ 前面的第一个字母或数字；
 * 都取不到（全是符号、控制字符）回 {@code ***}。只取字母和数字：姓名开头的双向控制字符、标签之类不会被带出去。
 * 不带客户号、邮箱、内部 id（C162）。
 */
public final class MaskedName {
  private MaskedName() {}

  public static String of(String name, String email) {
    String first = firstLetterOrDigit(name);
    if (first == null && email != null) {
      int at = email.indexOf('@');
      first = firstLetterOrDigit(at < 0 ? email : email.substring(0, at));
    }
    return first == null ? "***" : first + "**";
  }

  /**
   * 打码邮箱（第 5 批 B5-10，AC-36-03：{@code r***@example.com}）：@ 前面只留第一个字母或数字，域名照给；取不到回 {@code ***}。
   * 规则同后台日志的 MG-7（{@code AdminAuthService.maskEmail}，那个在 admin 模块里、门户调不到），这里只多一条"只取字母和数字"。
   */
  public static String email(String email) {
    if (email == null) return "***";
    int at = email.indexOf('@');
    String first = firstLetterOrDigit(at < 0 ? email : email.substring(0, at));
    if (first == null || at <= 0) return "***";
    return first + "***" + email.substring(at);
  }

  private static String firstLetterOrDigit(String s) {
    if (s == null) return null;
    for (int i = 0; i < s.length(); ) {
      int cp = s.codePointAt(i);
      if (Character.isLetterOrDigit(cp)) return new String(Character.toChars(cp));
      i += Character.charCount(cp);
    }
    return null;
  }
}
