package app.crm.rebate.internal;

import app.crm.common.error.BizException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 格子、上限、链路额度的内存形状和 JSON（版本行 content_json）。不碰库、不取时间。
 * 格子 = 用户组 × 产品组，或 用户组 × 单个产品（R-09-01）；产品组、单个产品二选一，另一个是空串（3.11 产品 🟡9）。
 */
public final class Cells {
  private Cells() {}

  static final JsonMapper JSON = JsonMapper.builder().build();
  /** 上限、额度最大值（DECIMAL(18,2) 放得下，页面输入也不会更大） */
  static final BigDecimal MAX = new BigDecimal("100000.00");

  /** 一个格子 */
  public record Cell(String group, String symbolGroup, String symbol) {
    public Cell {
      group = group == null ? "" : group.strip();
      symbolGroup = symbolGroup == null ? "" : symbolGroup.strip();
      symbol = symbol == null ? "" : symbol.strip();
    }

    /** 页面、JSON 里的键：用户组|产品组|产品 */
    public String key() {
      return group + "|" + symbolGroup + "|" + symbol;
    }

    /** 显示名：real\std × Forex\Major / real\std × XAUUSD */
    public String label() {
      return group + " × " + (symbol.isEmpty() ? symbolGroup : symbol);
    }
  }

  /** 一格的上限 */
  public record Cap(Cell cell, BigDecimal cap) {}

  /** 一格里一个人的每手额度 */
  public record Rate(Cell cell, long ib, BigDecimal rate) {}

  /** 链路额度内容：成员（顶级 → 链底）和每格每人额度（一格整行没有 = 没填） */
  public record Quota(List<Long> members, List<Rate> rates) {
    /** 格子 → (IB → 额度) */
    public Map<Cell, Map<Long, BigDecimal>> byCell() {
      Map<Cell, Map<Long, BigDecimal>> out = new LinkedHashMap<>();
      for (Rate r : rates) out.computeIfAbsent(r.cell(), k -> new LinkedHashMap<>()).put(r.ib(), r.rate());
      return out;
    }

    /** 每格合计 */
    public Map<Cell, BigDecimal> sums() {
      Map<Cell, BigDecimal> out = new LinkedHashMap<>();
      for (Rate r : rates) out.merge(r.cell(), r.rate(), BigDecimal::add);
      return out;
    }
  }

  // ------------------------------------------------------------------ 校验

  static BigDecimal money(BigDecimal v, String what) {
    if (v == null) throw new BizException(400, "AMOUNT_REQUIRED", what + "必填");
    if (v.signum() < 0) throw new BizException(400, "AMOUNT_INVALID", what + "不能是负数");
    if (v.stripTrailingZeros().scale() > 2) throw new BizException(400, "AMOUNT_INVALID", what + "最多两位小数");
    if (v.compareTo(MAX) > 0) throw new BizException(400, "AMOUNT_INVALID", what + "太大");
    return v.setScale(2, RoundingMode.UNNECESSARY);
  }

  /** 方案的格子：至少一格；每格产品组 / 产品二选一；同一格不能重复 */
  static List<Cap> caps(Collection<Cap> in) {
    if (in == null || in.isEmpty()) throw new BizException(400, "CELLS_REQUIRED", "至少填一个格子的上限");
    Map<Cell, Cap> out = new LinkedHashMap<>();
    for (Cap c : in) {
      if (c == null || c.cell() == null) throw new BizException(400, "CELL_INVALID", "格子不完整");
      Cell cell = new Cell(c.cell().group(), c.cell().symbolGroup(), c.cell().symbol());
      if (cell.group().isEmpty()) throw new BizException(400, "CELL_INVALID", "格子要选用户组");
      if (cell.symbolGroup().isEmpty() == cell.symbol().isEmpty()) throw new BizException(400, "CELL_INVALID", "格子要选产品组或单个产品（二选一）");
      if (cell.group().length() > 64 || cell.symbolGroup().length() > 128 || cell.symbol().length() > 32) {
        throw new BizException(400, "CELL_INVALID", "格子名太长");
      }
      if (out.put(cell, new Cap(cell, money(c.cap(), cell.label() + " 的上限"))) != null) {
        throw new BizException(400, "CELL_DUPLICATE", "同一个格子填了两次：" + cell.label());
      }
    }
    return List.copyOf(out.values());
  }

