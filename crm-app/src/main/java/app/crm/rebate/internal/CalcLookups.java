package app.crm.rebate.internal;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 计佣 6.1、6.4 定一笔时要查的几样（{@link CommissionCalcService#decide} 用）：账号归谁、归属段、组段、链路额度版本、方案版本、格子、额度、链上人员、上级段。
 * 两种实现、同一套判断（decide 只认这个接口）：
 * <ul>
 *   <li>{@link #direct}：每问一次查一次库，写明细（计佣任务、重新计算）用，查询条件、排序和 B214 之前相同（只多读出 id、起止时刻）；</li>
 *   <li>{@link #preloaded}：提佣核对"重算一遍"（B214/B222）用。2 万笔逐笔问要 20 万条 SQL（约 42 秒，撞 60 秒超时）；这里按账号 / IB / 方案 / 链路版本
 *       一次读出全部段落，在内存里按和 {@link #direct} 同样的条件、同样的排序挑一段；格子、额度、人员这类按精确键查的直接记住结果（键相同 SQL 结果就相同，
 *       不在 Java 里比字符串，免得和库的排序规则不一致）。只普通读、不写不锁，只在一次核对里用、用完丢掉。</li>
 * </ul>
 * 时段的两种条件：段落类（归属段、组段、上级段）{@code (起点为空或 ≤ t) 且 (终点为空或 > t)}，按"起点非空在前、起点降序、id 降序"取第一条；
 * 版本类（链路额度版本、方案绑定、方案版本）{@code 起点 ≤ t 且 (终点为空或 > t)}，按"起点降序、id 降序"取第一条。
 */
interface CalcLookups {

  /** 账号行：没有这个账号返回 null；有账号但不归哪位客户时 customer 为 null */
  record Account(Long customer) {}

  /** 上级段：没有段返回 null；有段时 parent 为 null 表示顶级 */
  record Parent(Long parent) {}

  /** 链路额度版本里的一个人 */
  record Member(long ib, int layer) {}

  Account account(long login);

  /** 成交时刻的归属段里的上级 IB；没有段或段里为空都返回 null（F8 不返佣） */
  Long attrAt(long login, LocalDateTime t);

  String groupAt(long login, LocalDateTime t);

  Long chainAt(long bottomIb, LocalDateTime t);

  Long planVersionAt(long ib, LocalDateTime t);

  boolean has(long planVersion, String group, String symbolGroup, String symbol);

  Map<Long, BigDecimal> rates(long chainVersion, String[] cell);

  List<Member> members(long chainVersion);

  Parent parentAt(long ib, LocalDateTime t);

  // ------------------------------------------------------------------ SQL（两种实现共用，读一行 / 读全部段落只差 WHERE 时段条件和 LIMIT）

  String ATTR = "SELECT id, effective_from_mt5_utc, effective_to_mt5_utc, ib_id FROM account_attr_log WHERE login = ?";
  String GROUP = "SELECT id, effective_from_mt5_utc, effective_to_mt5_utc, new_group FROM account_group_log WHERE login = ?";
  String PARENT = "SELECT id, effective_from_mt5_utc, effective_to_mt5_utc, parent_ib_id FROM ib_parent_log WHERE ib_id = ?";
  String CHAIN = "SELECT id, effective_from_mt5_utc, effective_to_mt5_utc, id FROM chain_quota_version WHERE bottom_ib_id = ? AND status IN ('ACTIVE', 'SUPERSEDED')";
  String BINDING = "SELECT id, effective_from_mt5_utc, effective_to_mt5_utc, plan_id FROM ib_plan_binding WHERE ib_id = ?";
  String PLAN = "SELECT id, effective_from_mt5_utc, effective_to_mt5_utc, id FROM plan_version WHERE plan_id = ? AND status IN ('ACTIVE', 'SUPERSEDED')";
  /** 段落类：起点可为空 */
  String SEG_AT = " AND (effective_from_mt5_utc IS NULL OR effective_from_mt5_utc <= ?) AND (effective_to_mt5_utc IS NULL OR effective_to_mt5_utc > ?)"
      + " ORDER BY effective_from_mt5_utc IS NULL, effective_from_mt5_utc DESC, id DESC LIMIT 1";
  /** 版本类：起点必须 ≤ t */
  String VER_AT = " AND effective_from_mt5_utc <= ? AND (effective_to_mt5_utc IS NULL OR effective_to_mt5_utc > ?) ORDER BY effective_from_mt5_utc DESC, id DESC LIMIT 1";

  /** 一段：id、起点、终点、值（值可为空） */
  record Seg(long id, LocalDateTime from, LocalDateTime to, Long value, String text) {}

  private static List<Seg> segs(JdbcTemplate jdbc, String sql, boolean text, Object... args) {
    return jdbc.query(sql, (rs, i) -> new Seg(rs.getLong(1), rs.getObject(2, LocalDateTime.class), rs.getObject(3, LocalDateTime.class),
        text ? null : rs.getObject(4, Long.class), text ? rs.getString(4) : null), args);
  }

  /** 每问一次查一次库（写明细用） */
  static CalcLookups direct(JdbcTemplate jdbc) {
    return new CalcLookups() {
      @Override
      public Account account(long login) {
        List<Map<String, Object>> acct = jdbc.queryForList("SELECT a.customer_id FROM mt_account a WHERE a.login = ?", login);
        if (acct.isEmpty()) return null;
        Object c = acct.get(0).get("customer_id");
        return new Account(c == null ? null : ((Number) c).longValue());
      }

      @Override
      public Long attrAt(long login, LocalDateTime t) {
        List<Seg> s = segs(jdbc, ATTR + SEG_AT, false, login, t, t);
        return s.isEmpty() ? null : s.get(0).value();
      }

      @Override
      public String groupAt(long login, LocalDateTime t) {
        List<Seg> s = segs(jdbc, GROUP + SEG_AT, true, login, t, t);
        return s.isEmpty() ? null : s.get(0).text();
      }

      @Override
      public Long chainAt(long bottomIb, LocalDateTime t) {
        List<Seg> s = segs(jdbc, CHAIN + VER_AT, false, bottomIb, t, t);
        return s.isEmpty() ? null : s.get(0).value();
      }

      @Override
      public Long planVersionAt(long ib, LocalDateTime t) {
        List<Seg> b = segs(jdbc, BINDING + VER_AT, false, ib, t, t);
        if (b.isEmpty()) return null;
        List<Seg> pv = segs(jdbc, PLAN + VER_AT, false, b.get(0).value(), t, t);
        return pv.isEmpty() ? null : pv.get(0).value();
      }

      @Override
      public boolean has(long planVersion, String group, String symbolGroup, String symbol) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM plan_rule WHERE plan_version_id = ? AND group_name = ? AND symbol_group = ? AND symbol = ?", Integer.class,
            planVersion, group, symbolGroup, symbol);
        return n != null && n > 0;
      }

      @Override
      public Map<Long, BigDecimal> rates(long chainVersion, String[] cell) {
        Map<Long, BigDecimal> out = new LinkedHashMap<>();
        for (Map<String, Object> m : jdbc.queryForList("SELECT ib_id, rate_per_lot FROM chain_quota WHERE chain_version_id = ? AND group_name = ? AND symbol_group = ?"
            + " AND symbol = ?", chainVersion, cell[0], cell[1], cell[2])) {
          out.put(((Number) m.get("ib_id")).longValue(), (BigDecimal) m.get("rate_per_lot"));
        }
        return out;
      }

      @Override
      public List<Member> members(long chainVersion) {
        return jdbc.query("SELECT ib_id, layer FROM chain_quota_member WHERE chain_version_id = ? ORDER BY layer", (rs, i) -> new Member(rs.getLong(1), rs.getInt(2)),
            chainVersion);
      }

      @Override
      public Parent parentAt(long ib, LocalDateTime t) {
        List<Seg> s = segs(jdbc, PARENT + SEG_AT, false, ib, t, t);
        return s.isEmpty() ? null : new Parent(s.get(0).value());
      }
    };
  }

  /** 一次核对内：按键一次读出全部段落、内存里挑；精确键查的记住结果（B214） */
  static CalcLookups preloaded(JdbcTemplate jdbc) {
    CalcLookups db = direct(jdbc);
    return new CalcLookups() {
      private final Map<Long, Account> accounts = new HashMap<>();
      private final Map<Long, List<Seg>> attr = new HashMap<>();
      private final Map<Long, List<Seg>> group = new HashMap<>();
      private final Map<Long, List<Seg>> parent = new HashMap<>();
      private final Map<Long, List<Seg>> chain = new HashMap<>();
      private final Map<Long, List<Seg>> binding = new HashMap<>();
      private final Map<Long, List<Seg>> plan = new HashMap<>();
      private final Map<List<Object>, Boolean> hasCache = new HashMap<>();
      private final Map<List<Object>, Map<Long, BigDecimal>> rateCache = new HashMap<>();
      private final Map<Long, List<Member>> memberCache = new HashMap<>();

      @Override
      public Account account(long login) {
        // 没有账号时存 NONE，免得 null 每次重查
        Account a = accounts.computeIfAbsent(login, k -> {
          Account x = db.account(k);
          return x == null ? NONE : x;
        });
        return a == NONE ? null : a;
      }

      @Override
      public Long attrAt(long login, LocalDateTime t) {
        Seg s = segAt(attr.computeIfAbsent(login, k -> all(ATTR, false, k)), t);
        return s == null ? null : s.value();
      }

      @Override
      public String groupAt(long login, LocalDateTime t) {
        Seg s = segAt(group.computeIfAbsent(login, k -> all(GROUP, true, k)), t);
        return s == null ? null : s.text();
      }

      @Override
      public Long chainAt(long bottomIb, LocalDateTime t) {
        Seg s = verAt(chain.computeIfAbsent(bottomIb, k -> all(CHAIN, false, k)), t);
        return s == null ? null : s.value();
      }

      @Override
      public Long planVersionAt(long ib, LocalDateTime t) {
        Seg b = verAt(binding.computeIfAbsent(ib, k -> all(BINDING, false, k)), t);
        if (b == null) return null;
        Seg pv = verAt(plan.computeIfAbsent(b.value(), k -> all(PLAN, false, k)), t);
        return pv == null ? null : pv.value();
      }

      @Override
      public boolean has(long planVersion, String group, String symbolGroup, String symbol) {
        return hasCache.computeIfAbsent(List.of(planVersion, group, symbolGroup, symbol), k -> db.has(planVersion, group, symbolGroup, symbol));
      }

      @Override
      public Map<Long, BigDecimal> rates(long chainVersion, String[] cell) {
        return rateCache.computeIfAbsent(List.of(chainVersion, cell[0], cell[1], cell[2]), k -> java.util.Collections.unmodifiableMap(db.rates(chainVersion, cell)));
      }

      @Override
      public List<Member> members(long chainVersion) {
        return memberCache.computeIfAbsent(chainVersion, k -> List.copyOf(db.members(k)));
      }

      @Override
      public Parent parentAt(long ib, LocalDateTime t) {
        Seg s = segAt(parent.computeIfAbsent(ib, k -> all(PARENT, false, k)), t);
        return s == null ? null : new Parent(s.value());
      }

      private List<Seg> all(String sql, boolean text, long key) {
        return segs(jdbc, sql, text, key);
      }
    };
  }

  Account NONE = new Account(null);

  /** 段落类：(起点为空或 ≤ t) 且 (终点为空或 > t)；起点非空在前、起点降序、id 降序取第一条（和 {@link #SEG_AT} 一致） */
  static Seg segAt(List<Seg> all, LocalDateTime t) {
    return all.stream().filter(s -> (s.from() == null || !s.from().isAfter(t)) && (s.to() == null || s.to().isAfter(t)))
        .min(Comparator.comparing((Seg s) -> s.from() == null).thenComparing(Seg::from, Comparator.nullsLast(Comparator.reverseOrder()))
            .thenComparing(Seg::id, Comparator.reverseOrder()))
        .orElse(null);
  }

  /** 版本类：起点 ≤ t 且 (终点为空或 > t)；起点降序、id 降序取第一条（和 {@link #VER_AT} 一致） */
  static Seg verAt(List<Seg> all, LocalDateTime t) {
    return all.stream().filter(s -> s.from() != null && !s.from().isAfter(t) && (s.to() == null || s.to().isAfter(t)))
        .min(Comparator.comparing(Seg::from, Comparator.reverseOrder()).thenComparing(Seg::id, Comparator.reverseOrder()))
        .orElse(null);
  }
}
