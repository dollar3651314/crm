package app.crm.notify.api;

import app.crm.common.text.SafeText;
import java.text.Normalizer;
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
 *   <li>验证码类的信（STAFF_CODE、CUST_CODE）主题里不许放 {@code {code}}：主题会出现在锁屏和通知栏里。</li>
 * </ul>
 */
public final class TemplateText {
  private TemplateText() {}

  public static final int SUBJECT_MAX = 200;
  public static final int BODY_MAX = 4000;
  /**
   * 一种语言的主题、正文按"每个变量都是最长的值"渲染后最多几个字（PR #19 测试审查 🔴1）。一封信 = 中文 + 英文，所以发件箱的列要装得下两倍多：
   * 合起来（中英两段 + 分隔）放进 mail_outbox：V7 把 subject 放宽到 VARCHAR(2100)（中英各 1000 + " / "）、body 放宽到 MEDIUMTEXT（1600 万字节）。主题 1000 是为了"{reason}"（500 字）这种长变量放进主题也能存。
   */
  public static final int RENDERED_SUBJECT_MAX = 1000;
  public static final int RENDERED_BODY_MAX = 20000;
  public static final Pattern NAME = Pattern.compile("[a-z][A-Za-z]{0,31}");
  /** 验证码类的信：主题里不许出现 {@code {code}}（{@link #check} 报 CODE_IN_SUBJECT） */
  static final Set<TemplateKey> CODE_KEYS = Set.of(TemplateKey.STAFF_CODE, TemplateKey.CUST_CODE);
  /** 长得像花括号的字：全角、小写变体、装饰用 */
  static final String LOOKALIKE = "｛｝﹛﹜❴❵︷︸";
  /**
   * 常见文件扩展名：紧挨在像文件名的词后面时不算网址（{@code Node.js}、{@code renewal.log}、{@code certbot.timer}、{@code README.md}）。
   * 只在 {@link #fileName} 里放行，不从网址规则里删（PR #19 第 3 轮复审 🟡1：上一轮把它们从规则里拿掉，连 {@code reset.md} 一起放过了）。
   */
  static final List<String> FILE_EXTENSIONS = List.of("js", "ts", "md", "log", "timer", "service", "txt", "json", "yml", "yaml", "sh", "conf", "csv", "sql", "xml", "html", "jar", "env");
  /** 上面这些里本身也是真顶级域名的（摩尔多瓦 .md、圣赫勒拿 .sh）：只在全大写的文件名后面放行（{@code README.md}），{@code reset.md}、{@code crm-admin.sh} 照样算网址 */
  static final List<String> TLD_EXTENSIONS = List.of("md", "sh");

  /**
   * 网址（变量本身先挖掉再查）。链接本来就只该来自 {@code {link}} 变量；这条规则防手滑和防最粗的钓鱼改法，认得出的是：
   * <ul>
   *   <li>带协议的 {@code xx://}、{@code www.} 开头的；</li>
   *   <li>IPv4 地址 {@code 1.2.3.4}（PR #19 测试审查 🟡4：{@code 192.168.1.10/login} 是典型钓鱼写法）；</li>
   *   <li>"文字 + 点 + 2 个以上小写字母"一律算（第 2 轮产品审定的规则：{@code evil.me}、{@code verify.to}、{@code paypaz-support.help}；
   *       PR #19 第 3 轮复审 🟡1 恢复）；"全大写的词 + 点 + 2 个以上大写字母"也算（{@code EVIL.HELP}）；</li>
   *   <li>"任意文字（含中文、俄文等）+ 点 + 常见顶级域名"，顶级域名不分大小写（{@link #TLDS}：{@code evil.com}、{@code Evil.Zone}、{@code 例子.com}、
   *       {@code EVIL.GOV}）；和英文单词同形的顶级域名（{@link #WORD_TLDS}：app、live、dev……）在"大写开头的词 + 点 + 大写开头的词"
   *       （{@code Go.Live}，像两句话中间漏了空格）时不算；</li>
   *   <li>"文字 + 点 + 列出来的非英文顶级域名"（{@link #IDN_TLDS}：{@code пример.рф}、{@code 例子.中国}）。</li>
   * </ul>
   * 点只认英文句点和全角点 {@code ．｡}，不认中文句号 {@code 。}（产品决定，"请绑定 2FA。Google 验证器"是正常文字）。全角字母先按 NFKC 换成半角再查一遍
   * （{@code ｅｖｉｌ．ｃｏｍ}），变量按"挖掉"和"换成空格"各查一遍（{@code evil{code}.com}）。紧挨在文件名后面的常见扩展名放行（{@link #fileName}）。
   * 漏判（写在项目地图）：首字母大写写的冷门顶级域名（{@code Evil.Qwerty}）、中文句号当点（{@code evil。com}）、拆开写（{@code evil . com}）。
   * 误判（写在项目地图，产品接受）：漏了空格的英文句子 {@code ok.thanks}、{@code ID.me}；版本号 {@code 1.2.3.4} 当成 IP；{@code guide.Edu}。
   */
  static final Pattern LINK = Pattern.compile(linkRegex());

