package app.crm.rebate.internal;

import app.crm.common.error.BizException;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import app.crm.risk.api.Restrictions;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 提佣审批页的核对（第 5 批 B5-4；说明书 R-11-11、R-11-12，技术方案 6.10）：本次金额、佣金钱包余额和冻结、按日 / 客户 / 产品汇总到每笔明细、
 * "重算一遍"（和写明细同一套代码的只读模式 {@link CommissionCalcService#recompute}）、异常提示、历史提佣。
 *
 * <p>范围：这个 IB 上次提佣完成以来入账的日结单里的明细（提交时定下的起点，见 {@link CommissionWithdrawalService#scope}）。不加锁，在事务外算；
 * 算完把指纹和红项存进核对快照 cwd_review（#96 审查 🔴：几千上万条明细的重算不能放进"通过"的事务——那时钱包、提佣单已锁、事务限时 30 秒）。
 * "通过"时只调 {@link #redOnApprove} 比指纹。
 */
@Service
public class CommissionWithdrawalReview {
  /** 明细超过这么多条不重算（6.10 写的是改后台任务算）：本块按"无法核对"算红项、通过必须写说明（#96 审查 🟡1），后台任务进待统一修复 */
  static final int RECOMPUTE_MAX = 50_000;
  /** 持仓 < 60 秒占比标红阈值（FL-Q38：四舍五入后的整数 > 30%） */
  static final int SHORT_HOLD_RED_PCT = 30;
  /** 和上月比标黄（推断，FL-Q38 没给这一项的阈值）：本月佣金 ≥ 上月 2 倍 */
  static final int MONTH_YELLOW_PCT = 200;
  private static final BigDecimal LOT = BigDecimal.valueOf(10_000);

  private final JdbcTemplate jdbc;
  private final CommissionCalcService calc;
  private final CommissionWithdrawalRepo repo;
  private final WalletOps walletOps;
  private final Restrictions restrictions;
  private final java.time.Clock clock;

  CommissionWithdrawalReview(JdbcTemplate jdbc, CommissionCalcService calc, CommissionWithdrawalRepo repo, WalletOps walletOps, Restrictions restrictions,
      java.time.Clock clock) {
    this.clock = clock;
    this.jdbc = jdbc;
    this.calc = calc;
    this.repo = repo;
    this.walletOps = walletOps;
    this.restrictions = restrictions;
  }

  /** 范围里的一条明细（IB 自己那一层） */
  record Item(long deal, long login, String group, String symbolGroup, String symbol, long volume, BigDecimal rate, BigDecimal amount, Long planVersion,
      Long chainVersion, LocalDate serverDay, LocalDateTime timeUtc, Long customerId, String customerNo, String customerName) {}

  List<Item> items(long ibId, LocalDateTime since, int limit) {
    List<Object> args = new ArrayList<>(List.of(ibId));
    String cond = "";
    if (since != null) {
      cond = " AND COALESCE(s.credited_at_utc, s.settled_at_utc) > ?";
      args.add(since);
    }
    args.add(limit);
    return jdbc.query("SELECT i.deal, i.login, i.group_name, i.symbol_group, i.symbol, i.volume_raw, i.rate_per_lot, i.amount, i.plan_version_id, i.chain_version_id,"
        + " i.server_day, i.time_utc, a.customer_id, c.customer_no, c.name FROM commission_item i JOIN settlement s ON s.id = i.settlement_id"
        + " LEFT JOIN mt_account a ON a.login = i.login LEFT JOIN customer c ON c.id = a.customer_id"
        + " WHERE i.ib_id = ? AND i.status = 'SETTLED' AND s.status = 'CREDITED'" + cond + " ORDER BY i.time_utc, i.id LIMIT ?",
        (rs, n) -> new Item(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getLong(6), rs.getBigDecimal(7), rs.getBigDecimal(8),
            rs.getObject(9, Long.class), rs.getObject(10, Long.class), rs.getObject(11, LocalDate.class), rs.getObject(12, LocalDateTime.class),
            rs.getObject(13, Long.class), rs.getString(14), rs.getString(15)),
        args.toArray());
  }

  // ------------------------------------------------------------------ 重算一遍

  /** 一条的重算结果：重算金额、方案版本、链路额度版本，和已记账的比 */
  record Check(Item item, BigDecimal recomputed, Long planVersion, Long chainVersion, BigDecimal rate, boolean incomplete) {
    boolean same() {
      return !incomplete && recomputed != null && recomputed.compareTo(item.amount()) == 0 && java.util.Objects.equals(planVersion, item.planVersion())
          && java.util.Objects.equals(chainVersion, item.chainVersion());
    }
  }

  List<Check> recompute(long ibId, List<Item> items) {
    List<Check> out = new ArrayList<>(items.size());
    // B214/B222：整批重算（成交副本分批读、版本和段落按键预读），不再逐笔 8～10 条 SQL；和逐笔 calc.recompute 结果相同
    List<Optional<CommissionCalcService.Recomputed>> all = calc.recomputeAll(items.stream().map(Item::deal).toList(), ibId);
    for (int i = 0; i < items.size(); i++) {
      Item it = items.get(i);
      Optional<CommissionCalcService.Recomputed> r = all.get(i);
      out.add(r.map(x -> new Check(it, x.amount(), x.planVersionId(), x.chainVersionId(), x.rate(), x.incomplete()))
          .orElseGet(() -> new Check(it, null, null, null, null, false)));
    }
    return out;
  }

  // ------------------------------------------------------------------ 异常

  /** 持仓 < 60 秒（按成交笔数，P21）：分子、分母、四舍五入后的整数百分比 */
  record ShortHold(int shortCount, int total, int pct) {}

  ShortHold shortHold(List<Item> items) {
    if (items.isEmpty()) return new ShortHold(0, 0, 0);
    Map<Long, Item> byDeal = new LinkedHashMap<>();
    for (Item it : items) byDeal.put(it.deal(), it);
    Map<Long, Long> position = new HashMap<>();
    for (List<Long> part : chunks(byDeal.keySet())) {
      jdbc.query("SELECT deal, position_id FROM deal_copy WHERE deal IN (" + marks(part.size()) + ")", rs -> {
        long p = rs.getLong(2);
        if (!rs.wasNull()) position.put(rs.getLong(1), p);
      }, part.toArray());
    }
    // 同一持仓最早的开仓成交（entry = 0 IN）；开仓不在成交副本里的这笔不计入分子分母（P21，AC-11-65）
    Map<Long, LocalDateTime> opened = new HashMap<>();
    for (List<Long> part : chunks(new LinkedHashSet<>(position.values()))) {
      jdbc.query("SELECT position_id, MIN(time_utc) FROM deal_copy WHERE entry = 0 AND position_id IN (" + marks(part.size()) + ") GROUP BY position_id",
          rs -> { opened.put(rs.getLong(1), rs.getObject(2, LocalDateTime.class)); }, part.toArray());
    }
    int total = 0;
    int shortCount = 0;
    for (Item it : byDeal.values()) {
      Long p = position.get(it.deal());
      LocalDateTime open = p == null ? null : opened.get(p);
      if (open == null) continue;
      total++;
      if (java.time.Duration.between(open, it.timeUtc()).getSeconds() < 60) shortCount++;
    }
    int pct = total == 0 ? 0 : BigDecimal.valueOf(shortCount * 100L).divide(BigDecimal.valueOf(total), 0, RoundingMode.HALF_UP).intValue();
    return new ShortHold(shortCount, total, pct);
  }

  /** 同 IP 登录过的客户（范围里成交的那些客户，两个及以上在同一 IP 登录成功过）：客户号列表 */
  List<String> sameIp(List<Item> items) {
    Set<Long> cs = new LinkedHashSet<>();
    for (Item it : items) if (it.customerId() != null) cs.add(it.customerId());
    if (cs.size() < 2) return List.of();
    Set<String> out = new java.util.TreeSet<>();
    for (List<Long> part : chunks(cs)) {
      List<Object> args = new ArrayList<>(part);
      args.addAll(part);
      jdbc.query("SELECT DISTINCT c.customer_no FROM customer_login_log l JOIN customer c ON c.id = l.customer_id WHERE l.ok = 1 AND l.ip IS NOT NULL"
          + " AND l.customer_id IN (" + marks(part.size()) + ") AND l.ip IN (SELECT x.ip FROM customer_login_log x WHERE x.ok = 1 AND x.ip IS NOT NULL"
          + " AND x.customer_id IN (" + marks(part.size()) + ") GROUP BY x.ip HAVING COUNT(DISTINCT x.customer_id) >= 2)", rs -> { out.add(rs.getString(1)); },
          args.toArray());
    }
    return new ArrayList<>(out);
  }

  /** 对冲账户（账号所在组的保证金模式是对冲；模拟器没有这一项，为空不算）的成交笔数 */
  int hedged(List<Item> items) {
    Set<Long> logins = new LinkedHashSet<>();
    for (Item it : items) logins.add(it.login());
    Set<Long> hedgedLogins = new java.util.HashSet<>();
    for (List<Long> part : chunks(logins)) {
      jdbc.query("SELECT a.login FROM mt_account a JOIN mt_group g ON g.name = a.group_name WHERE g.margin_mode LIKE '%HEDG%' AND a.login IN ("
          + marks(part.size()) + ")", rs -> { hedgedLogins.add(rs.getLong(1)); }, part.toArray());
    }
    int n = 0;
    for (Item it : items) if (hedgedLogins.contains(it.login())) n++;
    return n;
  }

  /** 本月 / 上月佣金（服务器日所在月，这个 IB 自己那一层的明细合计） */
  BigDecimal[] months(long ibId, LocalDate today) {
    LocalDate thisMonth = today.withDayOfMonth(1);
    LocalDate lastMonth = thisMonth.minusMonths(1);
    BigDecimal cur = jdbc.queryForObject("SELECT COALESCE(SUM(amount), 0) FROM commission_item WHERE ib_id = ? AND server_day >= ? AND server_day < ?", BigDecimal.class,
        ibId, thisMonth, thisMonth.plusMonths(1));
    BigDecimal last = jdbc.queryForObject("SELECT COALESCE(SUM(amount), 0) FROM commission_item WHERE ib_id = ? AND server_day >= ? AND server_day < ?", BigDecimal.class,
        ibId, lastMonth, thisMonth);
    return new BigDecimal[] {cur, last};
  }

  /** 红项代码 → 写说明提示里的中文 */
  static final Map<String, String> RED_TEXT = Map.of(
      "RECOMPUTE", "重算不一致",
      "SHORT_HOLD", "持仓 < 60 秒超过 " + SHORT_HOLD_RED_PCT + "%",
      "SAME_IP", "同 IP 客户 ≥ 2 个",
      "UNVERIFIABLE", "明细超过 " + RECOMPUTE_MAX + " 条，无法核对",
      "COMMISSION_FROZEN", "佣金已被风控冻结");

  /**
   * "通过"时的红项（审批中心事务里、锁下调；#96 审查 🔴）：不重算，只比指纹。
   * print 是 lockSubject 锁下读的核对范围指纹，frozen 是锁下读的佣金冻结。
   * 没打开过核对 → 409 REVIEW_REQUIRED；核对之后又入账了日结单 → 409 REVIEW_STALE（让财务刷新核对）。没有红项返回 null
   */
  String redOnApprove(long fundTxId, String print, boolean frozen) {
    CommissionWithdrawalRepo.Snapshot snap = repo.reviewLocked(fundTxId);
    if (snap == null) throw new BizException(409, "REVIEW_REQUIRED", "请先打开提佣核对再通过");
    if (!snap.fingerprint().equals(print)) {
      throw new BizException(409, "REVIEW_STALE", "核对之后又有新入账的佣金明细，请刷新提佣核对后再通过");
    }
    List<String> red = new ArrayList<>();
    for (String c : snap.redCodes()) if (!"COMMISSION_FROZEN".equals(c)) red.add(RED_TEXT.getOrDefault(c, c));
    if (frozen) red.add(RED_TEXT.get("COMMISSION_FROZEN"));
    return red.isEmpty() ? null : String.join("、", red);
  }

  // ------------------------------------------------------------------ 审批页

  /** 审批页数据（GET /api/admin/commission/withdrawals/{id}）：后台用，带提佣单号、客户号 */
  public Map<String, Object> review(long fundTxId, LocalDate today) {
    CommissionWithdrawalRepo.Row row = repo.byId(fundTxId);
    if (row == null) throw new BizException(404, "WITHDRAWAL_NOT_FOUND", "提佣单不存在");
    List<String> payload = jdbc.queryForList("SELECT payload_json FROM approval WHERE type = ? AND ref_id = ? ORDER BY id DESC LIMIT 1", String.class,
        CommissionWithdrawalApprovalHandler.TYPE, String.valueOf(fundTxId));
    if (payload.isEmpty()) throw new BizException(404, "APPROVAL_NOT_FOUND", "这张提佣单没有审批单");
    CommissionWithdrawalService.Scope scope = CommissionWithdrawalService.scope(payload.get(0));
    long ib = scope.ibId();
    Map<String, Object> out = new LinkedHashMap<>();
    Map<String, Object> customer = jdbc.queryForMap("SELECT customer_no, name FROM customer WHERE id = ?", row.customerId());
    out.put("txNo", row.txNo());
    out.put("status", row.status());
    out.put("customerNo", customer.get("customer_no"));
    out.put("customerName", customer.get("name"));
    out.put("amount", money(row.amount()));
    out.put("createdAt", String.valueOf(row.createdAt()));
    out.put("since", scope.since() == null ? null : scope.since().toString());
    WalletOps.State w = walletOps.read(row.customerId(), Wallets.COMMISSION);
    out.put("balance", money(w.balance()));
    out.put("frozen", money(w.frozen()));
    out.put("available", money(w.available().max(BigDecimal.ZERO)));
    out.put("debt", money(w.debt()));

    // 指纹要在读明细之前取：读明细时又入账的日结单会让"通过"时的指纹对不上（宁可多回一次 409 REVIEW_STALE，不漏看）
    String print = repo.settledPrint(ib, scope.since());
    LocalDateTime computedAt = app.crm.common.time.ClockConfig.utc(clock);
    List<Item> items = items(ib, scope.since(), RECOMPUTE_MAX + 1);
    boolean tooMany = items.size() > RECOMPUTE_MAX;
    out.put("itemCount", items.size());
    out.put("itemTotal", money(items.stream().map(Item::amount).reduce(BigDecimal.ZERO, BigDecimal::add)));
    out.put("byDay", group(items, it -> it.serverDay().toString()));
    out.put("byCustomer", group(items, it -> it.customerNo() == null ? "—" : it.customerNo() + (it.customerName() == null ? "" : " · " + it.customerName())));
    out.put("byProduct", group(items, it -> it.symbolGroup().isEmpty() ? it.symbol() : it.symbolGroup()));
    out.put("items", items.stream().limit(2000).map(CommissionWithdrawalReview::itemRow).toList());

    // 重算
    Map<String, Object> rc = new LinkedHashMap<>();
    List<String> red = new ArrayList<>();
    List<String> yellow = new ArrayList<>();
    if (tooMany) {
      // #96 审查 🟡1：超过上限不重算，"无法核对"也是红项，通过必须写说明（另一方案"交给后台任务算完再审"进待统一修复）
      rc.put("status", "TOO_MANY");
      red.add("UNVERIFIABLE");
    } else {
      List<Check> checks = recompute(ib, items);
      BigDecimal booked = BigDecimal.ZERO;
      BigDecimal re = BigDecimal.ZERO;
      Map<String, Map<String, Object>> cells = new TreeMap<>();
      List<Map<String, Object>> diffs = new ArrayList<>();
      int incomplete = 0;
      for (Check c : checks) {
        if (c.incomplete()) incomplete++;
        Item it = c.item();
        BigDecimal r = c.recomputed() == null ? BigDecimal.ZERO : c.recomputed();
        booked = booked.add(it.amount());
        re = re.add(r);
        String key = it.group() + " × " + (it.symbol().isEmpty() ? it.symbolGroup() : it.symbol()) + " | " + it.planVersion() + " | " + it.chainVersion();
        Map<String, Object> cell = cells.computeIfAbsent(key, k -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("cell", it.group() + " × " + (it.symbol().isEmpty() ? it.symbolGroup() : it.symbol()));
          m.put("planVersion", it.planVersion());
          m.put("chainVersion", it.chainVersion());
          m.put("rate", it.rate().toPlainString());
          m.put("volume", 0L);
          m.put("recomputed", BigDecimal.ZERO);
          m.put("booked", BigDecimal.ZERO);
          return m;
        });
        cell.put("volume", (Long) cell.get("volume") + it.volume());
        cell.put("recomputed", ((BigDecimal) cell.get("recomputed")).add(r));
        cell.put("booked", ((BigDecimal) cell.get("booked")).add(it.amount()));
        if (!c.same()) {
          Map<String, Object> d = itemRow(it);
          d.put("incomplete", c.incomplete());
          d.put("recomputed", c.recomputed() == null ? null : money(c.recomputed()));
          d.put("recomputedPlanVersion", c.planVersion());
          d.put("recomputedChainVersion", c.chainVersion());
          diffs.add(d);
        }
      }
      List<Map<String, Object>> cellRows = new ArrayList<>();
      for (Map<String, Object> m : cells.values()) {
        m.put("lots", lots((Long) m.remove("volume")));
        m.put("recomputed", money((BigDecimal) m.get("recomputed")));
        m.put("booked", money((BigDecimal) m.get("booked")));
        cellRows.add(m);
      }
      // 数据不全算不出来的（#96 审查：组段缺等）算"无法核对"，不算"重算不一致"
      boolean same = diffs.size() == incomplete;
      rc.put("status", same ? (incomplete == 0 ? "SAME" : "INCOMPLETE") : "DIFF");
      rc.put("incomplete", incomplete);
      rc.put("booked", money(booked));
      rc.put("recomputed", money(re));
      rc.put("diff", money(booked.subtract(re).abs()));
      rc.put("cells", cellRows);
      rc.put("mismatches", diffs.stream().limit(500).toList());
      if (!same) red.add("RECOMPUTE");
      if (incomplete > 0) red.add("UNVERIFIABLE");
    }
    out.put("recompute", rc);

    // 异常
    Map<String, Object> an = new LinkedHashMap<>();
    ShortHold sh = shortHold(items);
    an.put("shortHold", Map.of("short", sh.shortCount(), "total", sh.total(), "pct", sh.pct(), "red", sh.pct() > SHORT_HOLD_RED_PCT));
    if (sh.pct() > SHORT_HOLD_RED_PCT) red.add("SHORT_HOLD");
    List<String> ip = sameIp(items);
    an.put("sameIp", Map.of("customers", ip, "red", ip.size() >= 2));
    if (ip.size() >= 2) red.add("SAME_IP");
    // IB 本人账号的成交（R-11-11）：账号归 IB 本人的客户号
    List<Item> own = items.stream().filter(it -> it.customerId() != null && it.customerId() == row.customerId()).toList();
    an.put("ownAccount", Map.of("deals", own.size(), "lots", lots(own.stream().mapToLong(Item::volume).sum()),
        "amount", money(own.stream().map(Item::amount).reduce(BigDecimal.ZERO, BigDecimal::add)), "yellow", !own.isEmpty()));
    if (!own.isEmpty()) yellow.add("OWN_ACCOUNT");
    int hedge = hedged(items);
    an.put("hedged", Map.of("deals", hedge, "yellow", hedge > 0));
    if (hedge > 0) yellow.add("HEDGED");
    boolean frozen = restrictions.active(row.customerId(), Restrictions.COMMISSION_FREEZE);
    an.put("commissionFrozen", Map.of("frozen", frozen, "red", frozen));
    if (frozen) red.add("COMMISSION_FROZEN");
    BigDecimal[] m = months(ib, today);
    Integer pct = m[1].signum() == 0 ? null : m[0].multiply(BigDecimal.valueOf(100)).divide(m[1], 0, RoundingMode.HALF_UP).intValue();
    Map<String, Object> month = new LinkedHashMap<>();
    month.put("thisMonth", money(m[0]));
    month.put("lastMonth", money(m[1]));
    month.put("pct", pct);
    month.put("yellow", pct != null && pct >= MONTH_YELLOW_PCT);
    an.put("month", month);
    if (pct != null && pct >= MONTH_YELLOW_PCT) yellow.add("MONTH");
    out.put("anomalies", an);
    out.put("red", red);
    out.put("yellow", yellow);
    // 核对快照（#96 审查 🔴）："通过"时只比指纹、用这里的红项，不在事务里重算。冻结不存，通过时锁下现查
    repo.saveReview(fundTxId, computedAt, items.size(), print, red.stream().filter(c -> !"COMMISSION_FROZEN".equals(c)).toList());
    out.put("computedAt", computedAt.toString());

    out.put("history", repo.history(row.customerId(), 20).stream().filter(h -> h.id() != fundTxId).map(h -> {
      Map<String, Object> x = new LinkedHashMap<>();
      x.put("txNo", h.txNo());
      x.put("amount", money(h.amount()));
      x.put("status", h.status());
      x.put("createdAt", String.valueOf(h.createdAt()));
      return x;
    }).toList());
    return out;
  }

  private static List<Map<String, Object>> group(List<Item> items, java.util.function.Function<Item, String> key) {
    Map<String, long[]> vol = new TreeMap<>();
    Map<String, BigDecimal> amt = new TreeMap<>();
    Map<String, Set<Long>> deals = new HashMap<>();
    for (Item it : items) {
      String k = key.apply(it);
      vol.computeIfAbsent(k, x -> new long[1])[0] += it.volume();
      amt.merge(k, it.amount(), BigDecimal::add);
      deals.computeIfAbsent(k, x -> new java.util.HashSet<>()).add(it.deal());
    }
    List<Map<String, Object>> out = new ArrayList<>();
    for (String k : vol.keySet()) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("key", k);
      m.put("deals", deals.get(k).size());
      m.put("lots", lots(vol.get(k)[0]));
      m.put("amount", money(amt.get(k)));
      out.add(m);
    }
    return out;
  }

  private static Map<String, Object> itemRow(Item it) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("deal", it.deal());
    m.put("login", it.login());
    m.put("serverDay", it.serverDay().toString());
    m.put("customerNo", it.customerNo());
    m.put("symbol", it.symbol());
    m.put("product", it.symbolGroup().isEmpty() ? it.symbol() : it.symbolGroup());
    m.put("lots", lots(it.volume()));
    m.put("rate", it.rate().toPlainString());
    m.put("amount", money(it.amount()));
    m.put("planVersion", it.planVersion());
    m.put("chainVersion", it.chainVersion());
    return m;
  }

  static String lots(long volume) {
    return BigDecimal.valueOf(volume).divide(LOT, 2, RoundingMode.HALF_UP).toPlainString();
  }

  private static String money(BigDecimal v) {
    return CommissionWithdrawalService.money(v);
  }

  private static String marks(int n) {
    return String.join(", ", java.util.Collections.nCopies(n, "?"));
  }

  private static List<List<Long>> chunks(Collection<Long> all) {
    List<List<Long>> out = new ArrayList<>();
    List<Long> cur = new ArrayList<>();
    for (Long x : all) {
      cur.add(x);
      if (cur.size() == 1000) {
        out.add(cur);
        cur = new ArrayList<>();
      }
    }
    if (!cur.isEmpty()) out.add(cur);
    return out;
  }
}
