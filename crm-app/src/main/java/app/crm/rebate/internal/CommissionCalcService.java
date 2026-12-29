package app.crm.rebate.internal;

import app.crm.common.time.ClockHealth;
import app.crm.common.time.EffectiveTime;
import app.crm.common.time.ServerTime;
import app.crm.mtsync.api.GatewayResult;
import app.crm.mtsync.api.MtAlerts;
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
import java.util.function.Consumer;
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
 *
 * <p>B5-5 算佣边界：
 * <ul>
 *   <li>组：只按成交时刻所在的组变更段（B183，没有段 → 跳过·数据不完整，不再退回账号快照的组）；</li>
 *   <li>未配返佣：照写 0.00，另按"链底 × 格子"提醒一条（同一件事还开着不再提醒，6.4 第 7 步）；数据不完整 → 高级提醒（R-11-19）；</li>
 *   <li>夏令时结束那一小时的分遍（10.4 第 2、5 条，B185）：见 {@link #pullRange}；</li>
 *   <li>重新计算（R-11-19，B191）：{@link #recalc} 返回明确的结果，"已经算过 / 不在跳过状态""还是不完整""锁冲突"和"算完"分得开。</li>
 * </ul>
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
  /** 成交多久能查到（10.4 第 5 条的 L，说明书 -8 U3：先取 5 分钟） */
  static final Duration DST_LATENCY = Duration.ofMinutes(5);
  /** time/server 读数和估计的 MT5 现在最多差多少（10.4 第 5 条） */
  static final Duration READING_TOLERANCE = Duration.ofMinutes(10);
  /** 提醒的种类（mt_alert.category）：未配返佣、算佣异常（数据不完整、夏令时） */
  static final String ALERT_NORULE = "NORULE";
  static final String ALERT_CALC = "CALC";

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final MtGatewayClient gateway;
  private final EffectiveTime effective;
  private final ClockHealth health;
  private final JobLease lease;
  private final PerfEvents perf;
  private final ObjectProvider<AfterDealHook> hooks;
  private final String groupMask;
  private final MtAlerts alerts;
  private final app.crm.recon.api.ReconDiffs reconDiffs;

  CommissionCalcService(JdbcTemplate jdbc, PlatformTransactionManager txm, MtGatewayClient gateway, EffectiveTime effective, ClockHealth health, JobLease lease,
      PerfEvents perf, ObjectProvider<AfterDealHook> hooks, @Value("${crm.rebate.deal-group-mask:*}") String groupMask, MtAlerts alerts,
      app.crm.recon.api.ReconDiffs reconDiffs) {
    this.alerts = alerts;
    this.reconDiffs = reconDiffs;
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
   * 整天补拉（B5-3，技术方案 7.1 第 2 步）：和 {@link #pull} 一样只入库、不算、不动游标、共用租约；另把拉回来的每笔成交（回包原样）交给 {@code seen}
   * （日结记进 {@code refill_seen}），返回页数、条数、最后一页不满。不是契约 E 的方法（契约文件一字不改），日结同包直接调。
   */
  Refill pullDay(Instant fromUtc, Instant toUtc, Consumer<JsonNode> seen) {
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

  /** 夏令时结束那一小时在 UTC 里的区间：start = 第一遍 08:00（GMT+3），switchAt = 第二遍 08:00（GMT+2），end = 第二遍 09:00 */
  record DstHour(LocalDate day, Instant start, Instant switchAt, Instant end) {
    /** 墙上 08:00:00～08:59:59 的 MT5 时间秒数 */
    long wallFrom() {
      return ServerTime.toMt5Seconds(start);
    }

    long wallTo() {
      return wallFrom() + 3599;
    }

    boolean holds(LocalDateTime wall) {
      return wall.toLocalDate().equals(day) && wall.getHour() == 8;
    }
  }

  /** [fromUtc, toUtc] 碰到的夏令时结束那一小时（一般一个都没有） */
  static List<DstHour> dstHours(Instant fromUtc, Instant toUtc) {
    List<DstHour> out = new ArrayList<>();
    for (LocalDate d = ServerTime.serverDay(fromUtc); !d.isAfter(ServerTime.serverDay(toUtc)); d = d.plusDays(1)) {
      if (ServerTime.offsetHours(ServerTime.dayStartUtc(d)) != 3 || ServerTime.offsetHours(ServerTime.dayEndUtc(d)) != 2) continue;
      Instant start = ServerTime.toUtc(d.atTime(8, 0), ServerTime.Pass.FIRST);
      DstHour h = new DstHour(d, start, start.plus(Duration.ofHours(1)), start.plus(Duration.ofHours(2)));
      if (fromUtc.isBefore(h.end()) && !toUtc.isBefore(h.start())) out.add(h);
    }
    return out;
  }

  /**
   * 拉 [fromUtc, toUtc]（两头都含）入库，返回新入库的笔数。满一页挪时间起点接着拉（不认 offset，任务书 -8）。
   * seen 不为空时每笔回包交给它（整天补拉，B5-3；B6-2 起对账要登录号、成交量、金额、备注）；stat = {回包条数, 页数, 最后一页不满 1 / 0}。
   *
   * <p>夏令时结束那一小时（10.4，B185）：窗口碰到这一小时 → 按墙上时间把整个 08:00:00～08:59:59 都拉上（第 2 条；墙上时间两遍重叠，
   * 只拉一半会漏、跨过切换点的窗口墙上时间还会倒着）；每页拉完立即调 {@code time/server} 取读数 R（第 5 条），用来判这一小时里的成交是第几遍
   * （{@link #pass}）。整轮拉完记下这次"整小时查询"的读数（取最早一页的，保守），给以后判"确定第二遍"用。
   * 定时一轮、手动补拉、整天补拉都走这里（同一个入库函数）。
   */
  private int pullRange(Instant fromUtc, Instant toUtc, Instant seenAfter, Consumer<JsonNode> seen, int[] stat) {
    long from = ServerTime.toMt5Seconds(fromUtc);
    long to = ServerTime.toMt5Seconds(toUtc);
    List<DstHour> hours = dstHours(fromUtc, toUtc);
    for (DstHour h : hours) {
      from = Math.min(from, h.wallFrom());
      to = Math.max(to, h.wallTo());
    }
    Map<String, String> symbolGroups = new HashMap<>();
    int inserted = 0;
    Instant firstReading = null;
    while (true) {
      GatewayResult r = gateway.call("deal/get_batch", Map.of("group", groupMask, "from", from, "to", to));
      if (!r.done() || r.answer() == null || !r.answer().isArray()) {
        throw new IllegalStateException("deal/get_batch 没有成功返回（" + r.outcome() + " / " + r.retcode() + "），这一轮游标不动");
      }
      Instant reading = hours.isEmpty() ? null : reading();
      if (firstReading == null) firstReading = reading;
      int n = 0;
      long last = from;
      stat[1]++;
      for (JsonNode d : r.answer()) {
        n++;
        last = d.path("Time").asLong();
        inserted += insertDeal(d, symbolGroups, seenAfter, hours, reading);
        if (seen != null) seen.accept(d);
      }
      stat[0] += n;
      if (n < PAGE_MAX) {
        stat[2] = 1;
        for (DstHour h : hours) {
          jdbc.update("INSERT INTO dst_hour_query (stream, server_day, reading_mt5_utc, created_at) VALUES (?, ?, ?, ?)", STREAM, Date.valueOf(h.day()),
              utc(firstReading), utc(effective.mt5Now()));
        }
        return inserted;
      }
      if (last <= from) throw new IllegalStateException("同一秒超过 " + PAGE_MAX + " 笔成交，挪不动时间起点（MT5 服务器时间 " + from + "）");
      from = last;
    }
  }

  /**
   * 10.4 第 5 条：查询之后立即取 MT5 的 {@code time/server} 读数 R（墙上时间）。R 落在重复的那一小时有两个可能，取离估计的 MT5 现在近的那个；
   * 离得都超过 10 分钟 → 高级提醒、这一轮不入库（抛异常，游标不动）。
   */
  private Instant reading() {
    GatewayResult r = gateway.call("time/server", Map.of());
    JsonNode a = r.answer();
    JsonNode time = a == null ? null : (a.has("Time") ? a.get("Time") : a.get("time"));
    if (!r.done() || time == null || !time.canConvertToLong()) {
      throw new IllegalStateException("time/server 没有成功返回（" + r.outcome() + "），夏令时结束那一小时判不了第几遍，这一轮不入库");
    }
    LocalDateTime wall = ServerTime.fromMt5Seconds(time.asLong());
    Instant now = effective.mt5Now();
    Instant first = ServerTime.toUtc(wall, ServerTime.Pass.FIRST);
    Instant second = ServerTime.toUtc(wall, ServerTime.Pass.SECOND);
    Instant pick = Duration.between(first, now).abs().compareTo(Duration.between(second, now).abs()) <= 0 ? first : second;
    if (Duration.between(pick, now).abs().compareTo(READING_TOLERANCE) > 0) {
      alerts.raise(new MtAlerts.Alert(MtAlerts.Level.HIGH, ALERT_CALC, "DSTREAD:" + ServerTime.serverDay(now), "夏令时切换：MT5 时间读数对不上，成交暂不入库",
          "DST switch: MT5 time reading does not match, deals not stored yet",
          "夏令时结束那一小时拉成交后读到的 MT5 时间是 " + wall + "（服务器时间），和估计的 MT5 现在 " + ServerTime.toWall(now)
              + " 相差 10 分钟以上，判不了成交是第几遍。这一轮成交不入库、游标不动，下一轮再试；请检查 MT5 时钟。",
          "After pulling deals in the repeated DST hour, MT5 time read " + wall + " (server time), more than 10 minutes from the estimated MT5 now "
              + ServerTime.toWall(now) + ". Deals are not stored this round and the cursor stays; check the MT5 clock."));
      throw new IllegalStateException("time/server 读数 " + wall + " 和估计的 MT5 现在相差 10 分钟以上，这一轮不入库");
    }
    return pick.truncatedTo(ChronoUnit.SECONDS);
  }

  /** 一笔成交定下的 UTC 时刻、入库时记的"读数"、判第几遍的依据（不在那一小时为空） */
  private record Placed(Instant t, Instant seenAfter, String basis) {}

  /**
   * 10.4 第 5 条：墙上时间落在夏令时结束那一小时的成交，第几遍？u1 = 按第一遍换的 UTC，u2 = 按第二遍（u1 + 1 小时），S = 切换时刻（第二遍 08:00）。
   * <ul>
   *   <li>R &lt; S → 第一遍（还没切换，BEFORE_SWITCH）；</li>
   *   <li>R ≥ S 且 u2 &gt; R → 第一遍（第二遍的解释还在读数之后，U2_FUTURE）；</li>
   *   <li>否则第二遍：之前有过读数 R′ ≥ u1 + L 的整小时查询、却没返回这笔（返回过就已经入库了）→ 确定（AFTER_READING）；
   *       没有这样的查询 → 推定（PRESUMED），高级提醒人工核对。</li>
   * </ul>
   */
  private Placed pass(long deal, LocalDateTime wall, DstHour h, Instant reading) {
    Instant u1 = ServerTime.toUtc(wall, ServerTime.Pass.FIRST);
    Instant u2 = ServerTime.toUtc(wall, ServerTime.Pass.SECOND);
    if (reading.isBefore(h.switchAt())) return new Placed(u1, reading, "BEFORE_SWITCH");
    if (u2.isAfter(reading)) return new Placed(u1, reading, "U2_FUTURE");
    Integer earlier = jdbc.queryForObject("SELECT COUNT(*) FROM dst_hour_query WHERE stream = ? AND server_day = ? AND reading_mt5_utc >= ?", Integer.class, STREAM,
        Date.valueOf(h.day()), utc(u1.plus(DST_LATENCY)));
    if (earlier != null && earlier > 0) return new Placed(u2, reading, "AFTER_READING");
    alerts.raise(new MtAlerts.Alert(MtAlerts.Level.HIGH, ALERT_CALC, "DSTPASS:" + h.day(), "夏令时切换：有成交按「推定第二遍」入库，请核对",
        "DST switch: deals stored as \"presumed second pass\", please check",
        "夏令时结束那一小时（" + h.day() + " 服务器时间 08:00～08:59）的成交 " + deal + "（墙上时间 " + wall + "）没法确定是第几遍，按第二遍（GMT+2）入库、照常算佣。"
            + "请到 MT5 后台核对这笔的成交时间；同一天后面再有这样的成交不再单独提醒。",
        "Deal " + deal + " (wall time " + wall + ") in the repeated DST hour of " + h.day() + " could not be placed for sure; it was stored as the second pass"
            + " (GMT+2) and calculated as usual. Check its time in MT5; further such deals that day are not alerted separately."));
    return new Placed(u2, reading, "PRESUMED");
  }

  /**
   * 入一笔；已经入过库返回 0（F15）。拉取在租约里、同时只有一个，先查再插；万一撞主键靠 {@code ON DUPLICATE KEY UPDATE deal = deal} 不改原行
   * （驱动按"找到的行数"回 1，所以不能靠它的返回值判新不新）。
   */
  private int insertDeal(JsonNode d, Map<String, String> symbolGroups, Instant seenAfter, List<DstHour> hours, Instant reading) {
    // 已有这个 deal 号：内容相同是重叠窗口的正常重复，跳过；内容不同（crm-deal-conflict#1）也不入库、不算佣，记差异 + 高级提醒
    List<Map<String, Object>> had = jdbc.queryForList(COPY_OF, d.path("Deal").asLong());
    if (!had.isEmpty()) {
      conflict(d, had.get(0));
      return 0;
    }
    String symbol = d.path("Symbol").asString("");
    String symbolGroup = symbolGroups.computeIfAbsent(symbol, this::symbolGroup);
    LocalDateTime wall = ServerTime.fromMt5Seconds(d.path("Time").asLong());
    long position = d.path("PositionID").asLong(0);
    long deal = d.path("Deal").asLong();
    // 夏令时结束那一小时按读数分遍（B185）；别的时候墙上时间只有一个解释（ServerTime 唯一换算入口）
    DstHour hour = hours.stream().filter(h -> h.holds(wall)).findFirst().orElse(null);
    Placed p = hour == null ? new Placed(ServerTime.toUtc(wall, ServerTime.Pass.FIRST), seenAfter, null) : pass(deal, wall, hour, reading);
    Instant t = p.t();
    // 副本和状态同一事务插（deal_copy 只追加、有拦改的触发器，不能用 ON DUPLICATE KEY UPDATE：撞主键时会走 UPDATE 触发器）
    try {
      tx.executeWithoutResult(s -> {
        jdbc.update("INSERT INTO deal_copy (deal, login, position_id, symbol, action, entry, volume_raw, volume_closed_raw, time_server, time_utc, server_offset,"
            + " server_day, symbol_group, seen_after_mt5_utc, pass_basis, raw_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", deal, d.path("Login").asLong(),
            position == 0 ? null : position, symbol, d.path("Action").asInt(), d.path("Entry").asInt(), d.path("Volume").asLong(), d.path("VolumeClosed").asLong(),
            wall, utc(t), ServerTime.offsetHours(t), Date.valueOf(ServerTime.serverDay(t)), symbolGroup, utc(p.seenAfter()), p.basis(), d.toString());
        jdbc.update("INSERT INTO deal_calc (deal, time_utc, calc_status) VALUES (?, ?, 'PENDING')", deal, utc(t));
      });
      balanceAlert(d, deal, wall);
      return 1;
    } catch (DuplicateKeyException e) {
      // 并发：别的事务刚插了同一个 deal 号（上面读的时候还没有）→ 按提交了的那份比
      List<Map<String, Object>> now = jdbc.queryForList(COPY_OF, deal);
      if (!now.isEmpty()) conflict(d, now.get(0));
      return 0;
    }
  }

  /** 副本里拿来比对的列（crm-deal-conflict#1） */
  private static final String COPY_OF = "SELECT login, action, volume_raw, time_server, server_day FROM deal_copy WHERE deal = ?";
  /** "同一 deal 号内容不同"提醒的种类（mt_alert.category） */
  static final String ALERT_DEAL_CONFLICT = "DEAL_CONFLICT";

  /** 这次拉到的和副本里的哪几项不同（登录号、时间、类型、成交量；crm-deal-conflict#1 定的四项）；相同回空串 */
  static String differs(long login, LocalDateTime wall, int action, long volume, long copyLogin, LocalDateTime copyWall, int copyAction, long copyVolume) {
    List<String> out = new ArrayList<>();
    if (login != copyLogin) out.add("登录号");
    if (!wall.withNano(0).equals(copyWall.withNano(0))) out.add("时间");
    if (action != copyAction) out.add("类型");
    if (volume != copyVolume) out.add("成交量");
    return String.join("、", out);
  }

  /**
   * 同一 deal 号内容不同（crm-deal-conflict#1）：副本不改（只增表），这次的不入库、不算佣；记一条对账差异 {@code DEAL_CONFLICT}
   * （关联号 = deal 号、服务器日 = 副本那笔的，说明写两边内容）+ 一条高级提醒。同一份冲突重复出现（重叠窗口、整天补拉）只加次数、不再提醒；
   * MT5 这次给的和上次记的又不一样了，新记一条（deal号#2…）再提醒一次（#228 审查 🟡2，{@link app.crm.recon.api.ReconDiffs#recordContentConflict}）。
   * 差异和提醒同一个事务（#228 审查 🟡1）：提醒写不上（排信失败等）差异也回滚，下一轮再见到这笔还是"新的"，会补记补发。
   * 写不上只记日志，不挡拉取（同 {@link #balanceAlert}）。
   */
  private void conflict(JsonNode d, Map<String, Object> copy) {
    long deal = d.path("Deal").asLong();
    long login = d.path("Login").asLong();
    LocalDateTime wall = ServerTime.fromMt5Seconds(d.path("Time").asLong());
    int action = d.path("Action").asInt();
    long volume = d.path("Volume").asLong();
    long copyLogin = ((Number) copy.get("login")).longValue();
    LocalDateTime copyWall = toWall(copy.get("time_server"));
    int copyAction = ((Number) copy.get("action")).intValue();
    long copyVolume = ((Number) copy.get("volume_raw")).longValue();
    String diff = differs(login, wall, action, volume, copyLogin, copyWall, copyAction, copyVolume);
    if (diff.isEmpty()) return;
    String crmSide = "登录号 " + copyLogin + "、MT5 时间 " + copyWall + "、类型 " + copyAction + "、成交量 " + copyVolume;
    String mt5Side = "登录号 " + login + "、MT5 时间 " + wall + "、类型 " + action + "、成交量 " + volume;
    try {
      tx.executeWithoutResult(s -> raiseConflict(deal, copy, diff, crmSide, mt5Side, copyLogin, copyWall, copyAction, copyVolume, login, wall, action, volume));
    } catch (RuntimeException e) {
      log.error("成交 {}：同一 deal 号内容不同，差异或提醒没写上（都回滚了，下一轮再见到会补）", deal, e);
    }
  }

  private void raiseConflict(long deal, Map<String, Object> copy, String diff, String crmSide, String mt5Side, long copyLogin, LocalDateTime copyWall,
      int copyAction, long copyVolume, long login, LocalDateTime wall, int action, long volume) {
    String ref = reconDiffs.recordContentConflict(new app.crm.recon.api.ReconDiffs.NewDiff(toDay(copy.get("server_day")), app.crm.recon.api.ReconDiffs.PARTY_MT5,
        app.crm.recon.api.ReconDiffs.DEAL_CONFLICT, String.valueOf(deal), null, null, null, null, null,
        "同一 deal 号内容不同（" + diff + "）。crm 副本（已入库、已按它算佣）：" + crmSide + "；MT5 这次给的（没入库、没算佣）：" + mt5Side,
        copyLogin, copyVolume, volume));
    if (ref == null) return;
    alerts.raiseMonitor(new MtAlerts.Alert(MtAlerts.Level.HIGH, ALERT_DEAL_CONFLICT, "DEALCONF:" + ref, "同一 deal 号内容不同：" + ref,
        "Same deal number with different content: " + ref,
        "拉成交时 MT5 给的 deal " + deal + " 和 crm 已入库的那笔内容不同（" + diff + "）。crm 副本：" + crmSide + "；MT5 这次：" + mt5Side
            + "。crm 没有入库这次的、也没有重新算佣（佣金仍按副本那笔）。可能影响佣金：登录号、类型、时间变了时 crm 没有自动扣回或补算，要人工核实后处理。"
            + "常见原因：MT5 服务器换了或重置后成交号从头数、模拟器清空后重新造了成交。请到后台对账差异页核对，处理完标已处理。",
        "The deal " + deal + " MT5 returned differs from the one crm already stored (" + diffEn(diff) + "). crm copy: login " + copyLogin + ", MT5 time "
            + copyWall + ", action " + copyAction + ", volume " + copyVolume + "; MT5 now: login " + login + ", MT5 time " + wall + ", action " + action
            + ", volume " + volume + ". crm did not store the new one or recalculate commission (it stays based on the stored copy). It may affect"
            + " commission: when the login, action or time changed, crm has no automatic clawback or recalculation, so verify it and handle it manually."
            + " Usual causes: the MT5 server was replaced or reset and deal numbers restarted, or the simulator was wiped and new deals were made. Check it"
            + " on the reconciliation differences page and mark it handled when done."),
        java.util.Set.of(app.crm.alert.api.AlertCategory.MT5), true, null);
  }

  private static String diffEn(String zh) {
    return zh.replace("登录号", "login").replace("时间", "time").replace("类型", "action").replace("成交量", "volume").replace("、", ", ");
  }

  private static LocalDateTime toWall(Object v) {
    if (v instanceof java.sql.Timestamp t) return t.toLocalDateTime();
    return (LocalDateTime) v;
  }

  private static java.time.LocalDate toDay(Object v) {
    if (v instanceof Date dd) return dd.toLocalDate();
    return (java.time.LocalDate) v;
  }

  /** MT5 deal 的 Action 里"改余额"的几种：余额 2、信用（赠金）3、奖金 6（MQL5 ENUM_DEAL_TYPE）；crm 自己只写余额、备注 CRM#单号（4.2） */
  static final java.util.Set<Integer> BALANCE_ACTIONS = java.util.Set.of(2, 3, 6);
  /** "MT5 后台改余额"提醒的种类（mt_alert.category） */
  static final String ALERT_MT5_BALANCE = "MT5_BALANCE";

  /**
   * 4.10（运维安全 🟡3，第 6 批 B6-7）：拉取时新入库的余额类成交，备注不是 {@code CRM#} 开头 → 马上一条高级提醒"MT5 后台改余额"，发安全类收件人
   * （4.9：MT5 后台改余额是安全类，只从 SECURITY_ALERT_EMAILS 读）；按成交号去重，同一笔只一条。差异照样由日对账生成（B6-2），这里不改任何数据。
   * 提醒写失败只记日志，不挡拉取。
   */
  private void balanceAlert(JsonNode d, long deal, LocalDateTime wall) {
    if (!BALANCE_ACTIONS.contains(d.path("Action").asInt(-1))) return;
    String comment = d.path("Comment").asString("");
    if (comment.startsWith("CRM#")) return;
    long login = d.path("Login").asLong();
    String amount = d.path("Profit").asString("?");
    String shown = comment.isBlank() ? "（空）" : comment;
    try {
      alerts.raiseMonitor(new MtAlerts.Alert(MtAlerts.Level.HIGH, ALERT_MT5_BALANCE, "MTBAL:" + deal, "MT5 后台改余额：账号 " + login,
          "Balance changed in the MT5 back office: account " + login,
          "MT5 账号 " + login + " 有一笔余额类成交 " + deal + "（金额 " + amount + "，MT5 服务器时间 " + wall + "，备注 " + shown
              + "）不是 crm 发的（备注不是 CRM# 开头）。请核对是谁在 MT5 后台改的余额；差异会在第二天的日对账里出现，由财务认领。",
          "MT5 account " + login + " has a balance deal " + deal + " (amount " + amount + ", MT5 server time " + wall + ", comment "
              + (comment.isBlank() ? "(empty)" : comment) + ") that crm did not send (the comment does not start with CRM#). Check who changed the balance"
              + " in the MT5 back office; the difference shows up in the next day's reconciliation for finance to claim."),
          java.util.Set.of(), true, null);
    } catch (RuntimeException e) {
      log.error("成交 {}：MT5 后台改余额的提醒没写上", deal, e);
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
        // 规则 15 #13（crm-rule15-legacy#1）：涉及的客户号事务外先看（普通读），事务第一句就加锁；锁上后 calcInTx 读账号时冒出没锁到的客户 → 锁冲突，改逐笔重来
        List<Long> customers = customersOf(ids);
        List<LocalDate> days = daysOf(ids);
        tx.executeWithoutResult(s -> {
          Held held = new Held(lockCustomers(customers), lockGates(days));
          for (long id : ids) calcInTx(id, held, null);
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
        List<Long> customers = customersOf(List.of(deal));
        List<LocalDate> days = daysOf(List.of(deal));
        return Boolean.TRUE.equals(tx.execute(s -> {
          return calcInTx(deal, new Held(lockCustomers(customers), lockGates(days)), null);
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
   * 返回 客户 id → 销售 id（从加锁读那一行拿）。
   * 规则 15 #13（crm-rule15-legacy#1）：客户号由调用方在事务外用 {@link #customersOf} 先看好，这里是事务第一句（以前在事务里先普通读成交和账号拿客户号，
   * 快照定在加锁之前、等锁期间别人提交的改动之后都读不到）。成交和账号照旧在同一个快照里读（锁上之后）；锁上后账号的主人变了、冒出没锁到的客户，
   * {@link #decideAndWrite} 抛锁冲突，整批回滚改逐笔重来（每次重新看客户号）。
   */
  private Map<Long, Long> lockCustomers(List<Long> customers) {
    Map<Long, Long> sales = new HashMap<>();
    for (Long c : customers) {
      jdbc.query("SELECT c.id, c.sales_id, c.status FROM customer c WHERE c.id = ? FOR SHARE OF c", rs -> {
        sales.put(rs.getLong(1), rs.getObject(2, Long.class));
        // 共享锁也算锁过（外键检查要的就是共享锁；#177 方向 B 运行时断言）
        app.crm.customer.api.CustomerLocks.registerHeld(rs.getLong(1), rs.getString(3));
      }, c);
    }
    return sales;
  }

  /** 事务开头锁住的：客户 id → 销售 id、服务器日 → 日闸状态（都是加锁读读到的） */
  private record Held(Map<Long, Long> sales, Map<LocalDate, String> gates) {}

  /** 这些成交的服务器日（deal_copy 只追加不改，DealCopyAppendOnlyDbTest；事务外普通读，调用方随后在事务开头 {@link #lockGates}） */
  private List<LocalDate> daysOf(List<Long> deals) {
    if (deals.isEmpty()) return List.of();
    String in = String.join(",", java.util.Collections.nCopies(deals.size(), "?"));
    return jdbc.queryForList("SELECT DISTINCT server_day FROM deal_copy WHERE deal IN (" + in + ") ORDER BY server_day", LocalDate.class, deals.toArray());
  }

  /**
   * 日闸（7.1 第 4 步、6.5）：按服务器日升序对 {@code day_gate} 行加共享锁读（「日闸」层，在客户行之后）；行不存在（预建失败）先建出"开放"再加锁读。
   * 规则 15 #13（crm-rule15-legacy#1）：以前在写明细时（读完成交、账号、方案之后）才锁日闸，快照早于加锁；现在事务开头锁完，写明细用锁住时读到的状态
   */
  private Map<LocalDate, String> lockGates(List<LocalDate> days) {
    Map<LocalDate, String> out = new HashMap<>();
    for (LocalDate day : new java.util.TreeSet<>(days)) {
      List<String> st = jdbc.queryForList("SELECT g.status FROM day_gate g WHERE g.server_day = ? FOR SHARE OF g", String.class, Date.valueOf(day));
      if (st.isEmpty()) {
        jdbc.update("INSERT INTO day_gate (server_day, status) VALUES (?, 'OPEN') ON DUPLICATE KEY UPDATE server_day = server_day", Date.valueOf(day));
        st = jdbc.queryForList("SELECT g.status FROM day_gate g WHERE g.server_day = ? FOR SHARE OF g", String.class, Date.valueOf(day));
      }
      out.put(day, st.get(0));
    }
    return out;
  }

  /** 这些成交涉及的客户号（按客户号升序；事务外普通读，调用方随后在事务第一句 {@link #lockCustomers}） */
  private List<Long> customersOf(List<Long> deals) {
    if (deals.isEmpty()) return List.of();
    String in = String.join(",", java.util.Collections.nCopies(deals.size(), "?"));
    return jdbc.queryForList("SELECT DISTINCT a.customer_id FROM deal_copy d JOIN mt_account a ON a.login = d.login"
        + " WHERE d.deal IN (" + in + ") AND a.customer_id IS NOT NULL ORDER BY a.customer_id", Long.class, deals.toArray());
  }

  /** 重新计算的结果（B191：每种都分得开，调用方不能把"没算"报成"算完"） */
  enum Recalc {
    /** 算完了，写了明细（进点的那天的日结单） */
    DONE,
    /** 算完了，但这笔按规则不写明细（不计佣、没有上级） */
    DONE_NO_ITEMS,
    /** 不在"跳过·数据不完整"（别人刚算过，或本来就不是跳过的） */
    NOT_SKIPPED,
    /** 数据还是不完整，仍标"跳过·数据不完整" */
    STILL_INCOMPLETE,
    /** 时钟告警暂停算佣（B147） */
    PAUSED_CLOCK,
    /** 锁冲突重试 {@link #LOCK_RETRIES} 次还不行，什么都没改 */
    BUSY
  }

  /**
   * 对"跳过·数据不完整"的成交重新计算（R-11-19、AC-11-64；FY-07 由接口判）。一个事务：先锁客户行（同算佣的锁顺序）→ 条件更新把状态从
   * SKIPPED_INCOMPLETE 改回待算（两人同时点，后到的等先到的提交后改 0 行 → {@link Recalc#NOT_SKIPPED}，只一组明细）→ 照常算，明细进点的那天的日结单。
   * 真的动了状态（{@link Recalc#DONE}、{@link Recalc#DONE_NO_ITEMS}、{@link Recalc#STILL_INCOMPLETE}）时在同一事务里调 inTx（写审计）。
   * 死锁 / 锁超时整个事务回滚后重试，还不行 {@link Recalc#BUSY}（状态没变）。没入库的成交抛 {@link IllegalArgumentException}。
   */
  Recalc recalc(long deal, java.util.function.Consumer<Recalc> inTx) {
    if (stateOf(deal).isEmpty()) throw new IllegalArgumentException("成交 " + deal + " 没入库");
    if (health.check().calcPaused()) return Recalc.PAUSED_CLOCK;
    LocalDate today = ServerTime.serverDay(effective.mt5Now());
    for (int i = 1; ; i++) {
      try {
        List<Long> customers = customersOf(List.of(deal));
        return tx.execute(s -> {
          Held sales = new Held(lockCustomers(customers), lockGates(List.of(today)));
          if (jdbc.update("UPDATE deal_calc SET calc_status = 'PENDING' WHERE deal = ? AND calc_status = 'SKIPPED_INCOMPLETE'", deal) == 0) return Recalc.NOT_SKIPPED;
          boolean wrote = calcInTx(deal, sales, today);
          String now = jdbc.queryForObject("SELECT calc_status FROM deal_calc WHERE deal = ?", String.class, deal);
          Recalc out = DealState.SKIPPED_INCOMPLETE.name().equals(now) ? Recalc.STILL_INCOMPLETE : wrote ? Recalc.DONE : Recalc.DONE_NO_ITEMS;
          inTx.accept(out); // 审计和重新计算同一事务（R-11-19"记审计"）
          return out;
        });
      } catch (PessimisticLockingFailureException e) {
        log.warn("重新计算成交 {} 锁冲突（第 {} 次）：{}", deal, i, e.getMessage());
        if (i >= LOCK_RETRIES) return Recalc.BUSY;
      }
    }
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

  /**
   * 在调用方的事务里算一笔；这次写了明细返回 true。不是待算（别人算过）返回 false、什么都不写。
   * intoDay 不为空（重新计算）时明细进这一天的日结单（R-11-19"进重新计算那天的日结单"，AC-11-64）；为空按日闸定（6.5、7.1 第 4 步）。
   */
  private boolean calcInTx(long dealNo, Held held, LocalDate intoDay) {
    if (jdbc.update("UPDATE deal_calc SET calc_status = 'CALCULATED' WHERE deal = ? AND calc_status = 'PENDING'", dealNo) == 0) return false;
    Deal d = jdbc.queryForObject("SELECT deal, login, time_utc, action, entry, symbol, symbol_group, volume_raw, volume_closed_raw, server_day FROM deal_copy WHERE deal = ?",
        (rs, i) -> new Deal(rs.getLong(1), rs.getLong(2), rs.getObject(3, LocalDateTime.class), rs.getInt(4), rs.getInt(5), rs.getString(6), rs.getString(7),
            rs.getLong(8), rs.getLong(9), rs.getObject(10, LocalDate.class)),
        dealNo);
    DealState state = decideAndWrite(d, held, intoDay);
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
  private record Decision(DealState state, Long customer, Long ib, String group, String[] cell, Long planVersion, Long chainVersion, List<Line> lines,
      boolean unconfigured, String whyZh, String whyEn) {
    static Decision of(DealState state, Long customer) {
      return new Decision(state, customer, null, null, null, null, null, null, false, null, null);
    }

    /** 数据不完整（R-11-19）：只带原因，提醒由写明细的 {@link #decideAndWrite} 发（{@link #decide} 只读、不发提醒，重算也走它） */
    static Decision incomplete(Long customer, long ib, String whyZh, String whyEn) {
      return new Decision(DealState.SKIPPED_INCOMPLETE, customer, ib, null, null, null, null, null, false, whyZh, whyEn);
    }
  }

  /** 6.1、6.4：定这笔的状态，要写的明细、业绩事件、统计都在这里写 */
  private DealState decideAndWrite(Deal d, Held held, LocalDate intoDay) {
    Map<Long, Long> salesOf = held.sales();
    Decision x = decide(d, CalcLookups.direct(jdbc));
    // 业绩"平仓"（7.7）：没有上级的客户也写；账号不归哪位客户（后台代客开户对不上）就没有业绩可记
    if (x.customer() != null) {
      long customer = x.customer();
      // 客户号是事务外看的：锁上之后账号的主人变了（等锁期间有人提交了换主人），这位客户没锁上 → 当锁冲突，整个事务回滚、重新看客户号再来（规则 15 #13）
      if (!salesOf.containsKey(customer)) {
        throw new org.springframework.dao.CannotAcquireLockException("成交 " + d.deal() + " 的客户 " + customer + " 没有在事务开头锁上（账号主人刚变），重来");
      }
      BigDecimal lots = BigDecimal.valueOf(d.qty()).divide(LOT).setScale(2, RoundingMode.HALF_UP);
      // B5-9：记给成交时刻所在分配段的销售和他当时的团队（PerfEvents#record 按事件时刻找段），迟到的成交也不记给"现在的销售"
      perf.record(PerfEvents.CLOSE, String.valueOf(d.deal()), customer, d.t().toInstant(ZoneOffset.UTC), lots);
    }
    // 有副作用的提醒都在 decide 外面（B5-5 合 #96：decide 是只读的，提佣核对"重算一遍"也调它，不能写 mt_alert / 发件箱）
    if (x.whyZh() != null) incomplete(d, x.ib(), x.whyZh(), x.whyEn());
    if (x.lines() != null) {
      writeItems(d, x.group(), x.cell(), x.planVersion(), x.chainVersion(), x.lines(), x.unconfigured(), intoDay, held.gates());
      if (x.unconfigured()) unconfiguredAlert(d, x.ib(), x.group(), x.cell());
    }
    return x.state();
  }

  /** 6.1、6.4 只读部分：按成交时刻找归属段、组段、链路额度版本、方案版本、格子，定出链上每人一条（不写、不锁）；查什么经 {@link CalcLookups}（写明细逐条查库，核对批量预读，B214） */
  private Decision decide(Deal d, CalcLookups q) {
    if (!d.counted()) return Decision.of(DealState.NOT_COUNTED, null);
    CalcLookups.Account a = q.account(d.login());
    if (a == null) return Decision.of(DealState.SKIPPED_NO_ACCOUNT, null);
    Long customer = a.customer();
    // 1. 归属段 → 上级 IB C（F8：没有段或段里上级为空 → 不返佣；F9：IB 本人的账号段里记的就是他的上级）
    Long attr = q.attrAt(d.login(), d.t());
    if (attr == null) return Decision.of(DealState.CALCULATED, customer);
    long c = attr;
    // 2. 组段（B183：所有账号都只按成交时刻所在的段，不再退回账号快照的组；没有段 = 数据不完整，提佣核对里算"无法核对"）
    String group = q.groupAt(d.login(), d.t());
    if (group == null) return Decision.incomplete(customer, c, "账号 " + d.login() + " 在成交时刻没有组变更段", "account " + d.login() + " has no group segment at the trade time");
    // 3. 链路额度版本（链底 = C）→ 人员快照
    Long chainVersion = q.chainAt(c, d.t());
    // 4、5. 方案绑定段 → 方案版本 → 格子（先单个产品、再产品组）
    Long planVersion = q.planVersionAt(c, d.t());
    String[] cell = planVersion == null ? null : cell(q, planVersion, group, d);
    List<Line> lines;
    boolean unconfigured;
    if (chainVersion != null) {
      Map<Long, BigDecimal> rates = cell == null ? Map.of() : q.rates(chainVersion, cell);
      unconfigured = rates.isEmpty();
      lines = new ArrayList<>();
      for (CalcLookups.Member m : q.members(chainVersion)) lines.add(new Line(m.layer(), m.ib(), rates.getOrDefault(m.ib(), BigDecimal.ZERO)));
      if (lines.isEmpty()) return Decision.incomplete(customer, c, "链路额度版本 " + chainVersion + " 里没有人员", "chain quota version " + chainVersion + " has no members");
    } else {
      // 6.4 第 7 步：连链路额度版本都没有 → 从 C 起按 ib_parent_log 在 t 时的上级一路往上，每人 0.00
      lines = parentsAt(q, c, d.t());
      if (lines == null) return Decision.incomplete(customer, c, "IB " + c + " 在成交时刻既没有链路额度版本、也找不全上级段",
          "IB " + c + " has neither a chain quota version nor a complete parent chain at the trade time");
      unconfigured = true;
    }
    return new Decision(DealState.CALCULATED, customer, c, group, cell, planVersion, chainVersion, lines, unconfigured, null, null);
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
    List<Deal> rows = jdbc.query(DEAL_SQL + " WHERE deal = ?", DEAL_ROW, dealNo);
    return recompute(rows.isEmpty() ? null : rows.get(0), dealNo, ibId, CalcLookups.direct(jdbc));
  }

  /**
   * 一批成交的"重算一遍"（提佣核对用，B214/B222）：和 {@link #recompute(long, long)} 逐笔结果相同（同一个 {@link #decide}），
   * 只是成交副本用 {@code IN} 读、版本和段落经 {@link CalcLookups#preloaded} 按键预读——2 万笔从约 20 万条 SQL 降到几百条。同样只普通读、不写不锁、不发提醒。
   * 每 1000 笔一条 SQL 只是限制 {@code IN} 的长度，不是分批算：一次核对的全部成交（核对上限 5 万笔，见 {@code CommissionWithdrawalReview.RECOMPUTE_MAX}）
   * 和预读的段落都同时放在内存里，算完随这次调用丢掉。
   * 返回值和 deals 一一对应（顺序相同；这个 IB 不该拿的是空）。
   */
  List<Optional<Recomputed>> recomputeAll(List<Long> deals, long ibId) {
    Map<Long, Deal> copy = new HashMap<>();
    List<Long> distinct = new ArrayList<>(new java.util.LinkedHashSet<>(deals));
    for (int i = 0; i < distinct.size(); i += 1000) {
      List<Long> part = distinct.subList(i, Math.min(distinct.size(), i + 1000));
      for (Deal d : jdbc.query(DEAL_SQL + " WHERE deal IN (" + String.join(",", java.util.Collections.nCopies(part.size(), "?")) + ")", DEAL_ROW, part.toArray())) {
        copy.put(d.deal(), d);
      }
    }
    CalcLookups q = CalcLookups.preloaded(jdbc);
    List<Optional<Recomputed>> out = new ArrayList<>(deals.size());
    for (long dealNo : deals) out.add(recompute(copy.get(dealNo), dealNo, ibId, q));
    return out;
  }

  private static final String DEAL_SQL = "SELECT deal, login, time_utc, action, entry, symbol, symbol_group, volume_raw, volume_closed_raw, server_day FROM deal_copy";
  private static final org.springframework.jdbc.core.RowMapper<Deal> DEAL_ROW = (rs, i) -> new Deal(rs.getLong(1), rs.getLong(2), rs.getObject(3, LocalDateTime.class),
      rs.getInt(4), rs.getInt(5), rs.getString(6), rs.getString(7), rs.getLong(8), rs.getLong(9), rs.getObject(10, LocalDate.class));

  private Optional<Recomputed> recompute(Deal d, long dealNo, long ibId, CalcLookups q) {
    if (d == null) return Optional.of(Recomputed.incomplete(dealNo, ibId));
    Decision x = decide(d, q);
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

  /**
   * 6.4 第 7 步：未配返佣的待办"同一链 × 格子只一条"、邮件一小时合并（经 {@link MtAlerts}，同一件事还开着不再写）。
   * 格子 = 方案里找到的那一格（格子在、链路额度没填）；方案里没有这一格时按"组 × 产品组"（产品组为空按单个产品），和找格子的顺序一致。
   */
  private void unconfiguredAlert(Deal d, long c, String group, String[] cell) {
    String sg = cell != null ? cell[1] : d.symbolGroup();
    String sym = cell != null ? cell[2] : (d.symbolGroup().isEmpty() ? d.symbol() : "");
    String what = group + " × " + (sym.isEmpty() ? sg : sym);
    alerts.raise(new MtAlerts.Alert(MtAlerts.Level.MEDIUM, ALERT_NORULE, key("CELL:" + c + ":" + group + ":" + sg + ":" + sym), "未配返佣：以 IB " + c + " 为链底 × " + what,
        "No rebate rule: chain with IB " + c + " at the bottom × " + what,
        "成交 " + d.deal() + "（账号 " + d.login() + "）落在「" + what + "」，以 IB " + c + " 为链底的这一格没配返佣（方案里没有这一格，或链路额度没填），链上每人写了 0.00「未配返佣」明细。"
            + "补配之后新成交按新格子算，之前的仍是 0（不补算）。同一链 × 格子在这条提醒处理前不再提醒。",
        "Deal " + d.deal() + " (account " + d.login() + ") falls in \"" + what + "\", which has no rebate rule for the chain with IB " + c + " at the bottom."
            + " Everyone on the chain got a 0.00 item. After you configure it, new trades use it; earlier ones stay 0. No more alerts for this chain and cell until this one is handled."));
  }

  /** R-11-19：定不出链上有谁 → 不写明细、标"跳过·数据不完整"、高级提醒（同一账号还开着不再提醒）；数据修好后运营点"重新计算" */
  private DealState incomplete(Deal d, long c, String whyZh, String whyEn) {
    alerts.raise(new MtAlerts.Alert(MtAlerts.Level.HIGH, ALERT_CALC, "INCOMPLETE:" + d.login(), "成交跳过·数据不完整：账号 " + d.login(),
        "Deal skipped, data incomplete: account " + d.login(),
        "成交 " + d.deal() + "（账号 " + d.login() + "，上级 IB " + c + "）算不了佣金：" + whyZh + "。这笔没写明细，标为「跳过·数据不完整」；"
            + "请把数据补好后到「佣金明细 › 跳过」对它点「重新计算」。这个账号在这条提醒处理前再有跳过的成交不再单独提醒。",
        "Deal " + d.deal() + " (account " + d.login() + ", parent IB " + c + ") cannot be calculated: " + whyEn + ". No items were written and it is marked"
            + " \"skipped, data incomplete\". Fix the data, then use \"Recalculate\" under Commission items › Skipped."));
    return DealState.SKIPPED_INCOMPLETE;
  }

  /** 提醒的键最多 160 个字符：太长的换成 SHA-256 */
  private static String key(String k) {
    if (k.length() <= 160) return k;
    try {
      byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(k.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      return k.substring(0, k.indexOf(':') + 1) + java.util.HexFormat.of().formatHex(h);
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** {组名, 产品组, 单个产品}；方案里没有这一格返回 null（未配返佣） */
  private static String[] cell(CalcLookups q, long planVersion, String group, Deal d) {
    if (q.has(planVersion, group, "", d.symbol())) return new String[] {group, "", d.symbol()};
    if (!d.symbolGroup().isEmpty() && q.has(planVersion, group, d.symbolGroup(), "")) return new String[] {group, d.symbolGroup(), ""};
    return null;
  }

  /** C 和它在 t 时的各级上级（顶级是第 1 层）；C 在 t 时没有上级段返回 null（数据不完整） */
  private static List<Line> parentsAt(CalcLookups q, long c, LocalDateTime t) {
    List<Long> path = new ArrayList<>();
    Long cur = c;
    while (cur != null) {
      if (path.contains(cur) || path.size() >= MAX_DEPTH) return null;
      path.add(cur);
      CalcLookups.Parent seg = q.parentAt(cur, t);
      if (seg == null) return null;
      cur = seg.parent();
    }
    List<Line> out = new ArrayList<>();
    for (int i = path.size() - 1; i >= 0; i--) out.add(new Line(path.size() - i, path.get(i), BigDecimal.ZERO));
    return out;
  }

  /** 链上每人一条明细（6.4 第 8 步：计佣量原值 × 每手额度 ÷ 10,000，最后一步 HALF_UP 到分）+ 统计 */
  private void writeItems(Deal d, String group, String[] cell, Long planVersion, Long chainVersion, List<Line> lines, boolean unconfigured, LocalDate intoDay,
      Map<LocalDate, String> gates) {
    LocalDate settleDay = settleDay(intoDay != null ? intoDay : d.serverDay(), gates);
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
   * 明细进哪一天（7.1 第 4 步、6.5）：成交所在服务器日的日闸开放 → 进这一天；结算中 / 已结 → 进写明细这一刻的服务器日（"发现那天"）。
   * 日闸状态用事务开头 {@link #lockGates} 锁住时读到的
   */
  private LocalDate settleDay(LocalDate day, Map<LocalDate, String> gates) {
    String st = gates.get(day);
    if (st == null) throw new IllegalStateException("服务器日 " + day + " 的日闸没有在事务开头锁上");
    if ("OPEN".equals(st)) return day;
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
