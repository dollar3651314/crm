package app.crm.mt5sim;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 品种和组的配置（技术方案 12.3 第 2 类）。启动时按 application.yml 的组、合约大小建好，测试可以通过 /sim/ 增删改：
 * 增删品种、改合约大小 / 点值、组覆盖点差、组配代理佣金。后台改杠杆、改组走 {@link Mt5Sim#userUpdate}。
 * 字段名照 MT5 的习惯大写开头；其中 SpreadDiff、CommAgent 这类组内品种设置的名字是【推断】（技术方案 4.4 第 17 项，等官方文档）。
 * 不自己加锁：只在 {@link Mt5Sim} 的锁里被调用。
 */
final class Catalog {

  static final class Symbol {
    String name;
    String path;
    double contractSize;
    double tickValue;
    double point;
    int digits;
    String currencyProfit = "USD";

    Map<String, Object> toJson() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("Symbol", name);
      m.put("Path", path);
      m.put("ContractSize", contractSize);
      m.put("TickValue", tickValue);
      m.put("Point", point);
      m.put("Digits", digits);
      m.put("CurrencyProfit", currencyProfit);
      return m;
    }
  }

  /** 组里某个品种的设置（覆盖点差、代理佣金）。 */
  static final class GroupSymbol {
    int spreadDiff;
    double commAgent;

    Map<String, Object> toJson(String group, String symbol) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("Group", group);
      m.put("Symbol", symbol);
      m.put("SpreadDiff", spreadDiff);
      m.put("CommAgent", commAgent);
      return m;
    }
  }

  static final class Group {
    String name;
    String currency = "USD";
    // 不能是 final：落盘恢复（SimStore，按字段反序列化）要整个换掉
    Map<String, GroupSymbol> symbols = new LinkedHashMap<>();

    Map<String, Object> toJson() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("Group", name);
      m.put("Currency", currency);
      List<Map<String, Object>> list = new ArrayList<>();
      symbols.forEach((s, gs) -> list.add(gs.toJson(name, s)));
      m.put("Symbols", list);
      return m;
    }
  }

  private final SimProperties props;
  final Map<String, Symbol> symbols = new LinkedHashMap<>();
  final Map<String, Group> groups = new LinkedHashMap<>();

  Catalog(SimProperties props) {
    this.props = props;
    reset();
  }

  void reset() {
    symbols.clear();
    groups.clear();
    props.contractSizes().forEach((name, size) -> putSymbol(name, null, size, null, null, null));
    for (String g : props.groups()) addGroup(g, null);
  }

  Symbol putSymbol(String name, String path, Double contractSize, Double tickValue, Integer digits, String currencyProfit) {
    if (name == null || name.isBlank()) throw new Mt5Error(Mt5Error.PARAMS, "symbol 必填");
    Symbol s = symbols.get(name);
    boolean isNew = s == null;
    if (isNew) {
      s = new Symbol();
      s.name = name;
      s.path = (name.startsWith("XA") ? "Metals\\" : "Forex\\") + name;
      s.digits = name.startsWith("XA") ? 2 : 5;
      symbols.put(name, s);
    }
    if (path != null) s.path = path;
    if (contractSize != null) {
      if (!(contractSize > 0) || !Double.isFinite(contractSize)) throw new Mt5Error(Mt5Error.PARAMS, "contractSize 要大于 0");
      s.contractSize = contractSize;
    } else if (isNew) {
      throw new Mt5Error(Mt5Error.PARAMS, "新品种要写 contractSize");
    }
    if (digits != null) s.digits = digits;
    s.point = Math.pow(10, -s.digits);
    s.tickValue = tickValue != null ? tickValue : s.contractSize * s.point;
    if (currencyProfit != null) s.currencyProfit = currencyProfit;
    return s;
  }

  void removeSymbol(String name) {
    if (symbols.remove(name) == null) throw new Mt5Error(Mt5Error.NOT_FOUND, "品种不存在：" + name);
    for (Group g : groups.values()) g.symbols.remove(name);
  }

  Group addGroup(String name, String currency) {
    if (name == null || name.isBlank()) throw new Mt5Error(Mt5Error.PARAMS, "group 必填");
    Group g = groups.computeIfAbsent(name, n -> {
      Group x = new Group();
      x.name = n;
      return x;
    });
    if (currency != null) g.currency = currency;
    return g;
  }

  void removeGroup(String name) {
    if (groups.remove(name) == null) throw new Mt5Error(Mt5Error.NOT_FOUND, "组不存在：" + name);
  }

  GroupSymbol groupSymbol(String group, String symbol, boolean create) {
    Group g = group(group);
    symbol(symbol);
    GroupSymbol gs = g.symbols.get(symbol);
    if (gs == null && create) {
      gs = new GroupSymbol();
      g.symbols.put(symbol, gs);
    }
    return gs;
  }

  Group group(String name) {
    Group g = name == null ? null : groups.get(name);
    if (g == null) throw new Mt5Error(Mt5Error.NOT_FOUND, "组不存在：" + name);
    return g;
  }

  Symbol symbol(String name) {
    Symbol s = name == null ? null : symbols.get(name);
    if (s == null) throw new Mt5Error(Mt5Error.PARAMS, "品种不存在：" + name);
    return s;
  }

  /**
   * MT5 组掩码：逗号分隔，{@code *} 匹配任意字符，{@code !} 开头表示排除（例如 {@code real*,!real\test}）。
   * 匹配规则【推断】：排除优先，大小写不敏感。
   */
  static boolean maskMatches(String mask, String group) {
    if (mask == null || mask.isBlank()) return true;
    boolean in = false;
    for (String raw : mask.split(",")) {
      String p = raw.trim();
      if (p.isEmpty()) continue;
      boolean exclude = p.startsWith("!");
      if (exclude) p = p.substring(1);
      if (glob(p, group)) {
        if (exclude) return false;
        in = true;
      }
    }
    return in;
  }

  private static boolean glob(String pattern, String text) {
    StringBuilder re = new StringBuilder();
    for (char c : pattern.toLowerCase().toCharArray()) {
      if (c == '*') re.append(".*");
      else re.append(java.util.regex.Pattern.quote(String.valueOf(c)));
    }
    return text.toLowerCase().matches(re.toString());
  }
}
