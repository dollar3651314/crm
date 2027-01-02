package app.crm.recon.internal;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.StaffDirectory;
import app.crm.common.audit.Audit;
import app.crm.common.audit.AuditQuery;
import app.crm.common.docno.DocNoAllocator;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.common.web.DataScope;
import app.crm.common.web.Paging;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxType;
import app.crm.funds.api.NewFundTx;
import app.crm.notify.api.Notices;
import app.crm.recon.api.ReconDiffs;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 对账差异处理页（第 6 批 B6-3；说明书 R-13-05、R-13-06、R-13-10，13.3 状态机；技术方案 7.6）。
 *
 * <p><b>状态</b>：待处理 {@code OPEN} →（领取）处理中 {@code PROCESSING}（{@code claimed_by} = 领取人）→（认领 / 核实后标已处理）已处理 {@code DONE}；
 * 处理中发起扣回调账 → 等调账审批（{@code AdjustmentService}，调账通过 → 已处理，驳回 / 撤回 → 回待处理、可再领取）。
 * 领取满 {@link #RELEASE_AFTER} 不动自动放回待处理（等调账的不放）；没处理完超过 {@link #OVERDUE} 列表标红（含等调账的）；
 * 停在等调账超过 {@link #WAIT_REMIND} 每天给有 ZJ-06 的财务一条站内信（同一天不重复，N17 ④）。
 *
 * <p><b>锁</b>：领取、放回、认领、标已处理都是条件更新（{@code WHERE id=? AND status=? AND claimed_by=?}），改到 1 行才算，不加锁读、不加锁顺序层；
 * 认领的事务第一句就是这条条件更新（要用的差异内容、数据范围都在事务外先读，免得可重复读先建快照）。
 */
@Service
public class ReconDiffService {
  private static final Logger log = LoggerFactory.getLogger(ReconDiffService.class);
  static final Duration RELEASE_AFTER = Duration.ofMinutes(30);
  static final Duration OVERDUE = Duration.ofHours(24);
  static final Duration WAIT_REMIND = Duration.ofDays(3);
  static final String NOT_FOUND = "RECON_DIFF_NOT_FOUND";
  /** 站内信事件号："对账差异等调账审批超过 3 天"（N17 ④；32 章没有单独事件号，我方定，前端按它拼文案） */
  static final String WAIT_EVENT = "RC-WAIT";
  /** 能"核实后标已处理"的（任务书 Q4 A：crm 没有这个账号、不涉及钱的成交差异） */
  static final Set<String> COMMISSION_TYPES = Set.of(ReconDiffs.DEAL_MISSING, ReconDiffs.VOLUME_MISMATCH);
  private static final Paging.CursorCols CURSOR = new Paging.CursorCols("recon_diff", "d", "found_at_utc", "id");
  private static final Set<String> STATUSES = Set.of(ReconDiffs.OPEN, ReconDiffs.PROCESSING, ReconDiffs.WAITING_ADJUSTMENT, ReconDiffs.WAITING_REVIEW, ReconDiffs.DONE);
  private static final Set<String> PARTIES = Set.of(ReconDiffs.PARTY_MT5, ReconDiffs.PARTY_TOPUP);

  private final JdbcTemplate jdbc;
  private final app.crm.customer.api.Customers customers;
  private final Clock clock;
  private final TransactionTemplate tx;
  private final Audit audit;
  private final FundTxService funds;
  private final DocNoAllocator docNo;
  private final Notices notices;
  private final StaffDirectory staff;
  private final org.springframework.context.ApplicationEventPublisher events;
  private final app.crm.approval.api.ApprovalCenter approvals;

  public ReconDiffService(JdbcTemplate jdbc, Clock clock, PlatformTransactionManager txm, Audit audit, FundTxService funds, DocNoAllocator docNo,
      Notices notices, StaffDirectory staff, org.springframework.context.ApplicationEventPublisher events,
      @org.springframework.context.annotation.Lazy app.crm.approval.api.ApprovalCenter approvals, app.crm.customer.api.Customers customers) {
    this.customers = customers;
    this.events = events;
    this.approvals = approvals;
    this.jdbc = jdbc;
    this.clock = clock;
    this.tx = new TransactionTemplate(txm);
    this.audit = audit;
    this.funds = funds;
    this.docNo = docNo;
    this.notices = notices;
    this.staff = staff;
  }

  /** 一条差异（事务外普通读，只用来报错、拿认领要用的金额；改状态靠条件更新） */
  record Row(long id, String party, String type, String refNo, Long customerId, BigDecimal crmAmount, BigDecimal partyAmount, String status,
      Long claimedBy, Long ibId, Long crmVolumeRaw, Long partyVolumeRaw, String partyStatus, Long recordedBy, Long partyStatusBy) {
    /** 这位员工是导入这条孤儿付款的人（#161 复审：不能标已处理 / 发起扣回） */
    boolean importedBy(long staffId) {
      return (ReconDiffs.RESTORE_ORPHAN_PAYOUT.equals(type) || ReconDiffs.RESTORE_ORPHAN_DEAL.equals(type))
          && (Long.valueOf(staffId).equals(recordedBy) || Long.valueOf(staffId).equals(partyStatusBy));
    }
  }

  // ---------------------------------------------------------------- 列表

  /**
   * 差异列表（ZJ-09；数据范围按差异上的客户：看全部的人连没有客户的差异也看到，只看自己 / 本团队的只看到自己客户的）。
   * 按发现时刻筛时间段（B6-9 起见下面带 span 的重载）；统计卡按同样的范围、日期、对账方、类型、关键字算（不按状态，不然"待处理 / 已处理"互相看不到）。
   */
  public Paging.Page<Map<String, Object>> list(AdminContext ctx, Integer size, String after, String status, String party, String type, String from,
      String to, String q) {
    return list(ctx, size, after, status, party, type, from, to, q, null);
  }

  /**
   * 同上，多一个对账日 {@code day}（第 6 批 B6-3 #115 审查 🔴1：从对账批次点进来看这一批的差异）：给了就只看这一天对出来的差异（{@code server_day}），
   * 这时不再按发现时刻限默认近 30 天（看得到老批次的差异），from / to 不能同时给。
   */
  public Paging.Page<Map<String, Object>> list(AdminContext ctx, Integer size, String after, String status, String party, String type, String from,
      String to, String q, String day) {
    return list(ctx, size, after, status, party, type, null, from, to, q, day);
  }

  /**
   * 第 6 批 B6-9（说明书 35 LB-2、AC-35-06 L3）：发现时间按 {@link app.crm.common.web.DayRange} 的规则（span = all / today / 7d / 30d 或自定义 from / to，
   * "全部" = 最近 12 个月、自定义最长 12 个月 400 {@code RANGE_TOO_LONG}）；"前端显式发"约定：span、from、to 都空就不按时间筛（对账差异页总是发，默认 30d）。
   * 原来后端默认近 30 天（今天往前 30 天，共 31 天）、没有 12 个月上限，这次改成和别的列表同一套规则。给了对账日 {@code day} 就不按发现时间筛，
   * 这时 span / from / to 都不能给（400 {@code BAD_FILTER}）。stats 回实际起止 from / to（服务器日）。
   * 索引以 EXPLAIN 实测为准（测试库，2026-12-21）：看全部的人时间段选得出少数行时走 V52 的 {@code idx_recon_diff_found}（倒序扫、不排序），带名下范围先走 {@code idx_customer_sales}。
   */
  public Paging.Page<Map<String, Object>> list(AdminContext ctx, Integer size, String after, String status, String party, String type, String span,
      String from, String to, String q, String day) {
    Paging p = Paging.of(size, after);
    boolean byDay = day != null && !day.isBlank();
    if (byDay && ((span != null && !span.isBlank()) || (from != null && !from.isBlank()) || (to != null && !to.isBlank()))) {
      throw new BizException(400, "BAD_FILTER", "对账日和发现日期只能给一个");
    }
    app.crm.common.web.DayRange range = byDay ? null : app.crm.common.web.DayRange.ofOptional(span, from, to, clock);
    DataScope.Clause scope = ctx.scope("c.sales_id");
    StringBuilder where = new StringBuilder("(").append(scope.sql()).append(")");
    List<Object> args = new ArrayList<>(scope.args());
    if (!ctx.dataScope().seesAll()) where.append(" AND d.customer_id IS NOT NULL");
    if (byDay) {
      where.append(" AND d.server_day = ?");
      args.add(java.sql.Date.valueOf(day(day, null)));
    } else if (range != null) {
      where.append(range.sql("d.found_at_utc"));
      args.addAll(range.args());
    }
    if (party != null && !party.isBlank()) {
      String v = party.strip().toUpperCase(Locale.ROOT);
      if (!PARTIES.contains(v)) throw new BizException(400, "BAD_FILTER", "对账方只能是 MT5 / TOPUP");
      where.append(" AND d.party=?");
      args.add(v);
    }
    if (type != null && !type.isBlank()) {
      String v = type.strip().toUpperCase(Locale.ROOT);
      if (v.length() > 32) throw new BizException(400, "BAD_FILTER", "差异类型最多 32 字");
      where.append(" AND d.diff_type=?");
      args.add(v);
    }
    if (q != null && !q.isBlank()) {
      String v = q.strip();
      if (v.length() > 64) throw new BizException(400, "BAD_FILTER", "关键字最多 64 字");
      // 关联号整串相等，或"deal号:IB号"里前半段的 deal 号；客户号整串相等（不做模糊搜索，免得 % _ 当通配）
      // 转义符用 !（crm-accept-fix#1 🟢1，同 Like）
      where.append(" AND (d.ref_no=? OR d.ref_no LIKE CONCAT(?, ':%')" + app.crm.common.web.Like.ESCAPE + " OR c.customer_no=?)");
      String esc = app.crm.common.web.Like.escape(v);
      args.add(v);
      args.add(esc);
      args.add(v);
    }
    LocalDateTime now = ClockConfig.utc(clock);
    LocalDateTime overdueAt = now.minus(OVERDUE);
    LocalDateTime waitAt = now.minus(WAIT_REMIND);
    List<Object> statArgs = new ArrayList<>();
    statArgs.add(overdueAt);
    statArgs.add(waitAt);
    statArgs.addAll(args);
    Map<String, Object> stats = jdbc.queryForObject("SELECT COUNT(*),"
            + " COALESCE(SUM(d.status='OPEN'), 0), COALESCE(SUM(d.status<>'DONE' AND d.found_at_utc <= ?), 0),"
            + " COALESCE(SUM(d.status='WAITING_ADJUSTMENT' AND d.wait_since_utc <= ?), 0), COALESCE(SUM(d.status='WAITING_ADJUSTMENT'), 0),"
            + " COALESCE(SUM(d.status='DONE'), 0)"
            + " FROM recon_diff d LEFT JOIN customer c ON c.id=d.customer_id WHERE " + where,
        (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("diffs", rs.getLong(1));
          m.put("open", rs.getLong(2));
          m.put("overdue", rs.getLong(3));
          m.put("waitOver3d", rs.getLong(4));
          m.put("waiting", rs.getLong(5));
          m.put("done", rs.getLong(6));
          return m;
        }, statArgs.toArray());
    StringBuilder listWhere = new StringBuilder(where);
    List<Object> listArgs = new ArrayList<>(args);
    if (status != null && !status.isBlank()) {
      String v = status.strip().toUpperCase(Locale.ROOT);
      if (!STATUSES.contains(v)) throw new BizException(400, "BAD_FILTER", "没有这个状态");
      listWhere.append(" AND d.status=?");
      listArgs.add(v);
    }
    Long total = jdbc.queryForObject("SELECT COUNT(*) FROM recon_diff d LEFT JOIN customer c ON c.id=d.customer_id WHERE " + listWhere,
        Long.class, listArgs.toArray());
    List<Object> pageArgs = new ArrayList<>(listArgs);
    String keyset = p.keyset(CURSOR, false, pageArgs);
    pageArgs.add(p.fetch());
    long me = ctx.staffId();
    List<Map<String, Object>> items = jdbc.query("SELECT d.id, d.server_day, d.party, d.diff_type, d.ref_no, d.customer_id, d.crm_amount,"
            + " d.party_amount, d.detail, d.status, d.found_at_utc, d.last_seen_at_utc, d.seen_count, d.claimed_by, d.claimed_at_utc,"
            + " d.adjustment_fund_tx_id, d.wait_since_utc, d.handle_method, d.handle_reason, d.handled_at_utc, d.handle_fund_tx_id,"
            + " d.ib_id, d.crm_volume_raw, d.party_volume_raw, d.party_status, d.recorded_by, d.party_status_by,"
            + " c.customer_no, c.name AS customer_name, s.name AS claimed_name"
            + " FROM recon_diff d LEFT JOIN customer c ON c.id=d.customer_id LEFT JOIN staff s ON s.id=d.claimed_by"
            + " WHERE " + listWhere + keyset + " ORDER BY d.found_at_utc DESC, d.id DESC LIMIT ?", (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          String st = rs.getString("status");
          LocalDateTime found = rs.getObject("found_at_utc", LocalDateTime.class);
          LocalDateTime waitSince = rs.getObject("wait_since_utc", LocalDateTime.class);
          Long claimedBy = rs.getObject("claimed_by", Long.class);
          m.put("id", rs.getLong("id"));
          m.put("serverDay", rs.getObject("server_day", LocalDate.class).toString());
          m.put("party", rs.getString("party"));
          m.put("type", rs.getString("diff_type"));
          m.put("refNo", rs.getString("ref_no"));
          m.put("customerNo", rs.getString("customer_no"));
          m.put("customerName", rs.getString("customer_name"));
          m.put("crmAmount", rs.getBigDecimal("crm_amount"));
          m.put("partyAmount", rs.getBigDecimal("party_amount"));
          m.put("detail", rs.getString("detail"));
          m.put("status", st);
          m.put("foundAt", found);
          m.put("lastSeenAt", rs.getObject("last_seen_at_utc", LocalDateTime.class));
          m.put("seenCount", rs.getLong("seen_count"));
          m.put("claimedBy", rs.getString("claimed_name"));
          m.put("claimedByMe", claimedBy != null && claimedBy == me);
          m.put("claimedAt", rs.getObject("claimed_at_utc", LocalDateTime.class));
          m.put("adjustmentFundTxId", rs.getObject("adjustment_fund_tx_id", Long.class));
          m.put("handleMethod", rs.getString("handle_method"));
          m.put("handleReason", app.crm.common.text.WalletMask.mask(rs.getString("handle_reason")));
          m.put("handledAt", rs.getObject("handled_at_utc", LocalDateTime.class));
          m.put("handleFundTxId", rs.getObject("handle_fund_tx_id", Long.class));
          // R-13-06：没处理完超过 24 小时标红（含等调账的）；等调账超过 3 天另标（N17 ④）
          m.put("overdue", !ReconDiffs.DONE.equals(st) && !found.isAfter(overdueAt));
          m.put("waitOver3d", ReconDiffs.WAITING_ADJUSTMENT.equals(st) && waitSince != null && !waitSince.isAfter(waitAt));
          Long ibId = rs.getObject("ib_id", Long.class);
          Long crmVol = rs.getObject("crm_volume_raw", Long.class);
          Long partyVol = rs.getObject("party_volume_raw", Long.class);
          m.put("crmVolumeRaw", crmVol);
          m.put("partyVolumeRaw", partyVol);
          // 扣回（只看 ib_id，#114 审查 🟡3）：上限、预填、是不是必须正好这个数；不能扣回的为空
          ReconDiffs.Clawback cb = ReconDiffs.clawbackOf(rs.getString("diff_type"), ibId, rs.getBigDecimal("crm_amount"), crmVol, partyVol);
          m.put("clawback", cb == null ? null : Map.of("max", cb.max(), "suggested", cb.suggested(), "exact", cb.exact()));
          m.put("actions", actions(rs.getString("diff_type"), st, claimedBy != null && claimedBy == me, rs.getObject("customer_id", Long.class), rs.getBigDecimal("crm_amount"), cb,
              rs.getString("handle_method"), rs.getString("ref_no"), rs.getString("party_status"),
              (ReconDiffs.RESTORE_ORPHAN_PAYOUT.equals(rs.getString("diff_type")) || ReconDiffs.RESTORE_ORPHAN_DEAL.equals(rs.getString("diff_type"))) && !ctx.superAdmin()
                  && (Long.valueOf(me).equals(rs.getObject("recorded_by", Long.class)) || Long.valueOf(me).equals(rs.getObject("party_status_by", Long.class))),
              ctx.superAdmin()));
          m.put("_at", found);
          return m;
        }, pageArgs.toArray());
    String next = null;
    if (items.size() > p.size()) {
      items = new ArrayList<>(items.subList(0, p.size()));
      Map<String, Object> last = items.get(items.size() - 1);
      next = new Paging.Cursor((LocalDateTime) last.get("_at"), ((Number) last.get("id")).longValue()).encode();
    }
    items.forEach(m -> m.remove("_at"));
    return new Paging.Page<>(items, total == null ? 0 : total, p.size(), next, app.crm.common.web.DayRange.withRange(stats, range));
  }

  /** 这一行现在能点哪些按钮（页面照这个显示；后端每个动作另有条件更新把关） */
  static List<String> actions(String type, String status, boolean mine, Long customerId, BigDecimal crmAmount, ReconDiffs.Clawback cb, String handleMethod,
      String refNo, String partyStatus) {
    return actions(type, status, mine, customerId, crmAmount, cb, handleMethod, refNo, partyStatus, false);
  }

  /** importer：看的人是导入这条孤儿付款 / 比对记下这条孤儿成交的人（#161 复审、B7-5 ②）——标已处理、扣回、补加都不给 */
  static List<String> actions(String type, String status, boolean mine, Long customerId, BigDecimal crmAmount, ReconDiffs.Clawback cb, String handleMethod,
      String refNo, String partyStatus, boolean importer) {
    return actions(type, status, mine, customerId, crmAmount, cb, handleMethod, refNo, partyStatus, importer, false);
  }

  /** superAdmin：看的人是超管——孤儿成交只有超管能附说明标已处理（B7-5 ②，crm-review#76 🟡3） */
  static List<String> actions(String type, String status, boolean mine, Long customerId, BigDecimal crmAmount, ReconDiffs.Clawback cb, String handleMethod,
      String refNo, String partyStatus, boolean importer, boolean superAdmin) {
    List<String> out = actionsOf(type, status, mine, customerId, crmAmount, cb, handleMethod, refNo, partyStatus);
    if (importer) out.removeAll(List.of("close", "clawback", "addBack")); // B7-5 ②：比对记下孤儿成交的人同样不给补加
    if (ReconDiffs.RESTORE_ORPHAN_DEAL.equals(type) && !superAdmin) out.remove("close");
    return out;
  }

  private static List<String> actionsOf(String type, String status, boolean mine, Long customerId, BigDecimal crmAmount, ReconDiffs.Clawback cb,
      String handleMethod, String refNo, String partyStatus) {
    List<String> out = new ArrayList<>();
    if (ReconDiffs.OPEN.equals(status)) out.add("claim");
    if (!ReconDiffs.PROCESSING.equals(status) || !mine) return out;
    out.add("release");
    if (canAcknowledge(type, customerId)) out.add("acknowledge");
    if (canClose(type, cb, partyStatus, customerId, crmAmount)) out.add("close");
    if (COMMISSION_TYPES.contains(type) && cb != null) out.add("clawback");
    // B6-4：TopUP 冲正从主钱包扣回（AC-04-55，调账只扣可用、不够记欠款，金额 = crm 入账额）；TopUP 缺单按实付补单入账（AC-04-01）
    if (ReconDiffs.TOPUP_REVERSED.equals(type) && crmAmount != null && crmAmount.signum() > 0 && customerId != null) out.add("clawback");
    if (ReconDiffs.TOPUP_MISSING.equals(type) && customerId != null) out.add("makeup");
    // B7-5：恢复后孤儿付款从主钱包扣回（金额 = 付款金额，执行后才记欠款）；孤儿入金按实付补单入账（R-43-08）
    if (ReconDiffs.RESTORE_ORPHAN_PAYOUT.equals(type) && crmAmount != null && crmAmount.signum() > 0 && customerId != null) out.add("clawback");
    if (ReconDiffs.RESTORE_ORPHAN_DEPOSIT.equals(type) && customerId != null) out.add("makeup");
    // B7-5 ②：恢复后孤儿成交按方向——MT5 加了钱（crm 金额正）从主钱包扣回，MT5 扣了钱（负）补加进主钱包；都走调账审批，审批通过才动钱
    if (ReconDiffs.RESTORE_ORPHAN_DEAL.equals(type) && customerId != null && crmAmount != null && crmAmount.signum() != 0) {
      out.add(crmAmount.signum() > 0 ? "clawback" : "addBack");
    }
    // B6-5：出金退回后又付了——先改判已完成，改判后才能从主钱包扣回（R-05-16）
    if (ReconDiffs.PAYOUT_PAID_AFTER_REFUND.equals(type) && customerId != null) {
      if (handleMethod == null) out.add("rejudge");
      else if (ReconDiffs.METHOD_REJUDGE.equals(handleMethod) && crmAmount != null && crmAmount.signum() > 0) out.add("clawback");
    }
    // B6-6：划转"MT5 有、crm 没完成"——先改判完成；改判后钱包 → MT5 从主钱包扣回（AC-06-07），MT5 → 钱包补加进主钱包（AC-06-53）
    if (ReconDiffs.CRM_NOT_DONE.equals(type) && customerId != null && refNo != null && (refNo.startsWith("W2M-") || refNo.startsWith("M2W-"))) {
      if (handleMethod == null) out.add("rejudge");
      else if (ReconDiffs.METHOD_REJUDGE.equals(handleMethod) && crmAmount != null && crmAmount.signum() != 0) out.add(refNo.startsWith("W2M-") ? "clawback" : "addBack");
    }
    return out;
  }

  static boolean canAcknowledge(String type, Long customerId) {
    return ReconDiffs.MT5_NON_CRM_BALANCE.equals(type) && customerId != null;
  }

  /**
   * 能核实后标已处理：crm 没有的账号；佣金类里不用扣回的（整笔一条没有扣回对象、没有佣金、成交量变大了）；
   * 同一 deal 号内容不同（可能影响佣金，但没有扣回 / 补算的路径，人工核实处理完后在这里标，#228 审查 🟡3）
   */
  static boolean canClose(String type, ReconDiffs.Clawback cb, String partyStatus, Long customerId, BigDecimal crmAmount) {
    // B7-5（#161 审查 🔴3）：孤儿付款只有"审核中后来变失败 / 拒绝 / 关闭"（最新导入的 TopUP 状态）才能附记录标已处理；已付 / 还没终态的只能扣回调账（双人审批）。
    // 例外：认不出客户的（customer_id 空，"待人工"，#161 🟡5）没有扣回对象、也没加限制，只能核实后附记录标已处理。
    // 孤儿到账 / 成交照旧可附记录标已处理（客户少拿钱，不撤限制以外的事）
    if (ReconDiffs.RESTORE_ORPHAN_PAYOUT.equals(type)) return customerId == null || (partyStatus != null && ReconDiffs.PAYOUT_NOT_PAID.contains(partyStatus));
    // B7-5 ②（#346 审查 crm-review#76 🟡3，主会话 01-01 定）：孤儿成交两个方向都只能走扣回 / 补加（两人审批），普通人员不能标已处理；
    // 超管（第 92 条）可以附说明一个人标已处理（认不出客户的、核实后不用动钱的，不然一直挡着恢复确认和出金开关）——"谁能标"在 close 和列表里按超管再判
    return ReconDiffs.UNKNOWN_LOGIN.equals(type) || ReconDiffs.DEAL_CONFLICT.equals(type) || (COMMISSION_TYPES.contains(type) && cb == null) || ReconDiffs.RESTORE_ORPHAN_TYPES.contains(type);
  }

  static ReconDiffs.Clawback clawbackOf(Row r) {
    return ReconDiffs.clawbackOf(r.type(), r.ibId(), r.crmAmount(), r.crmVolumeRaw(), r.partyVolumeRaw());
  }

  // ---------------------------------------------------------------- 领取、放回

  /** 领取（ZJ-06）：待处理 → 处理中（我领的）。两人同时领只一个成功：条件更新 {@code status='OPEN'}，另一个改到 0 行 → 409 */
  public Map<String, Object> claim(AdminContext ctx, long id) {
    Row r = visibleRow(ctx, id, "claim");
    LocalDateTime now = ClockConfig.utc(clock);
    tx.executeWithoutResult(s -> {
      int n = jdbc.update("UPDATE recon_diff SET status=?, claimed_by=?, claimed_at_utc=? WHERE id=? AND status=?",
          ReconDiffs.PROCESSING, ctx.staffId(), now, id, ReconDiffs.OPEN);
      if (n != 1) throw new BizException(409, "DIFF_NOT_OPEN", "这条差异已经被领取或处理了，请刷新");
      audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), AuditQuery.FUNDS, "recon_diff", String.valueOf(id), "领取对账差异", Map.of("status", ReconDiffs.OPEN),
          Map.of("status", ReconDiffs.PROCESSING), extra(r), ctx.ip(), null, true));
    });
    return Map.of("id", id, "status", ReconDiffs.PROCESSING);
  }

  /** 放回（ZJ-06）：只有领取人能放回自己领的 */
  public Map<String, Object> release(AdminContext ctx, long id) {
    Row r = visibleRow(ctx, id, "release");
    tx.executeWithoutResult(s -> {
      int n = jdbc.update("UPDATE recon_diff SET status=?, claimed_by=NULL, claimed_at_utc=NULL WHERE id=? AND status=? AND claimed_by=?",
          ReconDiffs.OPEN, id, ReconDiffs.PROCESSING, ctx.staffId());
      if (n != 1) throw new BizException(409, "DIFF_NOT_MINE", "这条差异不是你领取的、处理中的");
      audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), AuditQuery.FUNDS, "recon_diff", String.valueOf(id), "放回对账差异", Map.of("status", ReconDiffs.PROCESSING),
          Map.of("status", ReconDiffs.OPEN), extra(r), ctx.ip(), null, true));
    });
    return Map.of("id", id, "status", ReconDiffs.OPEN);
  }

  // ---------------------------------------------------------------- 认领、标已处理

  /**
   * 认领（ZJ-06，R-13-05"MT5 后台改余额 → 认领"）：同一事务里 差异 处理中（我领的）→ 已处理 + 建一张"MT5 后台改余额"资金单
   * （deal 号、金额、经办人、原因；只记录、不动钱包）。只给"备注不是 CRM# 的余额成交"，而且要知道是哪个客户的。
   */
  public Map<String, Object> acknowledge(AdminContext ctx, long id, String reason) {
    String why = reason(reason);
    Row r = visibleRow(ctx, id, "acknowledge");
    if (!canAcknowledge(r.type(), r.customerId())) {
      throw new BizException(409, "DIFF_METHOD", ReconDiffs.MT5_NON_CRM_BALANCE.equals(r.type())
          ? "这笔余额成交 crm 找不到是哪个客户的，不能认领" : "只有\"备注不是 CRM# 的余额成交\"能认领");
    }
    BigDecimal amount = r.partyAmount();
    if (amount == null || amount.signum() == 0) throw new BizException(409, "DIFF_METHOD", "这条差异没有 MT5 金额，不能认领");
    // B7-5 ②：同一笔成交恢复后比对已经记成孤儿成交的，由那条扣回 / 补加；这里再认领就是同一笔两种处理，不给（只能核实后关闭）
    Integer orphan = jdbc.queryForObject("SELECT COUNT(*) FROM recon_diff WHERE party=? AND diff_type=? AND ref_no=?", Integer.class,
        ReconDiffs.PARTY_MT5, ReconDiffs.RESTORE_ORPHAN_DEAL, r.refNo());
    if (orphan != null && orphan > 0) {
      throw new BizException(409, "DIFF_METHOD", "这笔成交已经记成恢复后孤儿成交，请到那条差异扣回 / 补加；这条不用认领（放回后，下次比对 MT5 成交会自动关闭）");
    }
    LocalDateTime now = ClockConfig.utc(clock);
    String txNo = docNo.next(FundTxType.MT5_BALANCE.docNoType(), ServerTime.serverDay(clock.instant()));
    Audit.Actor actor = Audit.Actor.staff(ctx.staffId(), ctx.name());
    FundTx fund = tx.execute(s -> {
      // 第一句：锁客户行（#177 审查 🔴1：先改差异、后建资金单是"对账差异 → 客户行"，和扣回监听器"客户行 → 对账差异"反向死锁）；
      // 认领只给认得出客户的差异（canAcknowledge），customer_id 写入后不变
      customers.lockForUpdate(r.customerId());
      // 再条件更新（本人领取、处理中、类型对）
      int n = jdbc.update("UPDATE recon_diff SET status=?, handled_by=?, handled_at_utc=?, handle_method=?, handle_reason=?"
              + " WHERE id=? AND status=? AND claimed_by=? AND diff_type=?",
          ReconDiffs.DONE, ctx.staffId(), now, ReconDiffs.METHOD_ACKNOWLEDGE, why, id, ReconDiffs.PROCESSING, ctx.staffId(),
          ReconDiffs.MT5_NON_CRM_BALANCE);
      if (n != 1) throw new BizException(409, "DIFF_NOT_MINE", "先领取这条差异，且只能由领取人处理（别人领取的、已处理的都不行），请刷新");
      FundTx f = funds.createInTx(NewFundTx.of(FundTxType.MT5_BALANCE).customer(r.customerId()).amount(amount.abs().setScale(2))
          .mt5Deal(r.refNo()).source(amount.signum() > 0 ? "ADD" : "SUBTRACT").reason(why).actor(actor).txNo(txNo));
      jdbc.update("UPDATE recon_diff SET handle_fund_tx_id=? WHERE id=? AND status=? AND handled_by=?", f.id(), id, ReconDiffs.DONE, ctx.staffId());
      Map<String, Object> after = new LinkedHashMap<>();
      after.put("status", ReconDiffs.DONE);
      after.put("method", ReconDiffs.METHOD_ACKNOWLEDGE);
      after.put("fundTxNo", f.txNo());
      after.put("amount", amount.setScale(2).toPlainString());
      audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), AuditQuery.FUNDS, "recon_diff", String.valueOf(id), "认领对账差异", Map.of("status", ReconDiffs.PROCESSING),
          after, extra(r), ctx.ip(), why, true));
      return f;
    });
    return Map.of("id", id, "status", ReconDiffs.DONE, "fundTxNo", fund.txNo());
  }

  /**
   * 核实后标已处理（ZJ-06，任务书 Q4 A）：只给"crm 没有这个账号"和不涉及钱的成交差异（整笔一条、没有佣金明细的），原因必填、只记录。
   * 第 7 批 B7-5 孤儿付款（#161 审查 🔴3、复审）：认出客户的，只有 TopUP 最新状态是没付出去的（失败 / 拒绝 / 关闭）才能标，已付的只能扣回调账；
   * 认不出客户的，这里只是<b>提交复核</b>（处理中·等复核 + 一张 {@code ORPHAN_CLOSE} 审批单），另一位同事通过才已处理；导入这条的人都不能标。
   */
  public Map<String, Object> close(AdminContext ctx, long id, String reason) {
    String why = reason(reason);
    Row r = visibleRow(ctx, id, "close");
    boolean payout = ReconDiffs.RESTORE_ORPHAN_PAYOUT.equals(r.type());
    // Amos 12-23："管理员一个人就可以做所有事情"——导入人不能处理、认不出客户要两人，这两条对管理员（超管，AdminContext#superAdmin）不适用，审计标"管理员单人完成"
    boolean admin = ctx.superAdmin();
    if (!admin && r.importedBy(ctx.staffId())) throw importerSelf(r.type()); // importedBy 只认孤儿付款 / 孤儿成交（B7-5 ②：比对的人同样不能处理）
    if (payout && !canClose(r.type(), clawbackOf(r), r.partyStatus(), r.customerId(), r.crmAmount())) throw paidOrphan(r.partyStatus());
    if (!canClose(r.type(), clawbackOf(r), r.partyStatus(), r.customerId(), r.crmAmount())) {
      throw new BizException(409, "DIFF_METHOD", "这类差异涉及钱，不能直接标已处理（成交差异请发起扣回调账）");
    }
    boolean deal = ReconDiffs.RESTORE_ORPHAN_DEAL.equals(r.type());
    if (deal && !admin) throw new BizException(409, "DIFF_METHOD", "恢复后孤儿成交只能发起扣回 / 补加调账（两人审批）；只有超级管理员可以附说明直接标已处理");
    if (payout && r.customerId() == null) return submitCloseReview(ctx, r, why);
    LocalDateTime now = ClockConfig.utc(clock);
    Map<String, Object> after = new java.util.LinkedHashMap<>(Map.of("status", ReconDiffs.DONE, "method", ReconDiffs.METHOD_CLOSE));
    if (admin && r.importedBy(ctx.staffId())) after.put("adminAlone", ADMIN_ALONE_IMPORTER);
    if (deal) after.put("adminAlone", ADMIN_ALONE_DEAL);
    tx.executeWithoutResult(s -> {
      int n = jdbc.update("UPDATE recon_diff SET status=?, handled_by=?, handled_at_utc=?, handle_method=?, handle_reason=?"
              // 能不能标（不用扣回）在事务外按 ib_id、金额、成交量判（这几列写入后不变）；这里把关状态、领取人、类型
              + " WHERE id=? AND status=? AND claimed_by=? AND diff_type IN (?, ?, ?, ?, ?, ?, ?)"
              // 孤儿付款：认出客户、TopUP 最新状态是没付出去的、不是导入人（事务外判过，这里再把一次关：判完到写之间又导入成已付 / 换了导入人）。
              // 认不出客户的不走这里（提交复核）
              + " AND (diff_type<>? OR (customer_id IS NOT NULL AND party_status IN (" + String.join(",", java.util.Collections.nCopies(ReconDiffs.PAYOUT_NOT_PAID.size(), "?")) + ")"
              + " AND (? OR ((recorded_by IS NULL OR recorded_by<>?) AND (party_status_by IS NULL OR party_status_by<>?)))))"
              // B7-5 ②（crm-review#76 🟡3）：孤儿成交只有超管能标（事务外判过，这里再把一次关）
              + " AND (diff_type<>? OR ?)",
          closeArgs(id, ctx.staffId(), now, why, admin));
      if (n != 1) throw closeRefused(id, ctx.staffId(), admin);
      audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), AuditQuery.FUNDS, "recon_diff", String.valueOf(id), "核实后标已处理对账差异", Map.of("status", ReconDiffs.PROCESSING),
          after, extra(r), ctx.ip(), why, true));
      events.publishEvent(new RestoreOrphanSettled(id)); // B7-5：孤儿差异标已处理，提交后看要不要撤"恢复后差异"限制
    });
    return Map.of("id", id, "status", ReconDiffs.DONE);
  }

  static final String ADMIN_ALONE_IMPORTER = "管理员单人完成（导入这条孤儿付款的也是本人）";
  static final String ADMIN_ALONE_DEAL = "超管单人完成（恢复后孤儿成交附说明标已处理，不走扣回 / 补加，第 92 条）";
  static final String ADMIN_ALONE_REVIEW = "管理员单人完成（认不出客户的孤儿付款，不经第二人复核）";

  /** 认不出客户的孤儿付款：本人领取、处理中 → 处理中·等复核，建一张 ORPHAN_CLOSE 审批单（锁顺序：差异 → 审批单） */
  private Map<String, Object> submitCloseReview(AdminContext ctx, Row r, String why) {
    LocalDateTime now = ClockConfig.utc(clock);
    if (ctx.superAdmin()) {
      // Amos 12-23：管理员一个人就可以做完——直接已处理，审计标"管理员单人完成"
      tx.executeWithoutResult(s -> {
        int n = jdbc.update("UPDATE recon_diff SET status=?, handled_by=?, handled_at_utc=?, handle_method=?, handle_reason=?"
                + " WHERE id=? AND status=? AND claimed_by=? AND diff_type=? AND customer_id IS NULL",
            ReconDiffs.DONE, ctx.staffId(), now, ReconDiffs.METHOD_CLOSE, why, r.id(), ReconDiffs.PROCESSING, ctx.staffId(), ReconDiffs.RESTORE_ORPHAN_PAYOUT);
        if (n != 1) throw closeRefused(r.id(), ctx.staffId(), ctx.superAdmin());
        Map<String, Object> after = new java.util.LinkedHashMap<>(Map.of("status", ReconDiffs.DONE, "method", ReconDiffs.METHOD_CLOSE));
        after.put("adminAlone", ADMIN_ALONE_REVIEW);
        audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), AuditQuery.FUNDS, "recon_diff", String.valueOf(r.id()), "核实后标已处理对账差异",
            Map.of("status", ReconDiffs.PROCESSING), after, extra(r), ctx.ip(), why, true));
        events.publishEvent(new RestoreOrphanSettled(r.id()));
      });
      return Map.of("id", r.id(), "status", ReconDiffs.DONE);
    }
    String aprNo = approvals.allocateNo();
    String summary = "孤儿付款 " + r.refNo() + " · " + (r.crmAmount() == null ? "-" : r.crmAmount().setScale(2).toPlainString()) + " · " + why;
    if (summary.codePointCount(0, summary.length()) > 200) summary = summary.substring(0, summary.offsetByCodePoints(0, 200));
    final String sum = summary;
    tx.executeWithoutResult(s -> {
      int n = jdbc.update("UPDATE recon_diff SET status=?, handle_reason=?, wait_since_utc=?"
              + " WHERE id=? AND status=? AND claimed_by=? AND diff_type=? AND customer_id IS NULL"
              + " AND (recorded_by IS NULL OR recorded_by<>?) AND (party_status_by IS NULL OR party_status_by<>?)",
          ReconDiffs.WAITING_REVIEW, why, now, r.id(), ReconDiffs.PROCESSING, ctx.staffId(), ReconDiffs.RESTORE_ORPHAN_PAYOUT, ctx.staffId(), ctx.staffId());
      if (n != 1) throw closeRefused(r.id(), ctx.staffId(), ctx.superAdmin());
      approvals.createWithNo(aprNo, OrphanCloseApprovalHandler.TYPE, String.valueOf(r.id()), sum, "{\"diffId\":" + r.id() + "}",
          app.crm.approval.api.Approval.BY_STAFF, ctx.staffId(), ctx.name(), Audit.Actor.staff(ctx.staffId(), ctx.name()), ctx.ip());
      audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), AuditQuery.FUNDS, "recon_diff", String.valueOf(r.id()), "提交核实关闭对账差异",
          Map.of("status", ReconDiffs.PROCESSING), Map.of("status", ReconDiffs.WAITING_REVIEW, "approvalNo", aprNo), extra(r), ctx.ip(), why, true));
    });
    return Map.of("id", r.id(), "status", ReconDiffs.WAITING_REVIEW, "approvalNo", aprNo);
  }

  /** 复核通过（{@link OrphanCloseApprovalHandler#onApproved}，审批中心的事务里、差异行已锁）：等复核 → 已处理，处理人 = 复核人 */
  void finishCloseReview(long id, long reviewerId, String reviewerName) {
    LocalDateTime now = ClockConfig.utc(clock);
    int n = jdbc.update("UPDATE recon_diff SET status=?, handled_by=?, handled_at_utc=?, handle_method=? WHERE id=? AND status=?",
        ReconDiffs.DONE, reviewerId, now, ReconDiffs.METHOD_CLOSE, id, ReconDiffs.WAITING_REVIEW);
    if (n != 1) throw new BizException(409, DIFF_STATE_REVIEW, "这条差异已经不在等复核");
    audit.write(new Audit.Entry(Audit.Actor.staff(reviewerId, reviewerName), AuditQuery.FUNDS, "recon_diff", String.valueOf(id), "核实后标已处理对账差异",
        Map.of("status", ReconDiffs.WAITING_REVIEW), Map.of("status", ReconDiffs.DONE, "method", ReconDiffs.METHOD_CLOSE), null, null, null, true));
    events.publishEvent(new RestoreOrphanSettled(id));
  }

  /** 复核驳回 / 撤回：等复核 → 待处理（清领取人，可以重新领取） */
  void reopenCloseReview(long id) {
    jdbc.update("UPDATE recon_diff SET status=?, claimed_by=NULL, claimed_at_utc=NULL, wait_since_utc=NULL WHERE id=? AND status=?",
        ReconDiffs.OPEN, id, ReconDiffs.WAITING_REVIEW);
  }

  static final String DIFF_STATE_REVIEW = "DIFF_STATE";

  static BizException importerSelf() {
    return new BizException(409, "IMPORTER_SELF", "这条孤儿付款是你导入清单时记下的（或你最后改了它的 TopUP 状态），不能由你标已处理或发起扣回，请换一位同事处理");
  }

  /** 按类型给话：孤儿成交是比对时记下的（B7-5 ②）；其余同 {@link #importerSelf()} */
  static BizException importerSelf(String type) {
    if (!ReconDiffs.RESTORE_ORPHAN_DEAL.equals(type)) return importerSelf();
    return new BizException(409, "IMPORTER_SELF", "这条孤儿成交是你比对 MT5 成交时记下的，不能由你标已处理或发起扣回 / 补加，请换一位同事处理");
  }

  static BizException paidOrphan(String partyStatus) {
    return new BizException(409, "DIFF_METHOD", "TopUP 上这笔付款的最新状态是「" + (partyStatus == null ? "未知" : partyStatus)
        + "」，不是失败 / 拒绝 / 关闭：已付的只能发起扣回调账（双人审批）；还在审核中的，等 TopUP 出终态后再导入一次清单");
  }

  /** 条件更新改到 0 行：锁后（这一刻）再读一次，说准是哪一条不满足 */
  private BizException closeRefused(long id, long staffId, boolean admin) {
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT status, claimed_by, diff_type, customer_id, party_status, recorded_by, party_status_by"
        + " FROM recon_diff WHERE id=?", id);
    if (!rows.isEmpty()) {
      Map<String, Object> m = rows.get(0);
      boolean mine = ReconDiffs.PROCESSING.equals(m.get("status")) && m.get("claimed_by") != null && ((Number) m.get("claimed_by")).longValue() == staffId;
      if (mine && ReconDiffs.RESTORE_ORPHAN_DEAL.equals(m.get("diff_type")) && !admin && m.get("recorded_by") != null
          && ((Number) m.get("recorded_by")).longValue() == staffId) {
        return importerSelf(ReconDiffs.RESTORE_ORPHAN_DEAL);
      }
      if (mine && ReconDiffs.RESTORE_ORPHAN_PAYOUT.equals(m.get("diff_type"))) {
        Long st = Long.valueOf(staffId);
        if (!admin && (st.equals(m.get("recorded_by") == null ? null : ((Number) m.get("recorded_by")).longValue())
            || st.equals(m.get("party_status_by") == null ? null : ((Number) m.get("party_status_by")).longValue()))) {
          return importerSelf();
        }
        String ps = (String) m.get("party_status");
        if (m.get("customer_id") != null && (ps == null || !ReconDiffs.PAYOUT_NOT_PAID.contains(ps))) {
          return new BizException(409, "DIFF_METHOD", "刚才有人重新导入了清单，TopUP 上这笔付款的最新状态变成了「" + (ps == null ? "未知" : ps)
              + "」，不能再直接标已处理（已付的只能发起扣回调账）；请刷新");
        }
      }
    }
    return new BizException(409, "DIFF_NOT_MINE", "先领取这条差异，且只能由领取人处理（别人领取的、已处理的都不行），请刷新");
  }

  private static Object[] closeArgs(long id, long staffId, LocalDateTime now, String why, boolean admin) {
    List<Object> a = new ArrayList<>(List.of(ReconDiffs.DONE, staffId, now, ReconDiffs.METHOD_CLOSE, why, id, ReconDiffs.PROCESSING, staffId,
        ReconDiffs.UNKNOWN_LOGIN, ReconDiffs.DEAL_MISSING, ReconDiffs.VOLUME_MISMATCH, ReconDiffs.RESTORE_ORPHAN_PAYOUT, ReconDiffs.RESTORE_ORPHAN_DEPOSIT,
        ReconDiffs.RESTORE_ORPHAN_DEAL, ReconDiffs.DEAL_CONFLICT, ReconDiffs.RESTORE_ORPHAN_PAYOUT));
    a.addAll(ReconDiffs.PAYOUT_NOT_PAID);
    a.add(admin);
    a.add(staffId);
    a.add(staffId);
    a.add(ReconDiffs.RESTORE_ORPHAN_DEAL);
    a.add(admin);
    return a.toArray();
  }

  // ---------------------------------------------------------------- 定时任务

  /** 领取满 30 分钟不动的放回待处理（{@code ReconDiffJobs} 每分钟调）；等调账的不在这里（状态不是处理中）。返回放回几条 */
  public int releaseExpired() {
    // 钉 idx_recon_diff_claimed (status, claimed_at_utc)（crm-a-batch#3#3：UPDATE 也查索引）
    return jdbc.update("UPDATE recon_diff FORCE INDEX (idx_recon_diff_claimed) SET status=?, claimed_by=NULL, claimed_at_utc=NULL WHERE status=? AND claimed_at_utc <= ?",
        ReconDiffs.OPEN, ReconDiffs.PROCESSING, ClockConfig.utc(clock).minus(RELEASE_AFTER));
  }

  /**
   * 停在等调账超过 3 天的，每天给有 ZJ-06 的在职财务各一条站内信（N17 ④）。同一天不重复：先条件更新 {@code reminded_day}（改到 1 行才发），
   * 站内信的 sourceKey 也带日子。返回这一轮提醒了几条差异。
   */
  public int remindWaiting() {
    LocalDate today = ServerTime.serverDay(clock.instant());
    LocalDateTime cut = ClockConfig.utc(clock).minus(WAIT_REMIND);
    List<Map<String, Object>> due = jdbc.queryForList("SELECT id, ref_no, diff_type FROM recon_diff WHERE status=? AND wait_since_utc <= ?"
        + " AND (reminded_day IS NULL OR reminded_day < ?) ORDER BY id LIMIT 500", ReconDiffs.WAITING_ADJUSTMENT, cut, today);
    if (due.isEmpty()) return 0;
    List<Long> to = staff.activeWithPerm("ZJ-06");
    int n = 0;
    for (Map<String, Object> d : due) {
      long id = ((Number) d.get("id")).longValue();
      int got = jdbc.update("UPDATE recon_diff SET reminded_day=? WHERE id=? AND status=? AND (reminded_day IS NULL OR reminded_day < ?)",
          today, id, ReconDiffs.WAITING_ADJUSTMENT, today);
      if (got != 1) continue;
      n++;
      Map<String, Object> params = Map.of("id", id, "refNo", String.valueOf(d.get("ref_no")), "type", String.valueOf(d.get("diff_type")));
      for (long s : to) {
        try {
          notices.add(s, "FUNDS", WAIT_EVENT, params, "recon_diff", String.valueOf(id), WAIT_EVENT + ":" + id + ":" + today + ":" + s);
        } catch (RuntimeException e) {
          log.warn("对账差异 {} 等调账超 3 天的站内信没发给 {}：{}", id, s, e.toString());
        }
      }
    }
    return n;
  }

  /** 首页待办用：停在等调账超过 3 天的条数 */
  long waitingOver3d() {
    Long n = jdbc.queryForObject("SELECT COUNT(*) FROM recon_diff WHERE status=? AND wait_since_utc <= ?", Long.class,
        ReconDiffs.WAITING_ADJUSTMENT, ClockConfig.utc(clock).minus(WAIT_REMIND));
    return n == null ? 0 : n;
  }

  // ---------------------------------------------------------------- 工具

  /** 数据范围内读一条（事务外）。不在范围：差异存在就记"越权访问"（单独提交），一律 404 */
  private Row visibleRow(AdminContext ctx, long id, String api) {
    DataScope.Clause scope = ctx.scope("c.sales_id");
    List<Object> args = new ArrayList<>(scope.args());
    args.add(id);
    List<Row> rows = jdbc.query("SELECT d.id, d.party, d.diff_type, d.ref_no, d.customer_id, d.crm_amount, d.party_amount, d.status, d.claimed_by,"
            + " d.ib_id, d.crm_volume_raw, d.party_volume_raw, d.party_status, d.recorded_by, d.party_status_by"
            + " FROM recon_diff d LEFT JOIN customer c ON c.id=d.customer_id WHERE (" + scope.sql() + ")"
            + (ctx.dataScope().seesAll() ? "" : " AND d.customer_id IS NOT NULL") + " AND d.id=?",
        (rs, i) -> new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getObject(5, Long.class), rs.getBigDecimal(6),
            rs.getBigDecimal(7), rs.getString(8), rs.getObject(9, Long.class), rs.getObject(10, Long.class), rs.getObject(11, Long.class),
            rs.getObject(12, Long.class), rs.getString(13), rs.getObject(14, Long.class), rs.getObject(15, Long.class)), args.toArray());
    if (!rows.isEmpty()) return rows.get(0);
    Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM recon_diff WHERE id=?", Integer.class, id);
    if (exists != null && exists > 0) {
      audit.writeAlone(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "账号与权限", "recon_diff", String.valueOf(id), "越权访问",
          null, null, Map.of("api", "recon/diffs/" + api, "why", "不在数据范围"), ctx.ip(), null, false));
    }
    throw new BizException(404, NOT_FOUND, "对账差异不存在");
  }

  /** 审计附带：差异类型、单号、对方（动作写在调用处的字面量里，AuditLabelsTest 核对中英对照） */
  private static Map<String, Object> extra(Row r) {
    Map<String, Object> extra = new LinkedHashMap<>();
    extra.put("type", r.type());
    extra.put("refNo", r.refNo());
    extra.put("party", r.party());
    return extra;
  }

  private static String reason(String reason) {
    if (reason == null || reason.isBlank()) throw new BizException(400, "REASON_REQUIRED", "原因必填");
    String r = reason.strip();
    if (r.codePointCount(0, r.length()) > 500) throw new BizException(400, "REASON_TOO_LONG", "原因最多 500 个字");
    return r;
  }

  private static LocalDate day(String s, LocalDate dflt) {
    if (s == null || s.isBlank()) return dflt;
    try {
      return LocalDate.parse(s.strip());
    } catch (DateTimeParseException e) {
      throw new BizException(400, "BAD_DAY", "日期格式是 yyyy-MM-dd");
    }
  }
}