  /**
   * 一条链的额度（R-09-13、F23）：格子只能是方案里有的；一格要么整行留空、要么链上每人都填；每格合计 ≤ 上限。
   * 不过 → 400，extra 带出错的格子（页面标红用）。
   */
  static Quota quota(List<Long> members, Collection<Rate> in, Map<Cell, BigDecimal> caps, String chainName) {
    Set<Long> who = new LinkedHashSet<>(members);
    Map<Cell, Map<Long, BigDecimal>> rows = new LinkedHashMap<>();
    for (Rate r : in == null ? List.<Rate>of() : in) {
      if (r == null || r.cell() == null) throw new BizException(400, "RATE_INVALID", "额度不完整");
      Cell cell = new Cell(r.cell().group(), r.cell().symbolGroup(), r.cell().symbol());
      if (!caps.containsKey(cell)) throw new BizException(400, "CELL_NOT_IN_PLAN", "方案里没有这个格子：" + cell.label());
      if (!who.contains(r.ib())) throw new BizException(400, "NOT_IN_CHAIN", chainName + " 这条链上没有这个 IB");
      if (r.rate() == null) continue;
      if (rows.computeIfAbsent(cell, k -> new LinkedHashMap<>()).put(r.ib(), money(r.rate(), "额度")) != null) {
        throw new BizException(400, "RATE_DUPLICATE", "同一格同一人填了两次");
      }
    }
    List<Rate> out = new ArrayList<>();
    for (Map.Entry<Cell, Map<Long, BigDecimal>> e : rows.entrySet()) {
      if (e.getValue().size() != who.size()) {
        throw new BizException(400, "ROW_PARTIAL", chainName + "：" + e.getKey().label() + " 这一格要么都填、要么都不填",
            Map.of("chain", chainName, "cell", e.getKey().key()));
      }
      BigDecimal sum = BigDecimal.ZERO;
      for (Long ib : members) {
        sum = sum.add(e.getValue().get(ib));
        out.add(new Rate(e.getKey(), ib, e.getValue().get(ib)));
      }
      BigDecimal cap = caps.get(e.getKey());
      if (sum.compareTo(cap) > 0) {
        throw new BizException(400, "OVER_CAP", chainName + "：" + e.getKey().label() + " 合计 " + sum.toPlainString() + " 超过上限 " + cap.toPlainString(),
            Map.of("chain", chainName, "cell", e.getKey().key(), "sum", sum.toPlainString(), "cap", cap.toPlainString()));
      }
    }
    return new Quota(List.copyOf(members), out);
  }

  /** 这份额度在这些上限下超额的格子（格子 → 合计）；上限里没有的格子不算 */
  static Map<Cell, BigDecimal> over(Quota q, Map<Cell, BigDecimal> caps) {
    Map<Cell, BigDecimal> out = new LinkedHashMap<>();
    for (Map.Entry<Cell, BigDecimal> e : q.sums().entrySet()) {
      BigDecimal cap = caps.get(e.getKey());
      if (cap != null && e.getValue().compareTo(cap) > 0) out.put(e.getKey(), e.getValue());
    }
    return out;
  }

  static Map<Cell, BigDecimal> capMap(List<Cap> caps) {
    Map<Cell, BigDecimal> out = new LinkedHashMap<>();
    for (Cap c : caps) out.put(c.cell(), c.cap());
    return out;
  }

  // ------------------------------------------------------------------ JSON

  static String capsJson(List<Cap> caps) {
    List<Map<String, Object>> l = new ArrayList<>();
    for (Cap c : caps) {
      l.add(Map.of("group", c.cell().group(), "symbolGroup", c.cell().symbolGroup(), "symbol", c.cell().symbol(), "cap", c.cap().toPlainString()));
    }
    return JSON.writeValueAsString(Map.of("cells", l));
  }

  static List<Cap> capsFromJson(String json) {
    List<Cap> out = new ArrayList<>();
    for (JsonNode n : JSON.readTree(json).path("cells")) {
      out.add(new Cap(cell(n), new BigDecimal(n.path("cap").asString())));
    }
    return out;
  }

  static String quotaJson(Quota q) {
    List<Map<String, Object>> l = new ArrayList<>();
    for (Rate r : q.rates()) {
      l.add(Map.of("group", r.cell().group(), "symbolGroup", r.cell().symbolGroup(), "symbol", r.cell().symbol(), "ib", r.ib(), "rate",
          r.rate().toPlainString()));
    }
    return JSON.writeValueAsString(Map.of("members", q.members(), "rates", l));
  }

  static Quota quotaFromJson(String json) {
    JsonNode root = JSON.readTree(json);
    List<Long> members = new ArrayList<>();
    for (JsonNode m : root.path("members")) members.add(m.asLong());
    List<Rate> rates = new ArrayList<>();
    for (JsonNode n : root.path("rates")) rates.add(new Rate(cell(n), n.path("ib").asLong(), new BigDecimal(n.path("rate").asString())));
    return new Quota(members, rates);
  }

  private static Cell cell(JsonNode n) {
    return new Cell(n.path("group").asString(), n.path("symbolGroup").asString(), n.path("symbol").asString());
  }

  /** 页面用：格子 → {group, symbolGroup, symbol, key, label} */
  static Map<String, Object> cellView(Cell c) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("key", c.key());
    m.put("group", c.group());
    m.put("symbolGroup", c.symbolGroup());
    m.put("symbol", c.symbol());
    m.put("label", c.label());
    return m;
  }

  static String plain(BigDecimal v) {
    return v == null ? null : v.setScale(2, RoundingMode.HALF_UP).toPlainString();
  }
}
