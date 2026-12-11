package app.crm.notify.api;

import app.crm.common.text.SafeText;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 通知模板的写法（技术方案 9.2：只做变量替换；第 1 批 D3b）。保存、预览、种子检查（M3）、发信渲染用的都是这一份。
 * <ul>
 *   <li>变量写成 {@code {name}}：单花括号，名字是小写字母开头的英文字母（{@link #NAME}），中间不许有空格。
 *       {@code {{name}}}、{@code { name }}、{@code {Name}}、{@code ${name}}、落单的花括号、全角或别的长得像花括号的字一律"写法不对"。</li>
 *   <li>渲染只扫一遍：变量值里就算有 {@code {code}} 也原样输出，不会再被换掉；每个值先 {@code SafeText.visible} 再截短。</li>
 *   <li>保存时：主题、正文不能空（只有空格也算空）；主题最多 {@link #SUBJECT_MAX} 个字、不能有换行；正文最多 {@link #BODY_MAX} 个字，只许 LF 换行；
 *       控制字符、方向控制、零宽字符等（{@code SafeText.BAD_CHAR}）、连着超过 3 个组合附加符、行首单独的组合附加符都不许；
 *       不许写网址（链接只能来自 {@code {link}} 变量：防止后台账号被盗后把邀请信改成钓鱼链接，D3 方案攻击者走查）。</li>
 *   <li>每种语言的主题 + 正文合起来要用到全部必须的变量；用到目录以外的变量不让保存。</li>
 * </ul>
 */
public final class TemplateText {
  private TemplateText() {}

  public static final int SUBJECT_MAX = 200;
  public static final int BODY_MAX = 4000;
  public static final Pattern NAME = Pattern.compile("[a-z][A-Za-z]{0,31}");
  /** 长得像花括号的字：全角、小写变体、装饰用 */
  static final String LOOKALIKE = "｛｝﹛﹜❴❵︷︸";
  /**
   * 网址（变量本身先挖掉再查）：带协议的（{@code xx://}）、{@code www.} 开头的、和"域名"。域名的点只认英文句点和全角点（{@code .．｡}），
   * 不认中文句号 {@code 。}（邮件程序不会把它当网址；"请绑定 2FA。Google 验证器"是正常文字，PR #19 产品审查 🟡2）。
   * 点后面是：全小写的两个以上字母（{@code evil.zone}、{@code evil.com}），或常见顶级域名不论大小写（{@code EVIL.COM}、{@code Evil.Top}）；
   * 后面不能紧跟字母数字。所以句子里"句点 + 大写开头的词"（{@code support.If not you}）不算网址。
   * 漏判：大写写的冷门顶级域名（{@code EVIL.ZONE}）；链接本来就只该来自 {@code {link}} 变量，这条规则是防手滑和防最粗的钓鱼改法。
   */
  static final Pattern LINK = Pattern.compile("(?i:[a-z][a-z0-9+.-]*://|www[.．｡])"
      + "|[A-Za-z0-9-]+[.．｡](?:[a-z]{2,}|(?i:" + String.join("|", TLDS()) + "))(?![A-Za-z0-9-])");

  /**
   * 常见顶级域名（大小写都算网址）：通用的 + 常见国家地区的。故意不放和英文常用词同形的（in、it、me、my、to、us、id、la、so、do、no……），
   * 免得"support.In the meantime"被误判；这些小写写时照样被前一条"全小写"规则认出来。
   */
  private static List<String> TLDS() {
    return List.of("com", "net", "org", "info", "biz", "io", "co", "app", "dev", "xyz", "top", "shop", "site", "online", "club", "link", "click", "live", "vip",
        "pro", "tv", "cc", "ws", "icu", "buzz", "fun", "store", "tech", "cn", "hk", "tw", "mo", "jp", "kr", "sg", "uk", "de", "fr", "ru", "ly", "ai", "gg", "vn",
        "th", "ph", "au", "ca", "br", "mx", "eu", "ae", "cy", "mt", "ch", "nl", "es");
  }
  private static final Pattern MARK = Pattern.compile("\\p{M}");

  /** 一处问题：code 是 EMPTY / TOO_LONG / BAD_CHAR / VAR_SYNTAX / UNKNOWN_VAR / MISSING_VAR / LINK；detail 是变量名、字符（U+XXXX）或上限 */
  public record Problem(String code, String detail) {
    public Map<String, Object> json() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("code", code);
      if (detail != null) m.put("detail", detail);
      return m;
    }
  }

  /** 拆出来的一段：要么是文字，要么是变量 */
  record Piece(String text, String var) {}

  /** 拆分；写法不对抛 {@link Syntax}（at 是出错位置附近的原文） */
  static List<Piece> split(String s) {
    List<Piece> out = new ArrayList<>();
    StringBuilder lit = new StringBuilder();
    int i = 0;
    while (i < s.length()) {
      char c = s.charAt(i);
      if (LOOKALIKE.indexOf(c) >= 0) throw new Syntax(around(s, i));
      if (c == '}') throw new Syntax(around(s, i));
      if (c == '{') {
        int end = s.indexOf('}', i + 1);
        if (end < 0) throw new Syntax(around(s, i));
        String name = s.substring(i + 1, end);
        if (!NAME.matcher(name).matches()) throw new Syntax(around(s, i));
        if (i > 0 && s.charAt(i - 1) == '$') throw new Syntax(around(s, i - 1));
        if (lit.length() > 0) out.add(new Piece(lit.toString(), null));
        lit.setLength(0);
        out.add(new Piece(null, name));
        i = end + 1;
        continue;
      }
      lit.append(c);
      i++;
    }
    if (lit.length() > 0) out.add(new Piece(lit.toString(), null));
    return out;
  }

  static final class Syntax extends RuntimeException {
    Syntax(String at) {
      super(at, null, false, false);
    }
  }

  private static String around(String s, int i) {
    int a = Math.max(0, i);
    int b = Math.min(s.length(), i + 12);
    return s.substring(a, b);
  }

  /** 一段文字里用到的变量（写法不对抛 Syntax） */
  public static Set<String> vars(String s) {
    Set<String> out = new LinkedHashSet<>();
    for (Piece p : split(s)) if (p.var() != null) out.add(p.var());
    return out;
  }

  /** 查一段（主题或正文）；没问题返回 null */
  static Problem checkOne(TemplateKey key, String s, boolean subject) {
    if (s == null || s.isBlank()) return new Problem("EMPTY", null);
    int max = subject ? SUBJECT_MAX : BODY_MAX;
    if (s.codePointCount(0, s.length()) > max) return new Problem("TOO_LONG", String.valueOf(max));
    for (int i = 0; i < s.length(); ) {
      int cp = s.codePointAt(i);
      String ch = new String(Character.toChars(cp));
      boolean okNewline = cp == '\n' && !subject;
      if (!okNewline && SafeText.BAD_CHAR.matcher(ch).matches()) return new Problem("BAD_CHAR", u(cp));
      if (MARK.matcher(ch).matches() && (i == 0 || s.charAt(i - 1) == '\n')) return new Problem("BAD_CHAR", u(cp));
      i += Character.charCount(cp);
    }
    Matcher run = SafeText.COMBINING_RUN.matcher(s);
    if (run.find()) return new Problem("BAD_CHAR", u(s.codePointAt(run.start())));
    List<Piece> pieces;
    try {
      pieces = split(s);
    } catch (Syntax e) {
      return new Problem("VAR_SYNTAX", e.getMessage());
    }
    StringBuilder lit = new StringBuilder();
    for (Piece p : pieces) {
      if (p.var() == null) lit.append(p.text());
      else {
        if (!key.vars().contains(p.var())) return new Problem("UNKNOWN_VAR", p.var());
        lit.append(' ');
      }
    }
    Matcher l = LINK.matcher(lit);
    if (l.find()) return new Problem("LINK", l.group());
    return null;
  }

  private static String u(int cp) {
    return String.format("U+%04X", cp);
  }

  /** 一份草稿（某种语言的主题、正文） */
  public record Draft(String subject, String body) {}

  /**
   * 查中英两份。返回 字段（zh.subject、zh.body、en.subject、en.body）→ 问题；空表示能保存。
   * 缺必须的变量记在那种语言的正文上（detail 是第一个缺的变量名）。
   */
  public static Map<String, Problem> check(TemplateKey key, Draft zh, Draft en) {
    Map<String, Problem> out = new LinkedHashMap<>();
    for (String lang : List.of("zh", "en")) {
      Draft d = "zh".equals(lang) ? zh : en;
      if (d == null) d = new Draft(null, null);
      Problem ps = checkOne(key, d.subject(), true);
      Problem pb = checkOne(key, d.body(), false);
      if (ps != null) out.put(lang + ".subject", ps);
      if (pb != null) out.put(lang + ".body", pb);
      if (ps == null && pb == null) {
        Set<String> used = vars(d.subject());
        used.addAll(vars(d.body()));
        for (String r : key.required) {
          if (!used.contains(r)) {
            out.put(lang + ".body", new Problem("MISSING_VAR", r));
            break;
          }
        }
      }
    }
    return out;
  }

  /**
   * 渲染：只扫一遍，变量换成 value 给的值（先转义再截短）。库里的模板都是保存时查过的；万一有写法不对的（例如有人绕过接口直接插表），
   * 整段原样输出、不替换（不让发信失败，也不会把变量值当模板再展开）。
   */
  public static String render(String text, Function<String, String> value) {
    List<Piece> pieces;
    try {
      pieces = split(text);
    } catch (Syntax e) {
      return SafeText.visible(text);
    }
    StringBuilder b = new StringBuilder();
    for (Piece p : pieces) {
      if (p.var() == null) b.append(p.text());
      else {
        String v = value.apply(p.var());
        b.append(v == null ? "" : SafeText.clip(SafeText.visible(v), TemplateKey.VAR_MAX.getOrDefault(p.var(), TemplateKey.VAR_MAX_DEFAULT)));
      }
    }
    return b.toString();
  }
}
