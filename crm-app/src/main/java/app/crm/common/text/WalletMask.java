package app.crm.common.text;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 员工手写的文字（人工处理原因、调账原因、风控原因、审计原因、审批摘要……）里正常抄写的钱包地址只留前 6 后 4（35 LB-11）。全站只用这一个打码函数
 * （crm-scope-fix#2，#279 审查 🟡2、🟡4；crm-scope-fix#3 按 #283 审查 🟡3 收紧，不再误打对账用的数字、英文句子、交易哈希）。
 *
 * <p>认法：
 * <ol>
 *   <li>先按 NFKC 把全角折成半角（{@code Ｔ}、{@code ０ｘ}、全角空格），去掉零宽、方向控制这类看不见的字；
 *   <li>按"字母数字连成的一段"切词（汉字、标点都是边界），一个词整段是地址才算（贴着字母数字写的也认：词里前后不挨十六进制的 40～44 位十六进制段，见 {@link #GLUED_EVM}；
 *       词里从某个 T 起的 34 位 base58、像随机串的，见 {@link #gluedTron}）——EVM：可有可无的 {@code 0x / 0X} + <b>正好</b> 40 位十六进制；
 *       TRON：{@code T} + <b>正好</b> 33 位 base58。64 位的交易哈希不是地址，不打（公开的链上数据，对账要用）；
 *   <li>地址被空格拆成几段时（"0x5290 8400 …"）：相邻几段只隔着空白，第一段、最后一段至少 2 位（"0x"、"TQ"、TRON 按 4 位一组剩下的 2 位），中间每段至少 4 位，
 *       并起来整体符合上面的格式才算（crm-scope-fix#3#2，#285 审查 🟡1）；
 *       而且 EVM 不带 0x 时要有 a～f 字母、TRON 要有数字和 T 以外的大写字母——空格隔开的金额、单号、英文句子不会被并成"地址"。
 * </ol>
 * 找到的地址在原文里从第一个字到最后一个字整段换成"前 6 + … + 后 4"（按折好的写法），夹在中间的空格一起换掉。
 *
 * <p>不管的（#283 审查 🟡1，主会话定档位 C，记遗留）：有意改写的地址——用 - _ . , 拆段、汉字隔开、西里尔 / 希腊形近字、小写 t 开头。
 * 还有：没有数字、又被空格拆成两段以上的 TRON 不打码（"像随机串"要有数字，真地址没有数字的约 0.4%，还得同时被拆开；#285 复审，主会话 12-31 定【C 不改】）。
 * 贴着字母写的 64 位哈希（"TxHash…"）不会被当成 TRON 打掉前半截（{@link #inHexRun}）。
 * 主流程只要求正常抄写的地址一定打码。
 */
public final class WalletMask {
  private WalletMask() {}

  static final Pattern EVM = Pattern.compile("(?:0[xX])?[0-9a-fA-F]{40}");
  static final Pattern TRON = Pattern.compile("T[1-9A-HJ-NP-Za-km-z]{33}");
  /**
   * 词里夹着的十六进制段：前后都不是十六进制字符，40～44 位（前面贴着的英文字母可能恰好是 a～f，最多多认 4 位）。
   * 64 位交易哈希够不上；整个词正好是哈希的也不会被这里认成地址。
   */
  static final Pattern GLUED_EVM = Pattern.compile("(?<![0-9a-fA-F])(?:0[xX])?[0-9a-fA-F]{40,44}(?![0-9a-fA-F])");
  /** 并段时中间每段最少几位 */
  static final int MIN_PIECE = 4;
  /** 并段时第一段、最后一段最少几位 */
  static final int MIN_EDGE = 2;
  /** TRON 地址的长度（T + 33 位） */
  static final int TRON_LEN = 34;
  /** 最长的地址（0x + 40 位） */
  static final int MAX_LEN = 42;

  /** 折好的一个字：c 是 ASCII 字母数字，' ' 是空白，'\0' 是别的（边界）；from / to 是原文里的位置 */
  private record Ch(char c, int from, int to) {}

  /** 一个词（连着的字母数字）：骨架里 [start, end) */
  private record Word(int start, int end) {
    int len() {
      return end - start;
    }
  }

  public static String mask(String text) {
    if (text == null || text.isEmpty()) return text;
    List<Ch> sk = skeleton(text);
    List<Word> words = new ArrayList<>();
    for (int i = 0; i < sk.size();) {
      if (!alnum(sk.get(i).c())) {
        i++;
        continue;
      }
      int j = i;
      while (j < sk.size() && alnum(sk.get(j).c())) j++;
      words.add(new Word(i, j));
      i = j;
    }
    StringBuilder out = new StringBuilder();
    int copied = 0;
    for (int w = 0; w < words.size();) {
      int hit = -1;
      String hitText = null;
      StringBuilder joined = new StringBuilder();
      for (int e = w; e < words.size(); e++) {
        if (e > w && !onlySpaces(sk, words.get(e - 1).end(), words.get(e).start())) break;
        joined.append(word(sk, words.get(e)));
        if (joined.length() > MAX_LEN) break;
        boolean split = e > w;
        // 拆开写的：第一段至少 2 位（"0x"、"TQ"），中间每段至少 4 位；最后一段可以短（34 位 TRON 按 4 位一组，最后剩 2 位），
        // 短的那段只能当最后一段，并完这段就不再往后并
        if (split && (words.get(w).len() < MIN_EDGE || words.get(e).len() < MIN_EDGE)) break;
        if (address(joined.toString(), split)) {
          hit = e;
          hitText = joined.toString();
        }
        if (split && words.get(e).len() < MIN_PIECE) break;
      }
      if (hit >= 0) {
        int from = sk.get(words.get(w).start()).from();
        int to = sk.get(words.get(hit).end() - 1).to();
        out.append(text, copied, from).append(cut(hitText));
        copied = to;
        w = hit + 1;
        continue;
      }
      // 贴着英文字母的（"addr<40 位>ok"）：词里面找十六进制段，前后不是十六进制
      Word one = words.get(w);
      String ws = word(sk, one);
      // 贴着字母数字的 TRON（"addrT…"、"T…ok"、"1T…"）：base58 没有分隔符可借，从词里每个 T 起取 34 位，
      // 整段是 base58、像随机串（有数字、有 T 以外的大写）才算；从左往右取第一个
      int t = gluedTron(ws);
      if (t >= 0) {
        int from = sk.get(one.start() + t).from();
        int to = sk.get(one.start() + t + TRON_LEN - 1).to();
        out.append(text, copied, from).append(cut(ws.substring(t, t + TRON_LEN)));
        copied = to;
        w++;
        continue;
      }
      Matcher m = GLUED_EVM.matcher(ws);
      while (m.find()) {
        // 整个词就是这一段的不归这里管（整词已按"正好 40 位"判过）；纯数字的是单号金额，不是地址
        if (m.end() - m.start() == ws.length() || !hexLetter(m.group())) continue;
        int from = sk.get(one.start() + m.start()).from();
        int to = sk.get(one.start() + m.end() - 1).to();
        out.append(text, copied, from).append(cut(m.group()));
        copied = to;
      }
      w++;
    }
    if (copied == 0) return text;
    return out.append(text, copied, text.length()).toString();
  }

  /**
   * 词里第一个贴着别的字的 TRON 地址的起点；没有为 -1。整个词正好是地址的已按整词判过，这里只管词比地址长的。
   * 候选后面紧跟着十六进制、和候选末尾的十六进制连成 40 位以上的，是贴着字母写的哈希（"TxHash" + 64 位哈希，哈希前 28 位碰巧没有 0 时
   * "TxHash…" 正好是 34 位 base58），不认（crm-a-batch#3，#285 复审 🟡1）
   */
  static int gluedTron(String ws) {
    if (ws.length() <= TRON_LEN) return -1;
    for (int i = ws.indexOf('T'); i >= 0 && i + TRON_LEN <= ws.length(); i = ws.indexOf('T', i + 1)) {
      String c = ws.substring(i, i + TRON_LEN);
      if (TRON.matcher(c).matches() && address(c, true) && !inHexRun(ws, i + TRON_LEN)) return i;
    }
    return -1;
  }

  /** 位置 end 前后连着的十六进制（end 之后至少 1 位）加起来有没有 40 位：候选其实是一段长十六进制（哈希）的前半截 */
  static boolean inHexRun(String ws, int end) {
    int after = 0;
    while (end + after < ws.length() && hex(ws.charAt(end + after))) after++;
    if (after == 0) return false;
    int before = 0;
    while (end - before - 1 >= 0 && hex(ws.charAt(end - before - 1))) before++;
    return before + after >= 40;
  }

  private static boolean hex(char ch) {
    return (ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f') || (ch >= 'A' && ch <= 'F');
  }

  /** 有 a～f 字母或 0x 前缀（十六进制地址几乎不会全是数字） */
  private static boolean hexLetter(String s) {
    return s.chars().anyMatch(ch -> ch == 'x' || ch == 'X' || (ch >= 'a' && ch <= 'f') || (ch >= 'A' && ch <= 'F'));
  }

  private static String cut(String s) {
    return s.substring(0, 6) + "…" + s.substring(s.length() - 4);
  }

  /** 整段是不是地址；split = 由几段空格隔开的并起来的，要多核一道"像随机串" */
  static boolean address(String s, boolean split) {
    if (EVM.matcher(s).matches()) {
      boolean prefixed = s.length() == MAX_LEN;
      return !split || prefixed || hexLetter(s);
    }
    if (TRON.matcher(s).matches()) {
      return !split || (s.chars().anyMatch(Character::isDigit) && s.substring(1).chars().anyMatch(Character::isUpperCase));
    }
    return false;
  }

  private static boolean alnum(char c) {
    return c != '\0' && c != ' ';
  }

  private static boolean onlySpaces(List<Ch> sk, int from, int to) {
    if (from >= to) return false;
    for (int i = from; i < to; i++) if (sk.get(i).c() != ' ') return false;
    return true;
  }

  private static String word(List<Ch> sk, Word w) {
    StringBuilder b = new StringBuilder(w.len());
    for (int i = w.start(); i < w.end(); i++) b.append(sk.get(i).c());
    return b.toString();
  }

  private static List<Ch> skeleton(String text) {
    List<Ch> out = new ArrayList<>(text.length());
    for (int i = 0; i < text.length();) {
      int cp = text.codePointAt(i);
      int next = i + Character.charCount(cp);
      int type = Character.getType(cp);
      if (type != Character.FORMAT) {
        char c;
        if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
          c = ' ';
        } else {
          String f = Normalizer.normalize(new String(Character.toChars(cp)), Normalizer.Form.NFKC);
          char a = f.length() == 1 ? f.charAt(0) : '\0';
          c = a < 128 && Character.isLetterOrDigit(a) ? a : '\0';
        }
        out.add(new Ch(c, i, next));
      }
      i = next;
    }
    return out;
  }
}
