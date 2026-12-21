package app.crm.rebate.internal;

import app.crm.common.time.ClockHealth;
import app.crm.common.time.EffectiveTime;
import app.crm.common.time.ServerTime;
import app.crm.mtsync.api.GatewayResult;
import app.crm.mtsync.api.MtGatewayClient;
import app.crm.rebate.api.CommissionCalcOps;
import app.crm.sales.api.PerfEvents;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * 拉成交、算佣（第 5 批 B5-2，契约 E {@link CommissionCalcOps}；技术方案 6.1、6.4、6.5、4.10、7.1 第 4 步）。
 *
 * <p>一轮：先判时钟（B147 暂停就什么都不做）→ 拿 {@code job_lease} 租约 → 窗口 [游标 − 10 分钟, MT5 现在 − 2 分钟] 经网关 {@code deal/get_batch} 拉、
 * 按 deal 号去重入 {@code deal_copy} → 按 (成交时刻, deal) 顺序每 500 笔一个事务算 → 全部成功才推游标。
 *
 * <p>"只能一个"：一笔成交先用条件更新抢（{@code UPDATE deal_calc … WHERE calc_status = 'PENDING'}，后来的等先到的提交后读到最新值、改 0 行就返回 false），
 * 明细唯一 {@code (deal, ib_id)} 兜底；一批里撞了唯一键整批回滚、改逐笔（6.5）。一笔成交的明细、业绩事件、统计、状态在同一事务里写。
 *
 * <p>本类用到 {@link EffectiveTime}，受 B152 {@code arch/EffectiveTimeOnlyTest} 管：不自己取时间，"现在"只用 {@link EffectiveTime#mt5Now()}。
 * {@code deal_copy} 只追加（3.11；经 Amos 12-21 同意进只增名单：运行账号只有 SELECT、INSERT，V38 两个触发器是第二道保险）；处理状态在 {@code deal_calc}，只有本类改它的 {@code calc_status}。
 */
@Service
class CommissionCalcService implements CommissionCalcOps {
  private static final Logger log = LoggerFactory.getLogger(CommissionCalcService.class);
  /** 2 分钟余量（10.6、F16） */
  static final Duration MARGIN = Duration.ofMinutes(2);
  /** 窗口往回多拉 10 分钟（4.10） */
  static final Duration BACK = Duration.ofMinutes(10);
  /** 一次回包最多多少笔（mt5-sim Mt5Sim.BATCH_DEALS_MAX，任务书 -8） */
  static final int PAGE_MAX = 1000;
  /** MT5 成交量原值：1 手 = 10,000（F22，【推断】上线前实测） */
  static final BigDecimal LOT = BigDecimal.valueOf(10_000);
  static final String STREAM = "DEAL";
  static final String UNCONFIGURED = "UNCONFIGURED";
  /** 未配返佣时沿 ib_parent_log 往上最多走几层（防环） */
  static final int MAX_DEPTH = 32;

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final MtGatewayClient gateway;
  private final EffectiveTime effective;
  private final ClockHealth health;
  private final JobLease lease;
  private final PerfEvents perf;
  private final ObjectProvider<AfterDealHook> hooks;
  private final String groupMask;

  CommissionCalcService(JdbcTemplate jdbc, PlatformTransactionManager txm, MtGatewayClient gateway, EffectiveTime effective, ClockHealth health, JobLease lease,
      PerfEvents perf, ObjectProvider<AfterDealHook> hooks, @Value("${crm.rebate.deal-group-mask:*}") String groupMask) {
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(txm);
    this.gateway = gateway;
    this.effective = effective;
    this.health = health;
    this.lease = lease;
    this.perf = perf;
    this.hooks = hooks;
    this.groupMask = groupMask;
  }

  // ------------------------------------------------------------------ 一轮、补拉

  @Override
  public Round runRound() {
    if (health.check().calcPaused()) return new Round(Outcome.PAUSED_CLOCK, 0, 0);
    String owner = UUID.randomUUID().toString();
    if (!lease.acquire(JobLease.DEAL_CALC, owner)) return new Round(Outcome.BUSY, 0, 0);
    try {
      Instant end = effective.mt5Now().truncatedTo(ChronoUnit.SECONDS).minus(MARGIN);
      Optional<Instant> cursor = cursor();
      Instant from = cursor.orElse(end).minus(BACK);
      int pulled = from.isAfter(end) ? 0 : pullRange(from, end, end, null, new int[3]);
      int calculated = calcUpTo(end, owner);
      if (cursor.isEmpty() || cursor.get().isBefore(end)) moveCursor(end);
      return new Round(Outcome.DONE, pulled, calculated);
    } finally {
      lease.release(JobLease.DEAL_CALC, owner);
    }
  }

  @Override
  public Round pull(Instant fromUtc, Instant toUtc) {
    String owner = UUID.randomUUID().toString();
    if (!lease.acquire(JobLease.DEAL_CALC, owner)) return new Round(Outcome.BUSY, 0, 0);
    try {
      return new Round(Outcome.DONE, pullRange(fromUtc, toUtc, effective.mt5Now().truncatedTo(ChronoUnit.SECONDS), null, new int[3]), 0);
    } finally {
      lease.release(JobLease.DEAL_CALC, owner);
    }
  }

  /** 整天补拉的结果（7.1 第 2 步）：拉回多少笔、几页、最后一页不满（= 拉完了）、其中新入库几笔 */
  record Refill(Outcome outcome, int deals, int pages, boolean lastPartial, int inserted) {}

  /**
   * 整天补拉（B5-3，技术方案 7.1 第 2 步）：和 {@link #pull} 一样只入库、不算、不动游标、共用租约；另把拉回来的每个 deal 号交给 {@code seen}
   * （日结记进 {@code refill_seen}），返回页数、条数、最后一页不满。不是契约 E 的方法（契约文件一字不改），日结同包直接调。
   */
  Refill pullDay(Instant fromUtc, Instant toUtc, LongConsumer seen) {
    String owner = UUID.randomUUID().toString();
    if (!lease.acquire(JobLease.DEAL_CALC, owner)) return new Refill(Outcome.BUSY, 0, 0, false, 0);
    try {
      int[] stat = new int[3];
      int inserted = pullRange(fromUtc, toUtc, effective.mt5Now().truncatedTo(ChronoUnit.SECONDS), seen, stat);
      return new Refill(Outcome.DONE, stat[0], stat[1], stat[2] == 1, inserted);
    } finally {
      lease.release(JobLease.DEAL_CALC, owner);
    }
  }

  private Optional<Instant> cursor() {
    return jdbc.queryForList("SELECT pulled_to_mt5_utc FROM pull_cursor WHERE stream = ?", LocalDateTime.class, STREAM).stream().findFirst()
        .map(t -> t.toInstant(ZoneOffset.UTC));
  }

  private void moveCursor(Instant to) {
    jdbc.update("INSERT INTO pull_cursor (stream, pulled_to_mt5_utc) VALUES (?, ?) AS n ON DUPLICATE KEY UPDATE pulled_to_mt5_utc ="
        + " GREATEST(pull_cursor.pulled_to_mt5_utc, n.pulled_to_mt5_utc)", STREAM, utc(to));
  }

  // ------------------------------------------------------------------ 拉取

  /**
   * 拉 [fromUtc, toUtc]（两头都含）入库，返回新入库的笔数。满一页挪时间起点接着拉（不认 offset，任务书 -8）。
   * seen 不为空时每笔回包的 deal 号交给它（整天补拉，B5-3）；stat = {回包条数, 页数, 最后一页不满 1 / 0}。
   */
  private int pullRange(Instant fromUtc, Instant toUtc, Instant seenAfter, LongConsumer seen, int[] stat) {
    long from = ServerTime.toMt5Seconds(fromUtc);
    long to = ServerTime.toMt5Seconds(toUtc);
    Map<String, String> symbolGroups = new HashMap<>();
    int inserted = 0;
    while (true) {
      GatewayResult r = gateway.call("deal/get_batch", Map.of("group", groupMask, "from", from, "to", to));
      if (!r.done() || r.answer() == null || !r.answer().isArray()) {
        throw new IllegalStateException("deal/get_batch 没有成功返回（" + r.outcome() + " / " + r.retcode() + "），这一轮游标不动");
      }
      int n = 0;
      long last = from;
      stat[1]++;
      for (JsonNode d : r.answer()) {
        n++;
        last = d.path("Time").asLong();
        inserted += insertDeal(d, symbolGroups, seenAfter);
        if (seen != null) seen.accept(d.path("Deal").asLong());
      }
      stat[0] += n;
      if (n < PAGE_MAX) {
        stat[2] = 1;
        return inserted;
      }
      if (last <= from) throw new IllegalStateException("同一秒超过 " + PAGE_MAX + " 笔成交，挪不动时间起点（MT5 服务器时间 " + from + "）");
      from = last;
    }
  }

  /**
   * 入一笔；已经入过库返回 0（F15）。拉取在租约里、同时只有一个，先查再插；万一撞主键靠 {@code ON DUPLICATE KEY UPDATE deal = deal} 不改原行
   * （驱动按"找到的行数"回 1，所以不能靠它的返回值判新不新）。
   */
  private int insertDeal(JsonNode d, Map<String, String> symbolGroups, Instant seenAfter) {
    Integer seen = jdbc.queryForObject("SELECT COUNT(*) FROM deal_copy WHERE deal = ?", Integer.class, d.path("Deal").asLong());
    if (seen != null && seen > 0) return 0;
    String symbol = d.path("Symbol").asString("");
    String symbolGroup = symbolGroups.computeIfAbsent(symbol, this::symbolGroup);
    LocalDateTime wall = ServerTime.fromMt5Seconds(d.path("Time").asLong());
    // 夏令时结束那一小时的"分遍"在 B5-5；这里按第一遍换（ServerTime 唯一换算入口）
    Instant t = ServerTime.toUtc(wall, ServerTime.Pass.FIRST);
    long position = d.path("PositionID").asLong(0);
    long deal = d.path("Deal").asLong();
    // 副本和状态同一事务插（deal_copy 只追加、有拦改的触发器，不能用 ON DUPLICATE KEY UPDATE：撞主键时会走 UPDATE 触发器）
    try {
      tx.executeWithoutResult(s -> {
        jdbc.update("INSERT INTO deal_copy (deal, login, position_id, symbol, action, entry, volume_raw, volume_closed_raw, time_server, time_utc, server_offset,"
            + " server_day, symbol_group, seen_after_mt5_utc, raw_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", deal, d.path("Login").asLong(),
            position == 0 ? null : position, symbol, d.path("Action").asInt(), d.path("Entry").asInt(), d.path("Volume").asLong(), d.path("VolumeClosed").asLong(),
            wall, utc(t), ServerTime.offsetHours(t), Date.valueOf(ServerTime.serverDay(t)), symbolGroup, utc(seenAfter), d.toString());
        jdbc.update("INSERT INTO deal_calc (deal, time_utc, calc_status) VALUES (?, ?, 'PENDING')", deal, utc(t));
      });
      return 1;
    } catch (DuplicateKeyException e) {
      return 0;
    }
  }

  /** 产品组 = mt_symbol.path 去掉最后一段（入库时记下，3.11）；没有映射为空串 */
  private String symbolGroup(String symbol) {
    List<String> p = jdbc.queryForList("SELECT path FROM mt_symbol WHERE symbol = ?", String.class, symbol);
    if (p.isEmpty() || p.get(0) == null) return "";
    int i = p.get(0).lastIndexOf('\\');
    return i < 0 ? "" : p.get(0).substring(0, i);
  }

  // ------------------------------------------------------------------ 算佣

  /** 算掉所有成交时刻 ≤ end 的待算成交，每批 {@link #BATCH} 笔一个事务；返回算掉的笔数 */
  private int calcUpTo(Instant end, String owner) {
    int total = 0;
    while (true) {
      List<Long> ids = jdbc.queryForList("SELECT deal FROM deal_calc WHERE calc_status = 'PENDING' AND time_utc <= ? ORDER BY time_utc, deal LIMIT " + BATCH,
          Long.class, utc(end));
      if (ids.isEmpty()) return total;
      if (!lease.renew(JobLease.DEAL_CALC, owner)) throw new IllegalStateException("算佣租约过期被别的实例拿走，这一轮停下、游标不动");
      try {
        tx.executeWithoutResult(s -> {
          Map<Long, Long> sales = lockCustomers(ids);
          for (long id : ids) calcInTx(id, sales);
        });
      } catch (DuplicateKeyException | PessimisticLockingFailureException e) {
        // 6.5：撞唯一键说明有别的进程算过其中几笔；死锁 / 锁超时（外键等隐式锁没算到的情况）→ 整批已回滚，改逐笔（已算的那笔条件更新改 0 行，不重复写）
        log.warn("算佣一批撞唯一键或锁冲突，改逐笔：{}", e.getMessage());
        for (long id : ids) {
          if (calcOne(id) == null) throw new IllegalStateException("成交 " + id + " 重试 " + LOCK_RETRIES + " 次仍锁冲突，这一轮停下、游标不动");
        }
      }
      total += ids.size();
      if (ids.size() < BATCH) return total;
    }
  }

  /** 锁冲突（死锁、锁超时）重试几次 */
  static final int LOCK_RETRIES = 3;

  /**
   * 单笔一个事务（先锁客户行）。撞唯一键 → false（别人算了）；死锁 / 锁超时重试 {@link #LOCK_RETRIES} 次，回滚后这笔还是待算，重来要么算掉、要么读到别人已算；
   * 还不行返回 null（这笔仍是待算，下一轮再算）。
   */
  private Boolean calcOne(long deal) {
    for (int i = 1; ; i++) {
      try {
        return Boolean.TRUE.equals(tx.execute(s -> {
          return calcInTx(deal, lockCustomers(List.of(deal)));
        }));
      } catch (DuplicateKeyException e) {
        return false;
      } catch (PessimisticLockingFailureException e) {
        log.warn("算成交 {} 锁冲突（第 {} 次）：{}", deal, i, e.getMessage());
        if (i >= LOCK_RETRIES) return null;
      }
    }
  }

  /**
   * 锁顺序（LockOrder「客户行」在「日闸」等之前）：写业绩事件时 {@code perf_event} 指向 {@code customer} 的外键会对客户行加共享锁，
   * 而批量改销售 / 离职交接（{@code CustomerProfileService.assign / handover}）按 id 升序对客户行加排他锁。一批成交的客户顺序是乱的，
   * 不先锁就会和它们交叉死锁（问题索引"外键隐式锁"第 2 次）。所以每个事务开头，按 id 升序对这批涉及的客户行先 {@code FOR SHARE}。
   * 返回 客户 id → 销售 id（从加锁读那一行拿：快照在这之前就定了，之后普通读 customer 会读到旧的销售，PlainReadTest 规则 8）。
   */
  private Map<Long, Long> lockCustomers(List<Long> deals) {
    Map<Long, Long> sales = new HashMap<>();
    if (deals.isEmpty()) return sales;
    String in = String.join(",", java.util.Collections.nCopies(deals.size(), "?"));
    List<Long> customers = jdbc.queryForList("SELECT DISTINCT a.customer_id FROM deal_copy d JOIN mt_account a ON a.login = d.login"
        + " WHERE d.deal IN (" + in + ") AND a.customer_id IS NOT NULL ORDER BY a.customer_id", Long.class, deals.toArray());
    for (Long c : customers) {
      jdbc.query("SELECT c.id, c.sales_id FROM customer c WHERE c.id = ? FOR SHARE OF c", rs -> {
        sales.put(rs.getLong(1), rs.getObject(2, Long.class));
      }, c);
    }
    return sales;
  }

  @Override
  public boolean calcDeal(long deal) {
    if (stateOf(deal).isEmpty()) throw new IllegalArgumentException("成交 " + deal + " 没入库");
    // 契约 E：撞唯一键、死锁、锁超时都不漏成异常——前者 false，后两者重试后仍不行也是 false（这笔仍待算）
    return Boolean.TRUE.equals(calcOne(deal));
  }

  /** 成交副本里定下的列 */
  private record Deal(long deal, long login, LocalDateTime t, int action, int entry, String symbol, String symbolGroup, long volume, long volumeClosed,
      LocalDate serverDay) {
    /** 计佣量原值（F1、F5）：INOUT 取平仓量 */
    long qty() {
      return entry == 2 ? volumeClosed : volume;
    }

    /** 只算平仓类（OUT 1、INOUT 2、OUT_BY 3）的买卖（6.1、F14） */
    boolean counted() {
      return (action == 0 || action == 1) && entry >= 1 && entry <= 3;
    }
  }

  /** 一个人一条：层、IB、每手额度 */
  private record Line(int layer, long ib, BigDecimal rate) {}

  /** 在调用方的事务里算一笔；这次写了明细返回 true。不是待算（别人算过）返回 false、什么都不写 */
  private boolean calcInTx(long dealNo, Map<Long, Long> salesOf) {
    if (jdbc.update("UPDATE deal_calc SET calc_status = 'CALCULATED' WHERE deal = ? AND calc_status = 'PENDING'", dealNo) == 0) return false;
    Deal d = jdbc.queryForObject("SELECT deal, login, time_utc, action, entry, symbol, symbol_group, volume_raw, volume_closed_raw, server_day FROM deal_copy WHERE deal = ?",
        (rs, i) -> new Deal(rs.getLong(1), rs.getLong(2), rs.getObject(3, LocalDateTime.class), rs.getInt(4), rs.getInt(5), rs.getString(6), rs.getString(7),
            rs.getLong(8), rs.getLong(9), rs.getObject(10, LocalDate.class)),
        dealNo);
    DealState state = decideAndWrite(d, salesOf);
    if (state != DealState.CALCULATED) jdbc.update("UPDATE deal_calc SET calc_status = ? WHERE deal = ?", state.name(), dealNo);
    AfterDealHook hook = hooks.getIfAvailable();
    if (hook != null) hook.afterDeal(dealNo);
    return state == DealState.CALCULATED && wroteItems(dealNo);
  }

  private boolean wroteItems(long dealNo) {
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM commission_item WHERE deal = ?", Integer.class, dealNo);
    return n != null && n > 0;
  }

  /**
   * 6.1、6.4 定下来的一笔：状态、业绩要记给的客户（没有为空）、要写的明细（不写明细为空）。
   * 只读：{@link #decide} 只普通读、不写不锁，写明细的 {@link #decideAndWrite} 和提佣审批"重算一遍"的 {@link #recompute}（B5-4，技术方案 6.10"同一套代码的只读模式"）共用它。
   */
  private record Decision(DealState state, Long customer, String group, String[] cell, Long planVersion, Long chainVersion, List<Line> lines, boolean unconfigured) {
    static Decision of(DealState state, Long customer) {
      return new Decision(state, customer, null, null, null, null, null, false);
    }
  }

  /** 6.1、6.4：定这笔的状态，要写的明细、业绩事件、统计都在这里写 */
  private DealState decideAndWrite(Deal d, Map<Long, Long> salesOf) {
    Decision x = decide(d);
    // 业绩"平仓"（7.7）：没有上级的客户也写；账号不归哪位客户（后台代客开户对不上）就没有业绩可记
    if (x.customer() != null) {
      long customer = x.customer();
      // 同一事务同一快照里读的 mt_account，客户一定在事务开头锁过的那批里
      if (!salesOf.containsKey(customer)) throw new IllegalStateException("成交 " + d.deal() + " 的客户 " + customer + " 没有在事务开头锁上");
      Long sales = salesOf.get(customer);
      BigDecimal lots = BigDecimal.valueOf(d.qty()).divide(LOT).setScale(2, RoundingMode.HALF_UP);
      perf.record(PerfEvents.CLOSE, String.valueOf(d.deal()), customer, sales, null, d.t().toInstant(ZoneOffset.UTC), lots);
    }
    if (x.lines() != null) writeItems(d, x.group(), x.cell(), x.planVersion(), x.chainVersion(), x.lines(), x.unconfigured());
    return x.state();
  }

  /** 6.1、6.4 只读部分：按成交时刻找归属段、组段、链路额度版本、方案版本、格子，定出链上每人一条（不写、不锁） */
  private Decision decide(Deal d) {
    if (!d.counted()) return Decision.of(DealState.NOT_COUNTED, null);
    List<Map<String, Object>> acct = jdbc.queryForList("SELECT a.customer_id, a.group_name FROM mt_account a WHERE a.login = ?", d.login());
    if (acct.isEmpty()) return Decision.of(DealState.SKIPPED_NO_ACCOUNT, null);
    Map<String, Object> a = acct.get(0);
    Long customer = a.get("customer_id") == null ? null : ((Number) a.get("customer_id")).longValue();
    // 1. 归属段 → 上级 IB C（F8：没有段或段里上级为空 → 不返佣；F9：IB 本人的账号段里记的就是他的上级）
    List<Long> attr = jdbc.query("SELECT ib_id FROM account_attr_log WHERE login = ? AND (effective_from_mt5_utc IS NULL OR effective_from_mt5_utc <= ?)"
        + " AND (effective_to_mt5_utc IS NULL OR effective_to_mt5_utc > ?) ORDER BY effective_from_mt5_utc IS NULL, effective_from_mt5_utc DESC, id DESC LIMIT 1",
        (rs, i) -> rs.getObject(1, Long.class), d.login(), d.t(), d.t());
    if (attr.isEmpty() || attr.get(0) == null) return Decision.of(DealState.CALCULATED, customer);
    long c = attr.get(0);
    // 2. 组段；一条段都没有的账号（V38 之后新开的，组段新写入在 B5-5）按账号快照的组
    String group = groupAt(d.login(), d.t(), (String) a.get("group_name"));
    if (group == null) return Decision.of(DealState.SKIPPED_INCOMPLETE, customer);
    // 3. 链路额度版本（链底 = C）→ 人员快照
    List<Long> chain = jdbc.queryForList("SELECT id FROM chain_quota_version WHERE bottom_ib_id = ? AND status IN ('ACTIVE', 'SUPERSEDED')"
        + " AND effective_from_mt5_utc <= ? AND (effective_to_mt5_utc IS NULL OR effective_to_mt5_utc > ?) ORDER BY effective_from_mt5_utc DESC, id DESC LIMIT 1",
        Long.class, c, d.t(), d.t());
    Long chainVersion = chain.isEmpty() ? null : chain.get(0);
    // 4、5. 方案绑定段 → 方案版本 → 格子（先单个产品、再产品组）
    Long planVersion = planVersionAt(c, d.t());
    String[] cell = planVersion == null ? null : cell(planVersion, group, d);
    List<Line> lines;
    boolean unconfigured;
    if (chainVersion != null) {
      Map<Long, BigDecimal> rates = cell == null ? Map.of() : rates(chainVersion, cell);
      unconfigured = rates.isEmpty();
      lines = new ArrayList<>();
      for (Map<String, Object> m : jdbc.queryForList("SELECT ib_id, layer FROM chain_quota_member WHERE chain_version_id = ? ORDER BY layer", chainVersion)) {
        long ib = ((Number) m.get("ib_id")).longValue();
        lines.add(new Line(((Number) m.get("layer")).intValue(), ib, rates.getOrDefault(ib, BigDecimal.ZERO)));
      }
      if (lines.isEmpty()) return Decision.of(DealState.SKIPPED_INCOMPLETE, customer);
    } else {
      // 6.4 第 7 步：连链路额度版本都没有 → 从 C 起按 ib_parent_log 在 t 时的上级一路往上，每人 0.00
      lines = parentsAt(c, d.t());
      if (lines == null) return Decision.of(DealState.SKIPPED_INCOMPLETE, customer);
      unconfigured = true;
    }
    return new Decision(DealState.CALCULATED, customer, group, cell, planVersion, chainVersion, lines, unconfigured);
  }

  /**
   * 重算出来的一条（提佣审批"重算一遍"，B5-4）：这笔成交这个 IB 按成交时刻的版本应得多少。
   * incomplete = 数据不全、算不出来（成交副本里没有、账号不在、组段 / 链路缺）：提佣核对算"无法核对"，不算"重算不一致"（#96 审查），这时金额等为 null
   */
  record Recomputed(long deal, long ibId, BigDecimal amount, Long planVersionId, Long chainVersionId, BigDecimal rate, boolean incomplete) {
    static Recomputed incomplete(long deal, long ibId) {
      return new Recomputed(deal, ibId, null, null, null, null, true);
    }
  }

  /**
   * 提佣审批"重算一遍"（技术方案 6.10，B5-4）：和写明细同一套代码（{@link #decide}、{@link #amountOf}）的只读模式，从 {@code deal_copy} 重新找版本、格子、额度再算金额。
   * 只普通读，不写明细、不改状态、不加锁，也不发提醒、不写任何表（接口约束：{@code CommissionWithdrawalDbTest.recomputeWritesNothing} 核对前后
   * mt_alert、发件箱、站内信、审计的行数不变）。按现在的数据这个 IB 不该拿（不计佣、没有上级、链上没有他）返回空；数据不全算不出返回 incomplete。
   */
  Optional<Recomputed> recompute(long dealNo, long ibId) {
    List<Deal> rows = jdbc.query("SELECT deal, login, time_utc, action, entry, symbol, symbol_group, volume_raw, volume_closed_raw, server_day FROM deal_copy WHERE deal = ?",
        (rs, i) -> new Deal(rs.getLong(1), rs.getLong(2), rs.getObject(3, LocalDateTime.class), rs.getInt(4), rs.getInt(5), rs.getString(6), rs.getString(7),
            rs.getLong(8), rs.getLong(9), rs.getObject(10, LocalDate.class)),
        dealNo);
    if (rows.isEmpty()) return Optional.of(Recomputed.incomplete(dealNo, ibId));
    Deal d = rows.get(0);
    Decision x = decide(d);
    if (x.state() == DealState.SKIPPED_INCOMPLETE || x.state() == DealState.SKIPPED_NO_ACCOUNT) return Optional.of(Recomputed.incomplete(dealNo, ibId));
    if (x.lines() == null) return Optional.empty();
    for (Line l : x.lines()) {
      if (l.ib() == ibId) return Optional.of(new Recomputed(d.deal(), ibId, amountOf(d.qty(), l.rate()), x.planVersion(), x.chainVersion(), l.rate(), false));
    }
    return Optional.empty();
  }

  /** 6.4 第 8 步：计佣量原值 × 每手额度 ÷ 10,000，最后一步 HALF_UP 到分（写明细和重算共用） */
  static BigDecimal amountOf(long qty, BigDecimal rate) {
    return BigDecimal.valueOf(qty).multiply(rate).divide(LOT).setScale(2, RoundingMode.HALF_UP);
  }

  private String groupAt(long login, LocalDateTime t, String snapshot) {
    List<String> seg = jdbc.queryForList("SELECT new_group FROM account_group_log WHERE login = ? AND (effective_from_mt5_utc IS NULL OR effective_from_mt5_utc <= ?)"
        + " AND (effective_to_mt5_utc IS NULL OR effective_to_mt5_utc > ?) ORDER BY effective_from_mt5_utc IS NULL, effective_from_mt5_utc DESC, id DESC LIMIT 1",
        String.class, login, t, t);
    if (!seg.isEmpty()) return seg.get(0);
    Integer any = jdbc.queryForObject("SELECT COUNT(*) FROM account_group_log WHERE login = ?", Integer.class, login);
    if (any != null && any > 0) return null;
    return snapshot == null || snapshot.isBlank() ? null : snapshot;
  }

  private Long planVersionAt(long ib, LocalDateTime t) {
    List<Long> plan = jdbc.queryForList("SELECT plan_id FROM ib_plan_binding WHERE ib_id = ? AND effective_from_mt5_utc <= ?"
        + " AND (effective_to_mt5_utc IS NULL OR effective_to_mt5_utc > ?) ORDER BY effective_from_mt5_utc DESC, id DESC LIMIT 1", Long.class, ib, t, t);
    if (plan.isEmpty()) return null;
    List<Long> pv = jdbc.queryForList("SELECT id FROM plan_version WHERE plan_id = ? AND status IN ('ACTIVE', 'SUPERSEDED') AND effective_from_mt5_utc <= ?"
        + " AND (effective_to_mt5_utc IS NULL OR effective_to_mt5_utc > ?) ORDER BY effective_from_mt5_utc DESC, id DESC LIMIT 1", Long.class, plan.get(0), t, t);
    return pv.isEmpty() ? null : pv.get(0);
  }

  /** {组名, 产品组, 单个产品}；方案里没有这一格返回 null（未配返佣） */
  private String[] cell(long planVersion, String group, Deal d) {
    if (has(planVersion, group, "", d.symbol())) return new String[] {group, "", d.symbol()};
    if (!d.symbolGroup().isEmpty() && has(planVersion, group, d.symbolGroup(), "")) return new String[] {group, d.symbolGroup(), ""};
    return null;
  }

  private boolean has(long planVersion, String group, String symbolGroup, String symbol) {
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM plan_rule WHERE plan_version_id = ? AND group_name = ? AND symbol_group = ? AND symbol = ?", Integer.class,
        planVersion, group, symbolGroup, symbol);
    return n != null && n > 0;
  }

  private Map<Long, BigDecimal> rates(long chainVersion, String[] cell) {
    Map<Long, BigDecimal> out = new LinkedHashMap<>();
    for (Map<String, Object> m : jdbc.queryForList("SELECT ib_id, rate_per_lot FROM chain_quota WHERE chain_version_id = ? AND group_name = ? AND symbol_group = ?"
        + " AND symbol = ?", chainVersion, cell[0], cell[1], cell[2])) {
      out.put(((Number) m.get("ib_id")).longValue(), (BigDecimal) m.get("rate_per_lot"));
    }
    return out;
  }

  /** C 和它在 t 时的各级上级（顶级是第 1 层）；C 在 t 时没有上级段返回 null（数据不完整） */
  private List<Line> parentsAt(long c, LocalDateTime t) {
    List<Long> path = new ArrayList<>();
    Long cur = c;
    while (cur != null) {
      if (path.contains(cur) || path.size() >= MAX_DEPTH) return null;
      path.add(cur);
      List<Map<String, Object>> seg = jdbc.queryForList("SELECT parent_ib_id FROM ib_parent_log WHERE ib_id = ? AND (effective_from_mt5_utc IS NULL OR effective_from_mt5_utc <= ?)"
          + " AND (effective_to_mt5_utc IS NULL OR effective_to_mt5_utc > ?) ORDER BY effective_from_mt5_utc IS NULL, effective_from_mt5_utc DESC, id DESC LIMIT 1", cur, t, t);
      if (seg.isEmpty()) return null;
      Object p = seg.get(0).get("parent_ib_id");
      cur = p == null ? null : ((Number) p).longValue();
    }
    List<Line> out = new ArrayList<>();
    for (int i = path.size() - 1; i >= 0; i--) out.add(new Line(path.size() - i, path.get(i), BigDecimal.ZERO));
    return out;
  }

  /** 链上每人一条明细（6.4 第 8 步：计佣量原值 × 每手额度 ÷ 10,000，最后一步 HALF_UP 到分）+ 统计 */
  private void writeItems(Deal d, String group, String[] cell, Long planVersion, Long chainVersion, List<Line> lines, boolean unconfigured) {
    LocalDate settleDay = settleDay(d.serverDay());
    String symbolGroup = cell == null ? d.symbolGroup() : cell[1];
    String symbol = cell == null ? d.symbol() : cell[2];
    for (Line l : lines) {
      BigDecimal amount = amountOf(d.qty(), l.rate());
      jdbc.update("INSERT INTO commission_item (deal, ib_id, layer, login, group_name, symbol_group, symbol, volume_raw, rate_per_lot, amount, plan_version_id,"
          + " chain_version_id, reason, status, server_day, settle_day, time_utc) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", d.deal(), l.ib(), l.layer(),
          d.login(), group, symbolGroup, symbol, d.qty(), l.rate(), amount, planVersion, chainVersion, unconfigured ? UNCONFIGURED : null, ITEM_PENDING,
          Date.valueOf(d.serverDay()), Date.valueOf(settleDay), d.t());
      jdbc.update("INSERT INTO commission_agg_daily (server_day, ib_id, group_name, symbol_group, deal_count, volume_raw, amount) VALUES (?, ?, ?, ?, 1, ?, ?) AS n"
          + " ON DUPLICATE KEY UPDATE deal_count = commission_agg_daily.deal_count + 1, volume_raw = commission_agg_daily.volume_raw + n.volume_raw,"
          + " amount = commission_agg_daily.amount + n.amount", Date.valueOf(d.serverDay()), l.ib(), group, d.symbolGroup(), d.qty(), amount);
    }
  }

  /**
   * 日闸（7.1 第 4 步、6.5）：对成交所在服务器日的 {@code day_gate} 行加共享锁读，开放 → 进这一天；结算中 / 已结 → 进写明细这一刻的服务器日（"发现那天"）。
   * 行不存在（预建失败）先建出"开放"再加锁读。
   */
  private LocalDate settleDay(LocalDate day) {
    List<String> st = jdbc.queryForList("SELECT g.status FROM day_gate g WHERE g.server_day = ? FOR SHARE OF g", String.class, Date.valueOf(day));
    if (st.isEmpty()) {
      jdbc.update("INSERT INTO day_gate (server_day, status) VALUES (?, 'OPEN') ON DUPLICATE KEY UPDATE server_day = server_day", Date.valueOf(day));
      st = jdbc.queryForList("SELECT g.status FROM day_gate g WHERE g.server_day = ? FOR SHARE OF g", String.class, Date.valueOf(day));
    }
    if ("OPEN".equals(st.get(0))) return day;
    return ServerTime.serverDay(effective.mt5Now());
  }

  // ------------------------------------------------------------------ 读

  @Override
  public Optional<DealState> stateOf(long deal) {
    return jdbc.queryForList("SELECT calc_status FROM deal_calc WHERE deal = ?", String.class, deal).stream().findFirst().map(DealState::valueOf);
  }

  @Override
  public List<Item> itemsOf(long deal) {
    return jdbc.query("SELECT deal, login, ib_id, chain_version_id, amount, status, server_day FROM commission_item WHERE deal = ? ORDER BY ib_id",
        (rs, i) -> new Item(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getObject(4, Long.class), rs.getBigDecimal(5), rs.getString(6),
            rs.getObject(7, LocalDate.class)),
        deal);
  }

  private static LocalDateTime utc(Instant t) {
    return LocalDateTime.ofInstant(t, ZoneOffset.UTC);
  }
}