  /** 拼 {@link #LINK}：L 是"一段文字"（前面不能紧挨着字母数字，免得从词中间开始匹配），DOT 是认的点，END 是后面不能紧跟字母数字 */
  static String linkRegex() {
    String label = "(?<![\\p{L}\\p{N}-])[\\p{L}\\p{N}-]+";
    String dot = "[.．｡]";
    String end = "(?![\\p{L}\\p{N}-])";
    return "(?i:[a-z][a-z0-9+.-]*://|www" + dot + ")"
        + "|(?<![\\p{L}\\p{N}.．｡])\\d{1,3}(?:" + dot + "\\d{1,3}){3}" + end
        + "|" + label + dot + "[a-z]{2,}" + end
        + "|(?<![\\p{L}\\p{N}-])(?=[\\p{N}-]*\\p{Lu})[\\p{Lu}\\p{N}-]+" + dot + "[A-Z]{2,}" + end
        + "|" + label + dot + "(?i:" + alt(TLDS()) + ")" + end
        + "|(?![\\p{Lu}][\\p{Ll}]*" + dot + "[\\p{Lu}][\\p{Ll}]+" + end + ")" + label + dot + "(?i:" + alt(WORD_TLDS()) + ")" + end
        + "|(?![\\p{N}]+" + dot + ")" + label + dot + "(?:" + alt(IDN_TLDS()) + ")" + end;
  }

  /** 按长度从长到短排（正则的"或"先试前面的，长的放前面才不会被短的截住），去掉文件扩展名 */
  static String alt(List<String> tlds) {
    return tlds.stream().filter(t -> !FILE_EXTENSIONS.contains(t)).sorted((a, b) -> b.length() - a.length()).reduce((a, b) -> a + "|" + b).orElseThrow();
  }

  /** 常见顶级域名（不分大小写都算）：通用的、常被拿来钓鱼的、常见国家地区的。不放和英文常用词同形的（in、it、me、to、us、so、no、do……），也不放常见文件扩展名 */
  static List<String> TLDS() {
    return List.of("com", "net", "org", "info", "biz", "io", "co", "xyz", "top", "shop", "site", "online", "club", "click", "vip", "icu", "buzz", "cc", "ws", "tv",
        "zone", "lol", "tk", "ml", "ga", "cf", "gq", "gov", "edu", "mil", "mobi", "loan", "win", "bid", "cyou", "rest",
        "cn", "hk", "tw", "mo", "jp", "kr", "sg", "uk", "de", "fr", "ru", "ly", "gg", "vn", "th", "ph", "au", "ca", "br", "mx", "eu", "ae", "cy", "mt", "ch", "nl",
        "es", "pl", "ua", "kz", "su", "pw", "cx", "nu", "ir", "tr", "ro", "se", "dk", "fi", "pt", "gr", "cz", "hu", "nz", "za", "ar", "cl", "pe");
  }

  /** 和英文单词同形的顶级域名：一般也算网址，只有"Go.Live"这种两个大写开头的词中间一个点时不算 */
  static List<String> WORD_TLDS() {
    return List.of("app", "dev", "pro", "link", "live", "store", "tech", "fun", "ai", "page", "cloud", "one", "best", "today", "news", "space", "website", "art", "work");
  }

  /** 非英文的顶级域名（{@code 例子.中国}、{@code пример.рф}）：只认列出来的，不认"点 + 任意中文"（"1.请先登录"是正常的编号） */
  static List<String> IDN_TLDS() {
    return List.of("中国", "中國", "公司", "网络", "網絡", "在线", "网站", "网址", "商城", "集团", "香港", "台湾", "台灣", "新加坡", "рф", "бел", "укр", "срб", "орг", "ком", "сайт", "онлайн", "рус");
  }

  private static final Pattern MARK = Pattern.compile("\\p{M}");

