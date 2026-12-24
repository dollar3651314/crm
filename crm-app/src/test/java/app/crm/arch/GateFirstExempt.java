package app.crm.arch;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 规则 19（{@link LockOrder#R_GATE_FIRST}）的豁免登记：键 = "规则19 | 入口 入口方法 → 加锁读 / 改行 方法（表）"，值 = 为什么这条路径不能先拿闸门行（不能空）。
 * 上线时（crm-gap-insert-legacy#3）生产代码全部拿了闸门，<b>名单是空的</b>；要加一条先报主会话（拿不准的一律先改代码拿闸门）。
 * 不在名单里的命中报红；名单里已经不再命中的也报红（修掉一处要同时删登记）。
 */
final class GateFirstExempt {
  private GateFirstExempt() {}

  static final Map<String, String> ENTRIES = Map.of();

  private static final Pattern KEY = Pattern.compile("（键：(规则19 \\| [^）]*）)）$");

  /** 一条规则 19 报错里的键 */
  static String key(String message) {
    Matcher m = KEY.matcher(message);
    if (!m.find()) throw new IllegalArgumentException("规则 19 报错里没有键：" + message);
    return m.group(1);
  }

  /** 对照豁免登记：没登记的命中、已经不再命中的登记、没写原因的登记，各报一条（空 = 没问题） */
  static List<String> problems(List<String> gateFirst, Map<String, String> entries) {
    List<String> out = new ArrayList<>();
    Set<String> hit = new TreeSet<>();
    for (String m : gateFirst) {
      String k = key(m);
      hit.add(k);
      if (!entries.containsKey(k)) out.add("规则 19 命中（按报错里的改法先拿闸门行；确实不能排队的先报主会话再登记 GateFirstExempt）：" + m);
    }
    for (Map.Entry<String, String> e : new java.util.TreeMap<>(entries).entrySet()) {
      if (!hit.contains(e.getKey())) out.add("规则 19 豁免登记里的「" + e.getKey() + "」已经不再命中：从 GateFirstExempt 删掉这一条");
      if (e.getValue() == null || e.getValue().isBlank()) out.add("规则 19 豁免登记里的「" + e.getKey() + "」没写原因");
    }
    return out;
  }
}
