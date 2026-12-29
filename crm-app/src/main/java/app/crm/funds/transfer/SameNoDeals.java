package app.crm.funds.transfer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * 按 {@code CRM#单号} 去 MT5 找到的余额类成交怎么判（crm-fund-dup-detect#1，技术方案 4.2 第 4 条"找到两条同备注 → 高级提醒、转人工"）。
 *
 * <p>以前三处（钱包 ↔ MT5 的"不明再查"、互转子单的"不明再查"、恢复后待发的发前查）和日对账解冻前的实时查，都是找到第一笔金额对上的就 break、记完成，
 * 第二笔看不见——MT5 真执行了两次（重启、闪断时网关或 JDK 重发）就会只认一笔、多出来的钱没人知道。现在<b>数全部</b>：
 * <ul>
 *   <li>余额类成交 0 笔 → {@link Kind#NONE}；</li>
 *   <li>1 笔、金额对上 → {@link Kind#MATCH}；1 笔、金额对不上 → {@link Kind#MISMATCH}；</li>
 *   <li>2 笔及以上（不管金额对不对得上）→ {@link Kind#DUPLICATE}：不记完成、转人工、高级提醒（调用方做）。</li>
 * </ul>
 * "余额类"= 回包里 action 为空或等于 2（网关 {@code DealFinder} 已按备注完全相等挑过）。
 */
record SameNoDeals(Kind kind, List<Map<String, Object>> balance, Map<String, Object> match) {
  enum Kind { NONE, MATCH, MISMATCH, DUPLICATE }

  /** 转人工时写进资金单原因的开头；已经是这个开头的待人工单不再重复发提醒 */
  static final String DUP_REASON = "MT5 同单号多笔";

  static SameNoDeals of(List<Map<String, Object>> deals, Predicate<Map<String, Object>> matches) {
    List<Map<String, Object>> balance = new ArrayList<>();
    for (Map<String, Object> d : deals) {
      Object action = value(d, "action");
      if (action != null && !"2".equals(String.valueOf(action))) continue;
      balance.add(d);
    }
    if (balance.isEmpty()) return new SameNoDeals(Kind.NONE, List.of(), null);
    if (balance.size() > 1) return new SameNoDeals(Kind.DUPLICATE, List.copyOf(balance), null);
    Map<String, Object> only = balance.get(0);
    return matches.test(only) ? new SameNoDeals(Kind.MATCH, List.of(only), only) : new SameNoDeals(Kind.MISMATCH, List.of(only), null);
  }

  /** 唯一那笔的 MT5 金额（MISMATCH 时写提醒用） */
  Object onlyAmount() {
    return balance.size() == 1 ? value(balance.get(0), "profit") : null;
  }

  /** "deal 号 金额" 用顿号连起来，例如 "1001 30.00、1002 30.00" */
  String describe() {
    return balance.stream().map(d -> value(d, "ticket") + " " + value(d, "profit")).collect(Collectors.joining("、"));
  }

  /** 转人工的原因，例如 "MT5 同单号多笔（2 笔：1001 30.00、1002 30.00）" */
  String reason() {
    String r = DUP_REASON + "（" + balance.size() + " 笔：" + describe() + "）";
    return r.length() > 480 ? r.substring(0, 480) + "…" : r;
  }

  static Object value(Map<String, Object> m, String key) {
    if (m.containsKey(key)) return m.get(key);
    for (Map.Entry<String, Object> e : m.entrySet()) if (e.getKey().equalsIgnoreCase(key)) return e.getValue();
    return null;
  }
}
