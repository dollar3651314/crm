package app.crm.rebate.internal;

import app.crm.common.time.ClockHealth;
import app.crm.common.time.EffectiveTime;
import app.crm.common.time.ServerTime;
import app.crm.mtsync.api.GatewayResult;
import app.crm.mtsync.api.MtGatewayClient;
import app.crm.rebate.api.CommissionCalcOps;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * 契约 E 证明用的最小实现（<b>不合并</b>，分支 {@code claude/dev-crm-b5-contract-e}）：只为让契约 E 的测试在 CI 上真跑一遍（任务书 -2"契约测试交出前的硬要求"）。
 * B5-2 外包照接口和任务书 -3 自己实现（业绩事件、统计、日闸、未配返佣按上级段写 0、夏令时分遍、性能都不在这里）。
 * "只能一个"靠条件更新抢这笔成交（{@code UPDATE … WHERE calc_status = 'PENDING'}，后来的等前一个提交后读到最新值、改 0 行）和明细唯一键，不用加锁读。
 */
@Service
class ProofCommissionCalc implements CommissionCalcOps {
  private static final Duration MARGIN = Duration.ofMinutes(2);
  private static final Duration BACK = Duration.ofMinutes(10);
  private static final BigDecimal LOT = BigDecimal.valueOf(10_000);

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final MtGatewayClient gateway;
  private final EffectiveTime effective;
  private final ClockHealth health;
  private final CalcLease lease;
  private final ObjectProvider<AfterDealHook> hooks;

  ProofCommissionCalc(JdbcTemplate jdbc, PlatformTransactionManager txm, MtGatewayClient gateway, EffectiveTime effective, ClockHealth health, CalcLease lease,
      ObjectProvider<AfterDealHook> hooks) {
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(txm);
    this.gateway = gateway;
    this.effective = effective;
    this.health = health;
    this.lease = lease;
    this.hooks = hooks;
  }

  @Override
  public Round runRound() {
    if (health.check().calcPaused()) return new Round(Outcome.PAUSED_CLOCK, 0, 0);
    String owner = UUID.randomUUID().toString();
    if (!lease.acquire(owner)) return new Round(Outcome.BUSY, 0, 0);
    try {
      Instant end = effective.mt5Now().truncatedTo(ChronoUnit.SECONDS).minus(MARGIN);
      List<LocalDateTime> cur = jdbc.queryForList("SELECT cursor_utc FROM pull_cursor WHERE id = 1", LocalDateTime.class);
      Instant from = (cur.isEmpty() ? end : cur.get(0).toInstant(ZoneOffset.UTC)).minus(BACK);
      int pulled = from.isAfter(end) ? 0 : pullRange(from, end);
      int calculated = calcUpTo(end);
      if (cur.isEmpty()) jdbc.update("INSERT INTO pull_cursor (id, cursor_utc) VALUES (1, ?)", utc(end));
      else jdbc.update("UPDATE pull_cursor SET cursor_utc = ? WHERE id = 1 AND cursor_utc < ?", utc(end), utc(end));
      return new Round(Outcome.DONE, pulled, calculated);
    } finally {
      lease.release(owner);
    }
  }

  @Override
  public Round pull(Instant fromUtc, Instant toUtc) {
    String owner = UUID.randomUUID().toString();
    if (!lease.acquire(owner)) return new Round(Outcome.BUSY, 0, 0);
    try {
      return new Round(Outcome.DONE, pullRange(fromUtc, toUtc), 0);
    } finally {
      lease.release(owner);
    }
  }

  @Override
  public boolean calcDeal(long deal) {
    if (stateOf(deal).isEmpty()) throw new IllegalArgumentException("成交 " + deal + " 没入库");
    return Boolean.TRUE.equals(tx.execute(s -> calcInTx(deal)));
  }

  @Override
  public Optional<DealState> stateOf(long deal) {
    return jdbc.queryForList("SELECT calc_status FROM deal_copy WHERE deal = ?", String.class, deal).stream().findFirst().map(DealState::valueOf);
  }

  @Override
  public List<Item> itemsOf(long deal) {
    return jdbc.query("SELECT deal, login, ib_id, chain_version_id, amount, status, server_day FROM commission_item WHERE deal = ? ORDER BY ib_id",
        (rs, i) -> new Item(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getObject(4) == null ? null : rs.getLong(4), rs.getBigDecimal(5), rs.getString(6),
            rs.getDate(7).toLocalDate()),
        deal);
  }

  // ------------------------------------------------------------------ 拉取