  /** 一处问题：code 是 EMPTY / TOO_LONG / BAD_CHAR / VAR_SYNTAX / UNKNOWN_VAR / MISSING_VAR / LINK / TOO_LONG_RENDERED / CODE_IN_SUBJECT（验证码类的信主题里有 {code}）；detail 是变量名、字符（U+XXXX）或上限 */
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

  /** 查一段（主题或正文），不算固定结尾；没问题返回 null */
  static Problem checkOne(TemplateKey key, String s, boolean subject) {
    return checkOne(key, s, subject, null);
  }

  /** 固定结尾前面的分隔（空一行） */
  static final String TAIL_SEP = "\n\n";

  /** 正文加上固定结尾（{@link TemplateKey#fixedTail}）；发信、预览都走这里。没有固定结尾的原样返回 */
  public static String withTail(TemplateKey key, String renderedBody, String lang) {
    String t = key.fixedTail(lang);
    return t == null ? renderedBody : renderedBody + TAIL_SEP + t;
  }

  /** 查一段（主题或正文）；lang 不是 null 时正文的渲染长度算上固定结尾；没问题返回 null */
  static Problem checkOne(TemplateKey key, String s, boolean subject, String lang) {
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
    StringBuilder spaced = new StringBuilder();
    StringBuilder joined = new StringBuilder();
    long worst = 0;
    for (Piece p : pieces) {
      if (p.var() == null) {
        spaced.append(p.text());
        joined.append(p.text());
        worst += p.text().codePointCount(0, p.text().length());
      } else {
        if (!key.vars().contains(p.var())) return new Problem("UNKNOWN_VAR", p.var());
        spaced.append(' ');
        worst += worstValue(p.var());
      }
    }
    String tail = subject || lang == null ? null : key.fixedTail(lang);
    if (tail != null) worst += TAIL_SEP.length() + tail.codePointCount(0, tail.length());
    String link = link(spaced.toString(), joined.toString());
    if (link != null) return new Problem("LINK", link);
    // 变量都按最长的值算（TemplateKey.VAR_MAX，截短后还多一个"…"），渲染后不能超过 RENDERED_*_MAX（PR #19 测试审查 🔴1：
    // 同一个变量写几百次，发信时撑爆发件箱的列，整笔业务 500）
    int rmax = subject ? RENDERED_SUBJECT_MAX : RENDERED_BODY_MAX;
    if (worst > rmax) return new Problem("TOO_LONG_RENDERED", String.valueOf(rmax));
    return null;
  }

  /** 一个变量渲染后最多几个字：截短上限 + 截短时加的"…" */
  static int worstValue(String var) {
    return TemplateKey.VAR_MAX.getOrDefault(var, TemplateKey.VAR_MAX_DEFAULT) + 1;
  }

  /** 找网址：变量换成空格、变量直接挖掉各查一遍，每种再把全角字母按 NFKC 换成半角查一遍；找到返回原文里的那一段（NFKC 的返回换过的），没有返回 null */
  static String link(String spaced, String joined) {
    for (String t : List.of(spaced, joined)) {
      for (String u : List.of(t, Normalizer.normalize(t, Normalizer.Form.NFKC))) {
        Matcher l = LINK.matcher(u);
        while (l.find()) {
          if (!fileName(l.group())) return l.group();
        }
      }
    }
    return null;
  }

  /** 找到的一段是不是"文件名.扩展名"：扩展名在 {@link #FILE_EXTENSIONS} 里；是真顶级域名的（{@link #TLD_EXTENSIONS}）还要前面是全大写的词（README） */
  static boolean fileName(String hit) {
    int i = Math.max(hit.lastIndexOf('.'), Math.max(hit.lastIndexOf('．'), hit.lastIndexOf('｡')));
    if (i <= 0 || i == hit.length() - 1) return false;
    String name = hit.substring(0, i);
    String ext = hit.substring(i + 1).toLowerCase(java.util.Locale.ROOT);
    if (!FILE_EXTENSIONS.contains(ext) || name.indexOf('.') >= 0 || name.indexOf('．') >= 0 || name.indexOf('｡') >= 0) return false;
    return !TLD_EXTENSIONS.contains(ext) || name.matches("[A-Z][A-Z0-9_-]+");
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
      Problem ps = checkOne(key, d.subject(), true, lang);
      // 验证码类的信，主题里不许放 {code}（PR #23 联合审查 🟢）：主题会显示在锁屏、通知栏、邮件列表里，别人瞄一眼就拿到验证码
      if (ps == null && CODE_KEYS.contains(key) && vars(d.subject()).contains("code")) ps = new Problem("CODE_IN_SUBJECT", "code");
      Problem pb = checkOne(key, d.body(), false, lang);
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
