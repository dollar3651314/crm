package app.crm.common.web;

import app.crm.common.error.BizException;

/**
 * 列表的关键字搜索：去首尾空白，最多 {@link #MAX} 个字；拼成 LIKE '%…%'，关键字里的 % _ ! 按字面意思找。
 * 转义符用 {@code !}，SQL 里写 {@code LIKE ?} + {@link #ESCAPE}（不靠 MySQL 默认的反斜杠：sql_mode 有 NO_BACKSLASH_ESCAPES 时反斜杠不是转义符）。
 */
public final class Like {
  public static final int MAX = 50;
  /** 跟在 LIKE ? 后面 */
  public static final String ESCAPE = " ESCAPE '!'";

  private Like() {}

  /** 空 → null（不筛）；短于 minLen 或长于 MAX → 400 BAD_KEYWORD */
  public static String contains(String q, int minLen) {
    if (q == null || q.isBlank()) return null;
    String s = q.strip();
    int n = s.codePointCount(0, s.length());
    if (n < minLen) throw new BizException(400, "BAD_KEYWORD", "关键字至少 " + minLen + " 个字", java.util.Map.<String, Object>of("min", minLen));
    if (n > MAX) throw new BizException(400, "BAD_KEYWORD", "关键字最多 " + MAX + " 个字", java.util.Map.<String, Object>of("max", MAX));
    return "%" + escape(s) + "%";
  }

  /**
   * 只转义（% _ ! 按字面意思找），不加通配、不查长度：给"前缀匹配"这类自己拼 % 的地方用（crm-accept-fix#1 🟢1：客户列表按姓名前缀搜、
   * MT 账号关键字、IB 列表、对账差异关联号以前没转义，或用的是反斜杠）。SQL 照样写 {@code LIKE ?} + {@link #ESCAPE}
   */
  public static String escape(String s) {
    return s.replace("!", "!!").replace("%", "!%").replace("_", "!_");
  }
}
