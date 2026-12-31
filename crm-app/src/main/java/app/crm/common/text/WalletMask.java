package app.crm.common.text;

import java.text.Normalizer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 员工手写的文字（人工处理原因、调账原因、风控原因、审计原因……）里像钱包地址的串只留前 6 后 4（35 LB-11）。全站只用这一个打码函数
 * （crm-scope-fix#2，#279 审查 🟡2、🟡4；原来在 {@code funds.transfer.CustomerTransfersService.maskWallets}）。
 *
 * <p>认法（拿不准就打码，宁可多打）：
 * <ul>
 *   <li>先按 NFKC 把全角字母数字折成半角（{@code Ｔ}、{@code ０Ｘ}），再跳过空白、零宽这类看不见的字，在"折好的骨架"上找；
 *   <li>EVM：可有可无的 {@code 0x}（大小写都算）+ 连着 40 位以上的十六进制，前后不要求边界（夹在别的字母数字中间也算），整段一起打码；
 *   <li>TRON：{@code T} + 33 位 base58。
 * </ul>
 * 找到的段在原文里从第一个字到最后一个字整段换成"骨架的前 6 + … + 后 4"，夹在里面的空格一起换掉。
 */
public final class WalletMask {
  private WalletMask() {}

  static final Pattern WALLET = Pattern.compile("(?:0[xX])?[0-9a-fA-F]{40,}|T[1-9A-HJ-NP-Za-km-z]{33}");

  /** 骨架里跳过的字：空白、各种空格、格式字符（零宽、方向控制） */
  private static boolean invisible(int cp) {
    return Character.isWhitespace(cp) || Character.isSpaceChar(cp) || Character.getType(cp) == Character.FORMAT;
  }

  public static String mask(String text) {
    if (text == null || text.isEmpty()) return text;
    StringBuilder skel = new StringBuilder();
    // pos[i]：骨架第 i 个字在原文里的起点；end[i]：终点（不含）
    int[] pos = new int[text.length()];
    int[] end = new int[text.length()];
    int n = 0;
    for (int i = 0; i < text.length();) {
      int cp = text.codePointAt(i);
      int next = i + Character.charCount(cp);
      if (!invisible(cp)) {
        String folded = Normalizer.normalize(new String(Character.toChars(cp)), Normalizer.Form.NFKC);
        // 折完不是一个 ASCII 字母数字的（汉字、标点、折成多字的）原样占一格，不会被当成地址的一部分
        char c = folded.length() == 1 && folded.charAt(0) < 128 && Character.isLetterOrDigit(folded.charAt(0)) ? folded.charAt(0) : '\u0000';
        if (c == '\u0000' && cp < 128) c = (char) cp;
        skel.append(c);
        pos[n] = i;
        end[n] = next;
        n++;
      }
      i = next;
    }
    Matcher m = WALLET.matcher(skel);
    StringBuilder out = new StringBuilder();
    int copied = 0;
    while (m.find()) {
      String g = m.group();
      out.append(text, copied, pos[m.start()]);
      out.append(g, 0, 6).append('…').append(g, g.length() - 4, g.length());
      copied = end[m.end() - 1];
    }
    if (copied == 0) return text;
    out.append(text, copied, text.length());
    return out.toString();
  }
}