  private int pullRange(Instant fromUtc, Instant toUtc) {
    long from = ServerTime.toMt5Seconds(fromUtc);
    long to = ServerTime.toMt5Seconds(toUtc);
    Map<String, String> groups = new HashMap<>();
    int inserted = 0;
    while (true) {
      GatewayResult r = gateway.call("deal/get_batch", Map.of("group", "*", "from", from, "to", to));
      if (!r.done() || r.answer() == null) throw new IllegalStateException("deal/get_batch 没有成功返回：" + r.outcome());
      long last = from;
      int n = 0;
      for (JsonNode d : r.answer()) {
        n++;
        last = d.path("Time").asLong();
        String symbol = d.path("Symbol").asString("");
        String group = groups.computeIfAbsent(symbol, this::symbolGroup);
        Instant t = ServerTime.toUtc(ServerTime.fromMt5Seconds(last), ServerTime.Pass.FIRST);
        inserted += jdbc.update("INSERT IGNORE INTO deal_copy (deal, login, time_utc, action, entry, symbol, symbol_group, volume_raw, volume_closed_raw, calc_status)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING')", d.path("Deal").asLong(), d.path("Login").asLong(), utc(t), d.path("Action").asInt(),
            d.path("Entry").asInt(), symbol, group, d.path("Volume").asLong(), d.path("VolumeClosed").asLong());
      }
      if (n < 1000) return inserted;
      if (last == from) throw new IllegalStateException("同一秒超过 1000 笔成交，挪不动时间起点");
      from = last;
    }
  }

  private String symbolGroup(String symbol) {
    List<String> p = jdbc.queryForList("SELECT path FROM mt_symbol WHERE symbol = ?", String.class, symbol);
    if (p.isEmpty() || p.get(0) == null) return "";
    int i = p.get(0).lastIndexOf('\\');
    return i < 0 ? "" : p.get(0).substring(0, i);
  }

  // ------------------------------------------------------------------ 算佣

  private int calcUpTo(Instant end) {
    int total = 0;
    while (true) {
      List<Long> ids = jdbc.queryForList("SELECT deal FROM deal_copy WHERE calc_status = 'PENDING' AND time_utc <= ? ORDER BY time_utc, deal LIMIT " + BATCH,
          Long.class, utc(end));
      if (ids.isEmpty()) return total;
      tx.executeWithoutResult(s -> {
        for (long id : ids) calcInTx(id);
      });
      total += ids.size();
      if (ids.size() < BATCH) return total;
    }
  }

  private record Deal(long login, LocalDateTime t, int action, int entry, String symbol, String symbolGroup, long volume, long volumeClosed) {}

  /** 在调用方的事务里算一笔；这次写了明细返回 true */
  private boolean calcInTx(long dealNo) {
    Deal d = jdbc.queryForObject("SELECT login, time_utc, action, entry, symbol, symbol_group, volume_raw, volume_closed_raw FROM deal_copy WHERE deal = ?",
        (rs, i) -> new Deal(rs.getLong(1), rs.getObject(2, LocalDateTime.class), rs.getInt(3), rs.getInt(4), rs.getString(5), rs.getString(6), rs.getLong(7),
            rs.getLong(8)),
        dealNo);
    if (jdbc.update("UPDATE deal_copy SET calc_status = 'CALCULATED' WHERE deal = ? AND calc_status = 'PENDING'", dealNo) == 0) return false;
    DealState state = DealState.CALCULATED;
    int wrote = 0;
    if ((d.action() != 0 && d.action() != 1) || d.entry() < 1 || d.entry() > 3) {
      state = DealState.NOT_COUNTED;
    } else if (jdbc.queryForObject("SELECT COUNT(*) FROM mt_account WHERE login = ?", Long.class, d.login()) == 0) {
      state = DealState.SKIPPED_NO_ACCOUNT;
    } else {
      List<Long> attr = jdbc.query("SELECT ib_id FROM account_attr_log WHERE login = ? AND (effective_from_mt5_utc IS NULL OR effective_from_mt5_utc <= ?)"
          + " AND (effective_to_mt5_utc IS NULL OR effective_to_mt5_utc > ?) ORDER BY id DESC LIMIT 1", (rs, i) -> rs.getObject(1) == null ? null : rs.getLong(1),
          d.login(), d.t(), d.t());
      if (!attr.isEmpty() && attr.get(0) != null) {
        long ib = attr.get(0);
        List<String> group = jdbc.queryForList("SELECT group_name FROM account_group_log WHERE login = ? AND (effective_from_mt5_utc IS NULL OR effective_from_mt5_utc <= ?)"
            + " AND (effective_to_mt5_utc IS NULL OR effective_to_mt5_utc > ?) ORDER BY id DESC LIMIT 1", String.class, d.login(), d.t(), d.t());
        List<Long> chain = jdbc.queryForList("SELECT id FROM chain_quota_version WHERE bottom_ib_id = ? AND status IN ('ACTIVE', 'SUPERSEDED')"
            + " AND effective_from_mt5_utc <= ? AND (effective_to_mt5_utc IS NULL OR effective_to_mt5_utc > ?) ORDER BY version_no DESC LIMIT 1", Long.class, ib, d.t(), d.t());
        if (group.isEmpty() || chain.isEmpty()) {
          state = DealState.SKIPPED_INCOMPLETE;
        } else {
          wrote = writeItems(dealNo, d, ib, group.get(0), chain.get(0));
        }
      }
    }
    if (state != DealState.CALCULATED) jdbc.update("UPDATE deal_copy SET calc_status = ? WHERE deal = ?", state.name(), dealNo);
    AfterDealHook hook = hooks.getIfAvailable();
    if (hook != null) hook.afterDeal(dealNo);
    return wrote > 0;
  }

