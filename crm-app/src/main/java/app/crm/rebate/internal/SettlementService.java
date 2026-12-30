package app.crm.rebate.internal;

import app.crm.admin.api.StaffDirectory;
import app.crm.common.audit.Audit;
import app.crm.common.docno.DocNoAllocator;
import app.crm.common.time.ClockHealth;
import app.crm.common.time.EffectiveTime;
import app.crm.common.time.ServerTime;
import app.crm.customer.api.Customers;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxType;
import app.crm.funds.api.NewFundTx;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import app.crm.ib.api.IbTrees;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.Notices;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import app.crm.rebate.api.CommissionCalcOps;
import app.crm.rebate.api.SettlementOps;
import app.crm.risk.api.Restrictions;
import java.math.BigDecimal;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 日结与佣金入账（第 5 批 B5-3，契约 F {@link SettlementOps}；技术方案 7.1 第 1～9 步）。
 *
 * <p>本类用到 {@link EffectiveTime}，受 B152 {@code arch/EffectiveTimeOnlyTest} 管：不自己取时间，"现在"只用 {@link EffectiveTime#mt5Now()}（日结时刻也记它）。
 * 钱只经 {@link WalletOps}，资金单只经 {@link FundTxService#createInTx}；锁顺序：客户行（{@link Customers#lockForUpdate}）→ 钱包（{@code credit} 自己锁），
 * 日结单 {@code settlement} 只插不加锁读（B5-8 解冻入账再按「日结单」层锁）。
 */
@Service
class SettlementService implements SettlementOps {
  private static final Logger log = LoggerFactory.getLogger(SettlementService.class);
  /** 定时：服务器时间几点起结前一天（R-11-04） */
  static final LocalTime DUE_AT = LocalTime.of(0, 20);
  /** E-45 发给有这个权限点的员工（佣金明细、日结单查看 = 运营、财务） */
  static final String LATE_NOTICE_PERM = "FY-05";
  static final String LATE_EVENT = "E-45";
  /** 结完一遍还有待结算明细（漏入账）的高级提醒：员工站内信事件号（说明书 32 没有这一条，编号是我方定的【推断】） */
  static final String STUCK_EVENT = "RB-STUCK";

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final CommissionCalcService calc;
  private final EffectiveTime effective;
  private final ClockHealth health;
  private final IbTrees trees;
  private final Customers customers;
  private final Wallets wallets;
  private final WalletOps walletOps;
  private final FundTxService funds;
  private final DocNoAllocator docNo;
  private final Restrictions restrictions;
  private final TemplateMailer mailer;
  private final Notices notices;
  private final StaffDirectory staff;
  private final ObjectProvider<AfterIbHook> hooks;

  SettlementService(JdbcTemplate jdbc, PlatformTransactionManager txm, CommissionCalcService calc, EffectiveTime effective, ClockHealth health, IbTrees trees,
      Customers customers, Wallets wallets, WalletOps walletOps, FundTxService funds, DocNoAllocator docNo, Restrictions restrictions, TemplateMailer mailer,
      Notices notices, StaffDirectory staff, ObjectProvider<AfterIbHook> hooks) {
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(txm);
    this.calc = calc;
    this.effective = effective;
    this.health = health;
    this.trees = trees;
    this.customers = customers;
    this.wallets = wallets;
    this.walletOps = walletOps;
    this.funds = funds;
    this.docNo = docNo;
    this.restrictions = restrictions;
    this.mailer = mailer;
    this.notices = notices;
    this.staff = staff;
    this.hooks = hooks;
  }

  // ------------------------------------------------------------------ 定时

  @Override
  public List<Run> runDue() {
    Instant now = effective.mt5Now();
    LocalDateTime wall = ServerTime.toWall(now);
    LocalDate today = wall.toLocalDate();
    // 7.1 第 4 步：预建今天、明天的日闸（"开放"），算佣写明细时总有行可锁
    ensureGate(today);
    ensureGate(today.plusDays(1));
    List<Run> out = new ArrayList<>();
    // 早于今天、还没关的日闸全部补结（不设回看窗口：手动补拉很久以前的成交会建一个很早的开放日闸，不结就漏入账）
    for (LocalDate day : jdbc.queryForList("SELECT server_day FROM day_gate WHERE status <> 'CLOSED' AND server_day < ? ORDER BY server_day", LocalDate.class,
        Date.valueOf(today))) {
      // 前一天要到服务器 00:20 才结；更早的（停机、等算完）随时补结
      if (day.equals(today.minusDays(1)) && wall.toLocalTime().isBefore(DUE_AT)) {
        out.add(new Run(Outcome.NOT_DUE, day, 0, 0));
        continue;
      }
      try {
        out.add(settle(day));
      } catch (RuntimeException e) {
        log.error("日结 {} 这一轮失败（下一分钟重跑，已结的 IB 撞唯一键跳过）：{}", day, e.toString(), e);
      }
    }
    return out;
  }

  @Override
  public void prepareGates() {
    LocalDate today = ServerTime.toWall(effective.mt5Now()).toLocalDate();
    ensureGate(today);
    ensureGate(today.plusDays(1));
  }

  @Override
  public List<LocalDate> openDaysBefore(LocalDate before) {
    return jdbc.queryForList("SELECT server_day FROM day_gate WHERE status <> 'CLOSED' AND server_day < ? ORDER BY server_day", LocalDate.class, Date.valueOf(before));
  }

  @Override
  public Run settle(LocalDate day) {
    Run r = refill(day);
    if (r.outcome() != Outcome.DONE) return r;
    return closeAndSettle(day);
  }

  // ------------------------------------------------------------------ 第 1 步：整天补拉、等算完

  @Override
  public Run refill(LocalDate day) {
    if (!ended(day)) return new Run(Outcome.NOT_DUE, day, 0, 0);
    if (!"OPEN".equals(ensureGate(day))) return new Run(Outcome.DONE, day, 0, 0);
    if (health.check().calcPaused()) return new Run(Outcome.PAUSED_CLOCK, day, 0, 0);
    ensureRun(day);
    Integer done = jdbc.queryForObject("SELECT COUNT(*) FROM settle_run WHERE server_day = ? AND refill_done_utc IS NOT NULL", Integer.class, Date.valueOf(day));
    // V47 之前记的补拉没有类型、金额、备注（action 为空），对账用不了：重拉一遍（入库按 deal 号去重，补漏不会多算）
    Integer legacy = jdbc.queryForObject("SELECT COUNT(*) FROM refill_seen WHERE server_day = ? AND action IS NULL", Integer.class, Date.valueOf(day));
    if (done == null || done == 0 || (legacy != null && legacy > 0)) {
      // 墙上整天 [D 00:00, D+1 00:00)，两头都含的接口取到 D+1 00:00 前一秒；夏令时结束那天 25 小时，墙上 08 点那一小时两遍都在这个范围里（10.4 第 6 条）
      CommissionCalcService.Refill f = calc.pullDay(ServerTime.dayStartUtc(day), ServerTime.dayEndUtc(day).minusSeconds(1),
          d -> seen(day, d));
      if (f.outcome() != CommissionCalcOps.Outcome.DONE) return new Run(Outcome.BUSY, day, 0, 0);
      jdbc.update("UPDATE settle_run SET refill_deals = ?, refill_pages = ?, refill_last_partial = ?, missing_deals = ?, refill_done_utc = ? WHERE server_day = ?",
          f.deals(), f.pages(), f.lastPartial(), f.inserted(), utc(effective.mt5Now()), Date.valueOf(day));
      if (f.inserted() > 0) log.warn("整天补拉 {}：MT5 有、crm 之前没拉到的成交 {} 笔，已入库", day, f.inserted());
    }
    // 补漏的照 B5-2 算掉：跑一轮（判时钟、拿租约）；D 日还有待算就等下一分钟（7.1 第 3 步，暂停解除后自动接着跑）
    CommissionCalcOps.Round round = calc.runRound();
    if (round.outcome() == CommissionCalcOps.Outcome.PAUSED_CLOCK) return new Run(Outcome.PAUSED_CLOCK, day, 0, 0);
    // 处理状态在 deal_calc（#94 起 deal_copy 只追加）；按 D 日的 UTC 区间 [00:00, 次日 00:00) 数待算（time_utc 精确到秒）
    Integer pending = jdbc.queryForObject("SELECT COUNT(*) FROM deal_calc WHERE calc_status = 'PENDING' AND time_utc >= ? AND time_utc < ?", Integer.class,
        utc(ServerTime.dayStartUtc(day)), utc(ServerTime.dayEndUtc(day)));
    if (pending != null && pending > 0) return new Run(round.outcome() == CommissionCalcOps.Outcome.BUSY ? Outcome.BUSY : Outcome.WAITING_CALC, day, 0, 0);
    return new Run(Outcome.DONE, day, 0, 0);
  }

  /**
   * 整天补拉见到的一笔记进 {@code refill_seen}（B6-2：对账把这张表当"MT5 这一天有什么"，所以登录号、类型、成交量、金额原文、备注都记下）。
   * 分页挪时间起点时同一笔会出现两次、中途失败重拉也会再见到：按 (server_day, deal) 覆盖成最新的回包。
   */
  private void seen(LocalDate day, tools.jackson.databind.JsonNode d) {
    String comment = d.path("Comment").asString("");
    if (comment.length() > 64) comment = comment.substring(0, 64);
    // 数字原样转成十进制文本（不经 double 再格式化：100.001 记 "100.001"，对账按到分四舍五入）
    tools.jackson.databind.JsonNode p = d.path("Profit");
    String profit = p.isNumber() ? p.decimalValue().toPlainString() : p.asString("");
    if (profit.length() > 64) profit = profit.substring(0, 64);
    jdbc.update("INSERT INTO refill_seen (server_day, deal, login, action, volume_raw, profit_raw, comment) VALUES (?, ?, ?, ?, ?, ?, ?) AS n"
        + " ON DUPLICATE KEY UPDATE login = n.login, action = n.action, volume_raw = n.volume_raw, profit_raw = n.profit_raw, comment = n.comment",
        Date.valueOf(day), d.path("Deal").asLong(), d.path("Login").asLong(), d.path("Action").asInt(), d.path("Volume").asLong(), profit, comment);
  }

  // ------------------------------------------------------------------ 第 2 步：关闸、逐个 IB 结

  @Override
  public Run closeAndSettle(LocalDate day) {
    if (!ended(day)) return new Run(Outcome.NOT_DUE, day, 0, 0);
    ensureGate(day);
    ensureRun(day);
    // 关闸：条件更新要等手上对这一行 FOR SHARE 的算佣事务提交（7.1 第 4 步）；之后再算到的 D 日成交进发现那天
    jdbc.update("UPDATE day_gate SET status = 'CLOSING' WHERE server_day = ? AND status = 'OPEN'", Date.valueOf(day));
    int settled = 0;
    for (long ib : jdbc.queryForList("SELECT DISTINCT ib_id FROM commission_item WHERE settle_day = ? AND status = ? ORDER BY ib_id", Long.class,
        Date.valueOf(day), CommissionCalcOps.ITEM_PENDING)) {
      Optional<Settlement> s;
      try {
        s = settleIb(ib, day);
      } catch (RuntimeException e) {
        // 这个 IB 没结成（不是"已经结过"）：记下来，别的 IB 照常结；下面的核对会拦住关闸
        log.error("日结 {}：IB {} 没结成（明细留在待结算，闸不关）：{}", day, ib, e.toString(), e);
        continue;
      }
      if (s.isEmpty()) continue;
      settled++;
      if (CREDITED.equals(s.get().status()) && s.get().amount().signum() > 0) notifySettled(s.get());
    }
    // 关之前核对：D 日不能还有待结算明细（漏入账）。有就不关（停在 CLOSING，下一分钟重试）、发高级提醒
    List<Long> left = jdbc.queryForList("SELECT DISTINCT ib_id FROM commission_item WHERE settle_day = ? AND status = ? ORDER BY ib_id", Long.class,
        Date.valueOf(day), CommissionCalcOps.ITEM_PENDING);
    if (!left.isEmpty()) {
      log.error("日结 {}：结完一遍还有 {} 个 IB 的明细待结算 {}，闸不关、已发高级提醒", day, left.size(), left);
      notifyStuck(day, left);
      return new Run(Outcome.UNSETTLED, day, settled, 0);
    }
    jdbc.update("UPDATE day_gate SET status = 'CLOSED' WHERE server_day = ? AND status = 'CLOSING'", Date.valueOf(day));
    Map<String, Object> agg = jdbc.queryForMap("SELECT COUNT(*) AS n, COALESCE(SUM(amount), 0) AS amount FROM settlement WHERE server_day = ?", Date.valueOf(day));
    Integer late = jdbc.queryForObject("SELECT COUNT(DISTINCT deal) FROM commission_item WHERE settle_day = ? AND server_day < settle_day", Integer.class, Date.valueOf(day));
    int lateDeals = late == null ? 0 : late;
    boolean first = jdbc.update("UPDATE settle_run SET settled_ibs = ?, settled_amount = ?, late_deals = ?, done_utc = ? WHERE server_day = ? AND done_utc IS NULL",
        ((Number) agg.get("n")).intValue(), agg.get("amount"), lateDeals, utc(effective.mt5Now()), Date.valueOf(day)) == 1;
    if (!first) {
      jdbc.update("UPDATE settle_run SET settled_ibs = ?, settled_amount = ?, late_deals = ? WHERE server_day = ?", ((Number) agg.get("n")).intValue(), agg.get("amount"),
          lateDeals, Date.valueOf(day));
    }
    if (lateDeals > 0) notifyLate(day, lateDeals);
    return new Run(Outcome.DONE, day, settled, lateDeals);
  }

  /**
   * 一个 IB 一个事务（7.1 第 5 步）；这次新出了日结单返回它；确认这个 IB 这天的日结单已经在库里（别的一轮结过）才返回空，
   * 别的情况（IB 不在树里、撞了别的唯一键、入账出错）一律抛出，由调用方记下、拦住关闸。
   * IB → 客户号、单号都在事务外拿（不可变 / 号可以有空洞），事务里第一件事锁客户行，之后的普通读（冻没冻）快照晚于加锁。
   */
  private Optional<Settlement> settleIb(long ib, LocalDate day) {
    IbTrees.Node node = trees.node(ib);
    if (node == null) throw new IllegalStateException("明细里的 IB " + ib + " 不在 IB 树里");
    long customer = node.customerId();
    BigDecimal before = jdbc.queryForObject("SELECT COALESCE(SUM(amount), 0) FROM commission_item WHERE ib_id = ? AND settle_day = ? AND status = ?", BigDecimal.class,
        ib, Date.valueOf(day), CommissionCalcOps.ITEM_PENDING);
    String no = before != null && before.signum() > 0 ? docNo.next(FundTxType.COMMISSION_IN.docNoType(), ServerTime.serverDay(effective.mt5Now())) : null;
    LocalDateTime at = utc(effective.mt5Now());
    // 钱包在日结事务之前建好、每句单独提交（crm-wallet-odku-deadlock#1，同入金回调：事务里 ODKU 撞已有钱包会在钱包主键 supremum 上留锁，
    // 和别的事务的第二句 ODKU 互等 → 1213）；事务里入账时钱包不在，credit 锁钱包报 404 WALLET_NOT_FOUND
    wallets.ensureBoth(customer);
    try {
      return Optional.ofNullable(tx.execute(s -> settleIbInTx(ib, customer, day, no, at)));
    } catch (DuplicateKeyException e) {
      // 只有 settlement (ib_id, server_day) 这一行真的在了才算"已经结过"；撞的是别的唯一键（资金单号等）照样抛
      Integer had = jdbc.queryForObject("SELECT COUNT(*) FROM settlement WHERE ib_id = ? AND server_day = ?", Integer.class, ib, Date.valueOf(day));
      if (had != null && had > 0) return Optional.empty();
      throw e;
    }
  }

  /**
   * 这张日结单的明细汇总（规则 15 #14）：加锁读（「佣金明细」层，日闸之后、资金单之前）。这些行本事务刚 UPDATE 过、已经拿着排他锁，FOR SHARE 只多出这段索引尾部的间隙锁；
   * 必须带上 ib_id、settle_day、status 并 FORCE INDEX 走 {@code idx_commission_item_ib_settle}（settlement_id 没有索引，只按它筛会扫全表、锁全表；不强制时优化器实测选了 idx_commission_item_ib_day，会锁这个 IB 所有日子的明细；SettlementContractTest#settleSumUsesIbSettleIndex 用 EXPLAIN 守）
   */
  static final String SUM_SQL = "SELECT COUNT(*) AS items, COUNT(DISTINCT i.deal) AS deals, COALESCE(SUM(i.volume_raw), 0) AS vol, COALESCE(SUM(i.amount), 0) AS amount,"
      + " COUNT(DISTINCT CASE WHEN i.server_day < i.settle_day THEN i.deal END) AS late_deals FROM commission_item i FORCE INDEX (idx_commission_item_ib_settle)"
      + " WHERE i.ib_id = ? AND i.settle_day = ? AND i.status = ? AND i.settlement_id = ? FOR SHARE OF i";

  /**
   * 把这个 IB 这一天待结的明细标成已结、记上日结单号（「佣金明细」层的写）。FORCE INDEX 走 {@code idx_commission_item_ib_settle}，只锁这个 IB 这一天的明细，
   * 不按优化器可能选的 idx_commission_item_ib_day 锁他所有日子的明细（#191 审查 🟡3；SettlementContractTest#settleSumUsesIbSettleIndex 用 EXPLAIN 守）
   */
  static final String SETTLE_ITEMS_SQL = "UPDATE commission_item FORCE INDEX (idx_commission_item_ib_settle) SET status = ?, settlement_id = ?"
      + " WHERE ib_id = ? AND settle_day = ? AND status = ?";

  private Settlement settleIbInTx(long ib, long customer, LocalDate day, String no, LocalDateTime at) {
    customers.lockForUpdate(customer);
    // 规则 15 #14（crm-rule15-legacy#1）：事务里只用加锁读，快照定在全部加锁之后。冻没冻在锁客户行后马上加锁读（「客户限制」层紧跟客户行；
    // F18：冻结 / 解冻、风控加限制同样先锁客户行，所以和这里排队）
    boolean frozen = restrictions.activeLocked(customer, Restrictions.COMMISSION_FREEZE);
    jdbc.update("INSERT INTO settlement (ib_id, customer_id, server_day, status, item_count, deal_count, volume_raw, amount, settled_at_utc) VALUES (?, ?, ?, ?, 0, 0, 0, 0.00, ?)",
        ib, customer, Date.valueOf(day), CREDITED, at);
    long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    jdbc.update(SETTLE_ITEMS_SQL, ITEM_SETTLED, id, ib, Date.valueOf(day), CommissionCalcOps.ITEM_PENDING);
    Map<String, Object> a = jdbc.queryForMap(SUM_SQL, ib, Date.valueOf(day), ITEM_SETTLED, id);
    // 钱包已在事务外建好（crm-wallet-odku-deadlock#1；#191 审查 🟡2 时它在这里、排在明细之后）
    BigDecimal amount = ((BigDecimal) a.get("amount")).setScale(2);
    String status = CREDITED;
    Long fundTx = null;
    BigDecimal repaid = BigDecimal.ZERO.setScale(2);
    LocalDateTime credited = null;
    if (frozen) {
      status = FROZEN;
    } else if (amount.signum() > 0) {
      FundTx f = funds.createInTx(NewFundTx.of(FundTxType.COMMISSION_IN).customer(customer).amount(amount).walletKind(Wallets.COMMISSION).actor(Audit.Actor.system())
          .reason("日结 " + day + " 佣金入账").source("SETTLEMENT").txNo(no));
      fundTx = f.id();
      repaid = walletOps.credit(customer, Wallets.COMMISSION, amount, f.id()).repaid();
      credited = at;
    } else {
      credited = at;
    }
    jdbc.update("UPDATE settlement SET status = ?, item_count = ?, deal_count = ?, volume_raw = ?, amount = ?, late_deal_count = ?, fund_tx_id = ?, repaid = ?,"
        + " credited_at_utc = ? WHERE id = ?", status, ((Number) a.get("items")).intValue(), ((Number) a.get("deals")).intValue(), ((Number) a.get("vol")).longValue(), amount,
        ((Number) a.get("late_deals")).intValue(), fundTx, repaid, credited, id);
    AfterIbHook hook = hooks.getIfAvailable();
    if (hook != null) hook.afterIb(ib);
    return new Settlement(id, ib, customer, day, status, ((Number) a.get("items")).intValue(), ((Number) a.get("deals")).intValue(), ((Number) a.get("vol")).longValue(),
        amount, ((Number) a.get("late_deals")).intValue(), fundTx);
  }

  // ------------------------------------------------------------------ 通知（提交之后发，发不出只记日志）

  /** E-28：IB 站内信 + 邮件"日结完成"（0.00、已冻结不发，S-Q36） */
  private void notifySettled(Settlement s) {
    try {
      String amount = s.amount().toPlainString();
      // 每个 IB 的结算事务提交之后在事务外发：站内信自己开事务、先锁客户行（规则 15 #11，Customers#inOwnTxLocked）
      customers.inOwnTxLocked(s.customerId(), () -> customers.addNotice(s.customerId(), "E-28", "日结完成", "Daily settlement completed", "你 " + s.serverDay() + "（服务器日）的佣金 " + amount + " USDT 已结算进佣金钱包。",
          "Your commission of " + amount + " USDT for " + s.serverDay() + " (server day) has been credited to your commission wallet."));
      mailer.send(TemplateKey.CUST_COMMISSION_SETTLED, customers.get(s.customerId()).email(), MailVars.of().put("amount", amount).put("day", s.serverDay().toString()));
    } catch (RuntimeException e) {
      log.warn("日结完成通知没发出去：IB {} {}", s.ibId(), s.serverDay(), e);
    }
  }

  /** E-45：运营"迟到成交 N 笔，已记进 x 日"（P19 ①）；同一天同一人只一条（sourceKey） */
  /** 漏入账高级提醒：给有 FY-05 的员工各一条站内信，同一天同一人只一条（每分钟重试不刷屏） */
  private void notifyStuck(LocalDate day, List<Long> ibs) {
    for (long id : staff.activeWithPerm(LATE_NOTICE_PERM)) {
      try {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("count", String.valueOf(ibs.size()));
        p.put("day", day.toString());
        notices.add(id, "REBATE", STUCK_EVENT, p, "settle_run", day.toString(), STUCK_EVENT + ":" + day + ":" + id);
      } catch (RuntimeException e) {
        log.warn("漏入账提醒没写进员工 {} 的站内信", id, e);
      }
    }
  }

  private void notifyLate(LocalDate day, int n) {
    for (long id : staff.activeWithPerm(LATE_NOTICE_PERM)) {
      try {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("count", String.valueOf(n));
        p.put("day", day.toString());
        notices.add(id, "REBATE", LATE_EVENT, p, "settle_run", day.toString(), LATE_EVENT + ":" + day + ":" + id);
      } catch (RuntimeException e) {
        log.warn("迟到成交提醒没发出去：员工 {} {}", id, day, e);
      }
    }
  }

  // ------------------------------------------------------------------ 读、工具

  @Override
  public Optional<Settlement> of(long ibId, LocalDate day) {
    return jdbc.query("SELECT id, ib_id, customer_id, server_day, status, item_count, deal_count, volume_raw, amount, late_deal_count, fund_tx_id FROM settlement"
        + " WHERE ib_id = ? AND server_day = ?", (rs, i) -> new Settlement(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getObject(4, LocalDate.class), rs.getString(5),
            rs.getInt(6), rs.getInt(7), rs.getLong(8), rs.getBigDecimal(9), rs.getInt(10), rs.getObject(11, Long.class)), ibId, Date.valueOf(day)).stream().findFirst();
  }

  /** D 日过完了没有（MT5 现在 ≥ D+1 墙上 00:00） */
  private boolean ended(LocalDate day) {
    return !effective.mt5Now().isBefore(ServerTime.dayEndUtc(day));
  }

  /** 日闸这一行（没有先建"开放"），返回状态 */
  private String ensureGate(LocalDate day) {
    jdbc.update("INSERT INTO day_gate (server_day, status) VALUES (?, 'OPEN') ON DUPLICATE KEY UPDATE server_day = server_day", Date.valueOf(day));
    return jdbc.queryForObject("SELECT status FROM day_gate WHERE server_day = ?", String.class, Date.valueOf(day));
  }

  private void ensureRun(LocalDate day) {
    jdbc.update("INSERT INTO settle_run (server_day) VALUES (?) ON DUPLICATE KEY UPDATE server_day = server_day", Date.valueOf(day));
  }

  private static LocalDateTime utc(Instant t) {
    return LocalDateTime.ofInstant(t, ZoneOffset.UTC);
  }
}