  private int writeItems(long dealNo, Deal d, long bottom, String group, long chainVersion) {
    List<Long> members = jdbc.queryForList("SELECT ib_id FROM chain_quota_member WHERE chain_version_id = ? ORDER BY layer", Long.class, chainVersion);
    String[] cell = cell(bottom, d, group);
    Map<Long, BigDecimal> rates = new HashMap<>();
    if (cell != null) {
      jdbc.query("SELECT ib_id, rate_per_lot FROM chain_quota WHERE chain_version_id = ? AND group_name = ? AND symbol_group = ? AND symbol = ?",
          rs -> {
            rates.put(rs.getLong(1), rs.getBigDecimal(2));
          }, chainVersion, cell[0], cell[1], cell[2]);
    }
    long qty = d.entry() == 2 ? d.volumeClosed() : d.volume();
    Date day = Date.valueOf(ServerTime.serverDay(d.t().toInstant(ZoneOffset.UTC)));
    for (long ib : members) {
      BigDecimal amount = BigDecimal.valueOf(qty).multiply(rates.getOrDefault(ib, BigDecimal.ZERO)).divide(LOT).setScale(2, RoundingMode.HALF_UP);
      jdbc.update("INSERT INTO commission_item (deal, ib_id, login, chain_version_id, amount, status, server_day) VALUES (?, ?, ?, ?, ?, ?, ?)", dealNo, ib, d.login(),
          chainVersion, amount, ITEM_PENDING, day);
    }
    return members.size();
  }

  /** 这笔落在方案的哪一格：先单个产品、再产品组；没有返回 null（未配返佣，写 0.00） */
  private String[] cell(long bottom, Deal d, String group) {
    List<Long> plan = jdbc.queryForList("SELECT plan_id FROM ib_plan_binding WHERE ib_id = ? AND effective_from_mt5_utc <= ?"
        + " AND (effective_to_mt5_utc IS NULL OR effective_to_mt5_utc > ?) ORDER BY id DESC LIMIT 1", Long.class, bottom, d.t(), d.t());
    if (plan.isEmpty()) return null;
    List<Long> pv = jdbc.queryForList("SELECT id FROM plan_version WHERE plan_id = ? AND status IN ('ACTIVE', 'SUPERSEDED') AND effective_from_mt5_utc <= ?"
        + " AND (effective_to_mt5_utc IS NULL OR effective_to_mt5_utc > ?) ORDER BY version_no DESC LIMIT 1", Long.class, plan.get(0), d.t(), d.t());
    if (pv.isEmpty()) return null;
    if (count(pv.get(0), group, "", d.symbol()) > 0) return new String[] {group, "", d.symbol()};
    if (!d.symbolGroup().isEmpty() && count(pv.get(0), group, d.symbolGroup(), "") > 0) return new String[] {group, d.symbolGroup(), ""};
    return null;
  }

  private long count(long planVersion, String group, String symbolGroup, String symbol) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM plan_rule WHERE plan_version_id = ? AND group_name = ? AND symbol_group = ? AND symbol = ?", Long.class, planVersion,
        group, symbolGroup, symbol);
  }

  private static LocalDateTime utc(Instant t) {
    return LocalDateTime.ofInstant(t, ZoneOffset.UTC);
  }
}
