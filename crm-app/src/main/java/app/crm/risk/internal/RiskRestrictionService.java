package app.crm.risk.internal;

import app.crm.admin.api.AdminContext;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.common.web.DataScope;
import app.crm.common.web.Paging;
import app.crm.customer.api.Customers;
import app.crm.funds.api.WithdrawalSuspendOps;
import app.crm.rebate.api.CommissionFreezeOps;
import app.crm.restore.api.RestoreGate;
import app.crm.risk.api.Restrictions;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.context.annotation.Lazy;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 客户限制（B4-2）：列表、加、解除；本批只做「限制出金」。
 *
 * <p>加限制时把该客户审批阶段（fund_tx = PENDING，审批单待领取 / 审核中 / 已挂起）的出金单挂起：先锁客户行，
 * 再走 {@link WithdrawalSuspendOps#addForCustomer}（B4-6 起，它自己按钱包行 → 出金单 → 审批单 → 挂起原因行加锁）。
 * 解除时只移除本限制记下的挂起原因，挂起单一律回到待领取、要重新领取；冻结金额不动。
 */
@Service
public class RiskRestrictionService implements Restrictions {
  private static final Paging.CursorCols CURSOR = new Paging.CursorCols("restriction", "r", "added_at_utc", "id");
  private static final String COLS = "r.id, r.customer_id, r.type, r.status, r.reason, r.added_by_type, r.added_by_id, r.added_by_name,"
      + " r.added_at_utc, r.released_by_type, r.released_by_id, r.released_by_name, r.released_at_utc, r.release_reason, r.suspended_pairs";

  private final JdbcTemplate jdbc;
  private final Customers customers;
  private final WithdrawalSuspendOps suspends;
  private final Audit audit;
  private final Clock clock;
  private final TransactionTemplate tx;
  private final CommissionFreezeOps freeze;

  /** B6-10（N13、说明书 32 的 E-48：风控解除限制、解冻佣金 → 安全提醒邮箱） */
  private final app.crm.notify.api.TemplateMailer mailer;
  /** 第 7 批 B7-2（#150 审查 🔴1，主会话 12-22 定）：解除佣金冻结会给佣金钱包入账，恢复数据待确认期间算出口、要拦 */
  private final RestoreGate restore;

  public RiskRestrictionService(JdbcTemplate jdbc, Customers customers,
      @Lazy WithdrawalSuspendOps suspends, Audit audit, Clock clock, PlatformTransactionManager txm, @Lazy CommissionFreezeOps freeze,
      app.crm.notify.api.TemplateMailer mailer, RestoreGate restore) {
    this.mailer = mailer;
    this.restore = restore;
    this.freeze = freeze;
    this.jdbc = jdbc;
    this.customers = customers;
    this.suspends = suspends;
    this.audit = audit;
    this.clock = clock;
    this.tx = new TransactionTemplate(txm);
  }

  @Override
  public List<Active> activeOf(long customerId) {
    return jdbc.query("SELECT type, reason, added_at_utc FROM restriction WHERE customer_id=? AND status='ACTIVE' ORDER BY added_at_utc DESC, id DESC",
        (rs, i) -> new Active(rs.getString(1), app.crm.common.text.WalletMask.mask(rs.getString(2)), rs.getTimestamp(3).toLocalDateTime()), customerId);
  }

  @Override
  public boolean active(long customerId, String type) {
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM restriction WHERE customer_id=? AND type=? AND status='ACTIVE'",
        Integer.class, customerId, type);
    return n != null && n > 0;
  }

  @Override
  public boolean activeLocked(long customerId, String type) {
    if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("activeLocked 要在调用方事务里调（先锁客户行）");
    }
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM restriction r WHERE r.customer_id=? AND r.type=? AND r.status='ACTIVE' FOR SHARE OF r",
        Integer.class, customerId, type);
    return n != null && n > 0;
  }

  /** 后台风控·客户限制列表（分页、数据范围按客户当前销售；路径写死 /api/admin/risk/restrictions）。 */
  public Paging.Page<Map<String, Object>> list(AdminContext ctx, Integer size, String after, String status) {
    return list(ctx, size, after, status, null, null, null);
  }

  /**
   * 风控页统计卡（原型 4 张，验收清单 N1.8 / N3.9；#269 审查 🟡5）：<b>现在生效中</b>的限制条数——总数和限制出金、冻结佣金、禁开新账号各几条。
   * 只按看的人的数据范围和能看的种类算（只有 FY-06 的只算冻结佣金），不跟状态、时间段筛选走（"生效中"是现在的状态，和列表上方"另有 N 条"同理）。
   */
  private Map<String, Object> activeCards(String where, List<Object> args) {
    Map<String, Object> cards = new java.util.LinkedHashMap<>();
    cards.put("active", 0L);
    for (String t : List.of(Restrictions.WITHDRAWAL, Restrictions.COMMISSION_FREEZE, Restrictions.OPEN_ACCOUNT_BAN)) cards.put(t, 0L);
    jdbc.query("SELECT r.type, COUNT(*) FROM restriction r JOIN customer c ON c.id=r.customer_id WHERE " + where + " AND r.status='ACTIVE' GROUP BY r.type",
        rs -> {
          long n = rs.getLong(2);
          cards.put("active", (Long) cards.get("active") + n);
          if (cards.containsKey(rs.getString(1))) cards.put(rs.getString(1), n);
        }, args.toArray());
    return cards;
  }

  /**
   * 同上，按加的时间筛（第 6 批 B6-9g LB-2 / AC-35-06 L14；"前端显式发"，span / from / to 都不给 = 不筛）。
   * 生效中的限制和 MT5 待处理提醒同一个写法（#135 审查 🔴1 方案 A，Amos 12-22 确认）：状态 = 生效中时"全部"真不限时间
   * （限制一直挡着出金 / 佣金，早于 12 个月也不能看不到），stats 回 olderActive（早于所选时间段的生效中条数，页面上方"另有 N 条"）。
   * EXPLAIN（测试库实测，表里只有 39 行）：优化器选全表扫 + filesort（行太少不值得走索引）；强制 V29 的 idx_restriction_added (added_at_utc, id) 时是
   * range + Backward index scan、不 filesort。行多时会不会自己选这个索引本机没法验证（推断会），不加索引。
   */
  public Paging.Page<Map<String, Object>> list(AdminContext ctx, Integer size, String after, String status, String span, String from, String to) {
    Paging p = Paging.of(size, after);
    DataScope.Clause scope = ctx.scope("c.sales_id");
    StringBuilder where = new StringBuilder(scope.sql());
    List<Object> args = new ArrayList<>(scope.args());
    // B5-8：没有 FK-02、只有 FY-06（冻结 / 解冻佣金）的只看冻结佣金
    if (!ctx.has("FK-02")) {
      where.append(" AND r.type=?");
      args.add(Restrictions.COMMISSION_FREEZE);
    }
    Map<String, Object> cards = activeCards(where.toString(), args);
    if (status != null && !status.isBlank()) {
      String s = status.strip().toUpperCase(Locale.ROOT);
      if (!"ACTIVE".equals(s) && !"RELEASED".equals(s)) throw new BizException(400, "STATUS_INVALID", "状态只能是 ACTIVE / RELEASED");
      where.append(" AND r.status=?"); args.add(s);
    }
    boolean active = status != null && "ACTIVE".equalsIgnoreCase(status.strip());
    app.crm.common.web.DayRange range = active && span != null && "all".equalsIgnoreCase(span.strip())
        ? app.crm.common.web.DayRange.ofAllowingAll(span, from, to, clock)
        : app.crm.common.web.DayRange.ofOptional(span, from, to, clock);
    Map<String, Object> stats = new java.util.LinkedHashMap<>();
    stats.put("cards", cards);
    if (active && range != null && range.from() == null) stats.put("olderActive", 0L);
    else if (active && range != null) {
      List<Object> older = new ArrayList<>(args);
      older.add(range.startUtc());
      stats.put("olderActive", jdbc.queryForObject("SELECT COUNT(*) FROM restriction r JOIN customer c ON c.id=r.customer_id WHERE " + where
          + " AND r.added_at_utc < ?", Long.class, older.toArray()));
    }
    if (range != null) {
      where.append(range.sql("r.added_at_utc"));
      args.addAll(range.args());
    }
    Long total = jdbc.queryForObject("SELECT COUNT(*) FROM restriction r JOIN customer c ON c.id=r.customer_id WHERE " + where,
        Long.class, args.toArray());
    List<Object> pageArgs = new ArrayList<>(args);
    String keyset = p.keyset(CURSOR, false, pageArgs);
    pageArgs.add(p.fetch());
    List<Map<String, Object>> items = jdbc.query("SELECT " + COLS + ", c.customer_no, c.name AS customer_name FROM restriction r"
        + " JOIN customer c ON c.id=r.customer_id WHERE " + where + keyset
        + " ORDER BY r.added_at_utc DESC, r.id DESC LIMIT ?", (rs, i) -> map(rs), pageArgs.toArray());
    String next = null;
    if (items.size() > p.size()) {
      items = new ArrayList<>(items.subList(0, p.size()));
      Map<String, Object> last = items.get(items.size() - 1);
      next = new Paging.Cursor((LocalDateTime) last.get("_at"), ((Number) last.get("id")).longValue()).encode();
    }
    items.forEach(m -> m.remove("_at"));
    return new Paging.Page<>(items, total == null ? 0 : total, p.size(), next, app.crm.common.web.DayRange.withRange(stats, range));
  }

  /**
   * 加限制：二次确认 + 原因必填；同一客户同一种限制已有生效中的 → 409「已在限制中」。
   * 挂起审批阶段的出金单，并记下本次挂起的 approvalId:suspendId，解除时只撤这些原因。
   */
  public Map<String, Object> add(AdminContext ctx, String customerNo, String type, String reason, boolean confirm) {
    if (!confirm) throw new BizException(400, "CONFIRM_REQUIRED", "请二次确认");
    String t = type == null ? "" : type.strip().toUpperCase(Locale.ROOT);
    if (!Restrictions.WITHDRAWAL.equals(t) && !Restrictions.COMMISSION_FREEZE.equals(t) && !Restrictions.OPEN_ACCOUNT_BAN.equals(t)) {
      throw new BizException(400, "RESTRICTION_TYPE_UNSUPPORTED", "只能加限制出金、冻结佣金、禁开新账号");
    }
    requirePerm(ctx, t, api(t, false), null);
    String why = checkReason(reason, "加限制原因必填");
    String no = customerNo == null ? "" : customerNo.strip();
    if (no.isEmpty()) throw new BizException(400, "CUSTOMER_NO_REQUIRED", "请填客户号");
    Map<String, Object> customer = visibleCustomerByNo(ctx, no);
    long customerId = ((Number) customer.get("id")).longValue();
    String customerNoValue = (String) customer.get("customer_no");
    String customerName = (String) customer.get("name");
    // 冻结佣金只对 IB（R-17-01）
    if (Restrictions.COMMISSION_FREEZE.equals(t) && !freeze.isIb(customerId)) throw new BizException(409, "NOT_IB", "这位客户不是 IB，不能冻结佣金");

    long id = Restrictions.OPEN_ACCOUNT_BAN.equals(t) ? tx.execute(s -> {
      // crm-regression-fix-a#1：禁开新账号只插一行限制、记审计，不挂任何单（出金、提佣照常）；开户时 MtOpenService 锁客户行后加锁读它。
      // 已经在开的开户单（已发给 MT5）不撤，照常出结论
      long newId = insertLocked(ctx, customerId, t, why);
      audit.write(new Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "风控", "restriction", String.valueOf(newId), "加限制", null,
          Map.of("status", "ACTIVE", "customerNo", customerNoValue, "type", t, "suspendedCount", 0, "customerName",
              customerName == null ? "" : customerName), null, ctx.ip(), why, true));
      return newId;
    }) : Restrictions.COMMISSION_FREEZE.equals(t) ? tx.execute(s -> {
      // B5-8：冻结佣金挂的是这位 IB 待审的提佣单（R-11-16），出金照常；两种限制分两个事务入口，锁顺序各走各的
      long newId = insertLocked(ctx, customerId, t, why);
      Audit.Actor actor = Audit.Actor.staff(ctx.staffId(), ctx.name());
      int suspendedCount = freeze.suspendForFreeze(customerId, why, actor);
      audit.write(new Entry(actor, "风控", "restriction", String.valueOf(newId), "加限制", null,
          Map.of("status", "ACTIVE", "customerNo", customerNoValue, "type", t, "suspendedCount", suspendedCount, "customerName",
              customerName == null ? "" : customerName), null, ctx.ip(), why, true));
      return newId;
    }) : tx.execute(s -> {
      long newId = insertLocked(ctx, customerId, t, why);
      Audit.Actor actor = Audit.Actor.staff(ctx.staffId(), ctx.name());

      // B4-6：审批阶段 + 待付款挂起都走 WithdrawalSuspendOps（先锁钱包，再出金单 / 审批单 / 原因行）。
      int suspendedCount = suspends.addForCustomer(customerId, WithdrawalSuspendOps.RISK, actor);
      audit.write(new Entry(actor, "风控", "restriction", String.valueOf(newId), "加限制", null,
          Map.of("status", "ACTIVE", "customerNo", customerNoValue, "type", t, "suspendedCount", suspendedCount, "customerName",
              customerName == null ? "" : customerName), null, ctx.ip(), why, true));
      return newId;
    });
    return byId(id);
  }

  /** 解除冻结佣金（B5-8）：锁钱包 → 已冻结的日结单逐张入账 → 提佣单撤挂起（回待领取，要重新领取）。和解除限制出金分开两个事务入口，锁顺序各走各的 */
  private void releaseCommission(AdminContext ctx, long id, Row peek, String why, List<String> txNos) {
    // 存量 #10（crm-gap-insert-legacy#1，主会话定 A）：两位 IB（相邻、id 大的那位一张资金单都没有）同时解冻，锁提佣单时锁的是同一段间隙、
    // 再各插"佣金入账"资金单 → 1213（SQL 两会话实测 12/20）。锁顺序不动，死锁时整个事务已回滚，重做一次；再死锁照常报错
    retryOnDeadlockOnce(() -> releaseCommissionOnce(ctx, id, peek, why, txNos));
  }

  /** 只对死锁（1213）重试、最多再做 1 次；调用方不能在事务里（外层事务回滚不了一半） */
  static void retryOnDeadlockOnce(Runnable work) {
    if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("死锁重试要在事务外调");
    }
    try {
      work.run();
    } catch (org.springframework.dao.PessimisticLockingFailureException e) {
      if (mysqlError(e) != DEADLOCK) throw e;
      work.run();
    }
  }

  static final int DEADLOCK = 1213;

  static int mysqlError(Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) if (t instanceof java.sql.SQLException q) return q.getErrorCode();
    return 0;
  }

  private void releaseCommissionOnce(AdminContext ctx, long id, Row peek, String why, List<String> txNos) {
    tx.executeWithoutResult(s -> {
      Audit.Actor actor = releaseLocked(ctx, id, peek, why);
      CommissionFreezeOps.Released r = freeze.releaseFreeze(peek.customerId(), txNos, actor);
      customers.addNotice(peek.customerId(), "E-20", "已恢复", "Restored",
          "你的佣金已解冻" + (r.amount().signum() > 0 ? "，冻结期间的佣金 " + r.amount().toPlainString() + " USDT 已入佣金钱包" : "") + "，可以继续申请提佣。",
          "Your commission has been unfrozen" + (r.amount().signum() > 0 ? "; " + r.amount().toPlainString() + " USDT from the frozen period has been credited to your"
              + " commission wallet" : "") + ". You can request commission withdrawals again.");
      securityAlert(ctx, peek, why, "解冻佣金", "Commission unfrozen", r.amount());
    });
  }

  /** 解除限制出金（B4-6） */
  /** 解除禁开新账号：只改限制行、记审计、发 E-48 提醒；没有挂起的单要撤，不发站内信（加的时候也没发） */
  private void releaseOpenBan(AdminContext ctx, long id, Row peek, String why) {
    tx.executeWithoutResult(s -> {
      releaseLocked(ctx, id, peek, why);
      securityAlert(ctx, peek, why, "解除禁开新账号", "New account ban lifted", null);
    });
  }

  private void releaseWithdrawal(AdminContext ctx, long id, Row peek, String why) {
    tx.executeWithoutResult(s -> {
      Audit.Actor actor = releaseLocked(ctx, id, peek, why);
      // B4-6：按代码撤审批阶段 + 待付款两张表的原因；旧的 suspended_pairs 只作历史记录。
      suspends.removeForCustomer(peek.customerId(), WithdrawalSuspendOps.RISK, actor);
      customers.addNotice(peek.customerId(), "E-20", "已恢复", "Restored",
          "你的出金限制已解除，可以继续提交出金申请。", "Your withdrawal restriction has been lifted. You can submit withdrawal requests again.");
      securityAlert(ctx, peek, why, "解除限制出金", "Withdrawal restriction lifted", null);
    });
  }

  /**
   * E-48（技术方案 98 的 N13"风控解除立即提醒"）：和解除同一事务，只发 SECURITY_ALERT_EMAILS；只提醒、不拦。解冻佣金时写入账了多少。
   * 解除原因是员工写的，经模板转义、按 VAR_MAX 截断（detail 500）。
   */
  private void securityAlert(AdminContext ctx, Row peek, String why, String whatZh, String whatEn, java.math.BigDecimal credited) {
    String no = app.crm.customer.api.CustomerNo.display(peek.customerNo());
    // 金额固定两位小数（说明书 32 的 TZ-4）
    String money = credited == null ? null : credited.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
    String moneyZh = credited != null && credited.signum() > 0 ? "，冻结期间的佣金 " + money + " USDT 已入账" : "";
    String moneyEn = credited != null && credited.signum() > 0 ? "; " + money + " USDT from the frozen period credited" : "";
    mailer.alert(app.crm.notify.api.TemplateKey.N13_ALERT, app.crm.notify.api.MailVars.of()
        .put("what", "风控" + whatZh + "：客户 " + no, whatEn + ": customer " + no)
        .put("detail", "客户 " + no + " 的" + whatZh + "已由 " + ctx.name() + "（员工号 " + ctx.staffId() + "）解除" + moneyZh + "。原因：" + why,
            whatEn + " for customer " + no + " by " + ctx.name() + " (staff ID " + ctx.staffId() + ")" + moneyEn + ". Reason: " + why));
  }

  /** 解除的共同部分（在调用方事务里）：先锁客户行，再改 restriction（"客户限制"层，排在客户行之后；只写不加锁读），记审计；返回操作人 */
  private Audit.Actor releaseLocked(AdminContext ctx, long id, Row peek, String why) {
    lockCustomer(peek.customerId());
    LocalDateTime now = ClockConfig.utc(clock);
    Audit.Actor actor = Audit.Actor.staff(ctx.staffId(), ctx.name());
    int changed = jdbc.update("UPDATE restriction SET status='RELEASED', released_by_type='STAFF', released_by_id=?, released_by_name=?,"
        + " released_at_utc=?, release_reason=?, updated_at=? WHERE id=? AND status='ACTIVE'",
        ctx.staffId(), ctx.name(), now, why, now, id);
    if (changed != 1) throw new BizException(409, "RESTRICTION_NOT_ACTIVE", "这条限制已经解除");
    audit.write(new Entry(actor, "风控", "restriction", String.valueOf(id), "解除限制", Map.of("status", "ACTIVE"),
        Map.of("status", "RELEASED", "customerNo", peek.customerNo(), "type", peek.type()), null, ctx.ip(), why, true));
    return actor;
  }

  /** 加限制的共同部分（在调用方事务里）：先锁客户行（同一客户的限制操作串行；锁顺序在钱包 / 出金单 / 审批单之前，Q1 A），查重，插一行，返回编号 */
  private long insertLocked(AdminContext ctx, long customerId, String t, String why) {
    // 先锁客户行：同一客户的限制操作串行；锁顺序在钱包 / 出金单 / 审批单之前（Q1 A）
    lockCustomer(customerId);
    // 存量 #9（crm-gap-insert-legacy#1）：不再先"COUNT … FOR SHARE"查重——两位相邻、都没有生效限制的客户同时加，各拿同一段间隙锁再插 → 1213
    // （SQL 两会话实测 12/20）。直接插，靠 uk_restriction_active（生效时 = customer_id:type）判重，撞了照旧回 409「已在限制中」。
    // 插是当前读，不定快照（规则 15 原来要防的普通读快照这里没有了）
    LocalDateTime now = ClockConfig.utc(clock);
    KeyHolder keys = new GeneratedKeyHolder();
    try {
      jdbc.update(con -> {
        PreparedStatement ps = con.prepareStatement("INSERT INTO restriction (customer_id, type, status, reason, added_by_type, added_by_id,"
            + " added_by_name, added_at_utc, created_at, updated_at) VALUES (?,?,'ACTIVE',?,'STAFF',?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS);
        ps.setLong(1, customerId);
        ps.setString(2, t);
        ps.setString(3, why);
        ps.setLong(4, ctx.staffId());
        ps.setString(5, ctx.name());
        ps.setObject(6, now);
        ps.setObject(7, now);
        ps.setObject(8, now);
        return ps;
      }, keys);
    } catch (DuplicateKeyException e) {
      throw new BizException(409, "ALREADY_RESTRICTED", "已在限制中");
    }
    return keys.getKey().longValue();
  }

  /** 解除限制：原因必填；挂起的单回待领取（要重新领取），客户收站内信「已恢复」，冻结金额不动。 */
  /** 解除走错路径时的提示：按这条限制的实际种类说该用哪个入口 */
  static String mismatchText(String type) {
    return switch (type) {
      case Restrictions.COMMISSION_FREEZE -> "这条是冻结佣金，请用解除冻结佣金";
      case Restrictions.OPEN_ACCOUNT_BAN -> "这条是禁开新账号，请在客户限制里解除（和限制出金同一个入口）";
      default -> "这条是限制出金，请用解除限制出金";
    };
  }

  /**
   * 解除（B5-8：按种类拆了路径，{@code routeType} 是调用的路径对应的种类）。权限按这条限制的种类卡（不够 → 403 + 审计"越权访问"），
   * 种类和路径不符 → 409 {@code RESTRICTION_TYPE_MISMATCH}。
   */
  public Map<String, Object> release(AdminContext ctx, long id, String routeType, String reason, boolean confirm) {
    if (!confirm) throw new BizException(400, "CONFIRM_REQUIRED", "请二次确认");
    String why = checkReason(reason, "解除原因必填");
    Row peek = byIdRow(id);
    if (peek == null) throw new BizException(404, "RESTRICTION_NOT_FOUND", "没有这条限制");
    // 先核数据范围（和不存在同一个 404、记越权访问），再判状态、种类、权限（crm-batch-b#1：以前先判"已经解除"，范围外的单号能按 409 探出状态）
    if (!inScope(ctx, peek.customerId())) {
      audit.writeAlone(new Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), DENIED_CATEGORY, "restriction", String.valueOf(id), "越权访问", null, null,
          Map.of("api", api(routeType, true), "why", "不在数据范围"), ctx.ip(), null, false));
      throw new BizException(404, "RESTRICTION_NOT_FOUND", "没有这条限制");
    }
    if (!"ACTIVE".equals(peek.status())) throw new BizException(409, "RESTRICTION_NOT_ACTIVE", "这条限制已经解除");
    requirePerm(ctx, peek.type(), api(routeType, true), id);
    // 禁开新账号和限制出金走同一个解除路径（/api/admin/risk/restrictions/{id}/release）
    boolean sameRoute = peek.type().equals(routeType)
        || (Restrictions.WITHDRAWAL.equals(routeType) && Restrictions.OPEN_ACCOUNT_BAN.equals(peek.type()));
    if (!sameRoute) {
      // #269 审查 🟡3：按这条限制的实际种类说（以前非冻结佣金一律说"限制出金"，禁开新账号也这样说）
      throw new BizException(409, "RESTRICTION_TYPE_MISMATCH", mismatchText(peek.type()), Map.of("type", peek.type()));
    }
    boolean commission = Restrictions.COMMISSION_FREEZE.equals(peek.type());
    // B7-2（#150 🔴1）：解冻会把冻结期间的日结佣金一次入佣金钱包——恢复数据待确认时 409，限制不撤、不取单号、不入账
    if (commission) restore.requireOpen("解除佣金冻结");
    // 冻结期间的日结单解冻时一次入账、每张一条"佣金入账"资金单（R-17-05）：单号在事务外先取好
    List<String> txNos = commission ? freeze.reserveTxNos(peek.customerId()) : List.of();

    if (commission) releaseCommission(ctx, id, peek, why, txNos);
    else if (Restrictions.OPEN_ACCOUNT_BAN.equals(peek.type())) releaseOpenBan(ctx, id, peek, why);
    else releaseWithdrawal(ctx, id, peek, why);
    return byId(id);
  }

  /** 越权访问审计的类别：和权限点被拒（AdminInterceptor）同一个 */
  static final String DENIED_CATEGORY = "账号与权限";

  /** 按种类拆开的写接口路径（B5-8，B171：写接口一个路径只标一个权限点） */
  static String api(String type, boolean release) {
    String base = Restrictions.COMMISSION_FREEZE.equals(type) ? "/api/admin/risk/commission-freezes" : "/api/admin/risk/restrictions";
    return "POST " + base + (release ? "/{id}/release" : "");
  }

  /**
   * 限制出金要 FK-01，冻结佣金要 FY-06（AC-17-54）。接口上已按路径只标一个权限点，这里按这条限制的种类再卡一次（解除时路径和行的种类可能不符）；
   * 不够 → 和拦截器一样单独事务记一条审计"越权访问"（不随业务回滚），再 403。在任何写之前调。
   */
  private void requirePerm(AdminContext ctx, String type, String api, Long objectId) {
    String need = Restrictions.COMMISSION_FREEZE.equals(type) ? "FY-06" : "FK-01";
    if (ctx.has(need)) return;
    audit.writeAlone(new Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), DENIED_CATEGORY, null, objectId == null ? null : String.valueOf(objectId),
        "越权访问", null, null, Map.of("api", api, "perm", need), ctx.ip(), null, false));
    throw new BizException(403, "FORBIDDEN", "没有权限", Map.<String, Object>of("perm", need));
  }

  /** 锁客户行（客户层；LockOrder 认的是具体 SQL，不认 Customers 接口方法，所以这里直接写。表只读，写仍归 customer 模块）。 */
  /**
   * 第 7 批 B7-5：系统加"恢复后差异"限制（R-43-08）：先锁客户行、查重、插一行（经办人"系统"），这个客户待审 / 待付款的出金挂"恢复后差异"原因
   * （同风控加限制出金：钱包 → 出金单 / 审批单 → 原因行），记审计。不发站内信 / 提醒（提醒由孤儿差异那边发高级提醒）。
   */
  @Override
  public boolean addBySystem(long customerId, String type, String reason) {
    requireSystemType(type);
    requireTx();
    // 客户行由调用方先锁（接口注释；调用方锁客户行后先加锁读对账差异，这里再锁客户行会违反全局锁顺序）
    // 存量 #8（crm-gap-insert-legacy#1，同 insertLocked）：直接插，靠 uk_restriction_active 判重，撞了返回 false（同以前）
    LocalDateTime now = ClockConfig.utc(clock);
    String why = reason == null ? "" : (reason.length() > 500 ? reason.substring(0, 500) : reason);
    KeyHolder keys = new GeneratedKeyHolder();
    try {
      jdbc.update(con -> {
        PreparedStatement ps = con.prepareStatement("INSERT INTO restriction (customer_id, type, status, reason, added_by_type, added_by_id,"
            + " added_by_name, added_at_utc, created_at, updated_at) VALUES (?,?,'ACTIVE',?,'SYSTEM',NULL,'系统',?,?,?)", Statement.RETURN_GENERATED_KEYS);
        ps.setLong(1, customerId);
        ps.setString(2, type);
        ps.setString(3, why);
        ps.setObject(4, now);
        ps.setObject(5, now);
        ps.setObject(6, now);
        return ps;
      }, keys);
    } catch (DuplicateKeyException e) {
      return false;
    }
    long id = keys.getKey().longValue();
    Audit.Actor actor = Audit.Actor.system();
    int suspended = suspends.addForCustomer(customerId, WithdrawalSuspendOps.RESTORE_DIFF, actor);
    audit.write(new Entry(actor, "风控", "restriction", String.valueOf(id), "加限制", null,
        Map.of("status", "ACTIVE", "type", type, "customerId", customerId, "suspendedCount", suspended), null, null, why, true));
    return true;
  }

  /**
   * 第 7 批 B7-5：系统撤"恢复后差异"限制（这个客户的孤儿差异全部已处理后）：先锁客户行，条件更新只撤还在的那一条，撤出金上的同名挂起原因，
   * 记审计（经办人"系统"）；<b>不发 E-48</b>（只记审计，R-43-08）。别的限制不动。
   */
  @Override
  public List<Long> activeCustomers(String type) {
    return jdbc.queryForList("SELECT DISTINCT customer_id FROM restriction WHERE type=? AND status='ACTIVE' ORDER BY customer_id", Long.class, type);
  }

  @Override
  public boolean releaseBySystem(long customerId, String type, String reason) {
    requireSystemType(type);
    requireTx();
    // 客户行由调用方先锁（同 addBySystem）
    LocalDateTime now = ClockConfig.utc(clock);
    String why = reason == null ? "" : (reason.length() > 500 ? reason.substring(0, 500) : reason);
    // 加锁读（规则 15）：要撤的那一行先锁上，之后 removeForCustomer 锁钱包 / 出金单再读的不会是锁之前的快照
    List<Long> ids = jdbc.queryForList("SELECT r.id FROM restriction r WHERE r.customer_id=? AND r.type=? AND r.status='ACTIVE' ORDER BY r.id FOR UPDATE OF r",
        Long.class, customerId, type);
    int changed = jdbc.update("UPDATE restriction SET status='RELEASED', released_by_type='SYSTEM', released_by_id=NULL, released_by_name='系统',"
        + " released_at_utc=?, release_reason=?, updated_at=? WHERE customer_id=? AND type=? AND status='ACTIVE'", now, why, now, customerId, type);
    if (changed == 0) return false;
    Audit.Actor actor = Audit.Actor.system();
    int removed = suspends.removeForCustomer(customerId, WithdrawalSuspendOps.RESTORE_DIFF, actor);
    audit.write(new Entry(actor, "风控", "restriction", ids.isEmpty() ? String.valueOf(customerId) : String.valueOf(ids.get(0)), "解除限制",
        Map.of("status", "ACTIVE"), Map.of("status", "RELEASED", "type", type, "customerId", customerId, "unsuspendedCount", removed), null, null, why, true));
    return true;
  }

  private static void requireSystemType(String type) {
    if (!Restrictions.RESTORE_DIFF.equals(type)) throw new IllegalArgumentException("系统只加 / 撤恢复后差异限制：" + type);
  }

  private static void requireTx() {
    if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new org.springframework.transaction.IllegalTransactionStateException("系统加 / 撤限制要在调用方事务里调");
    }
  }

  private void lockCustomer(long customerId) {
    List<String> rows = jdbc.query("SELECT c.status FROM customer c WHERE c.id=? FOR UPDATE OF c", (rs, i) -> rs.getString(1), customerId);
    if (rows.isEmpty()) throw new BizException(404, "CUSTOMER_NOT_FOUND", "没有这个客户");
    app.crm.customer.api.CustomerLocks.registerHeld(customerId, rows.get(0));
  }

  private Map<String, Object> visibleCustomerByNo(AdminContext ctx, String customerNo) {
    DataScope.Clause scope = ctx.scope("c.sales_id");
    List<Map<String, Object>> rows = jdbc.query("SELECT c.id, c.customer_no, c.name FROM customer c WHERE " + scope.sql() + " AND c.customer_no=?",
        (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong("id"));
          m.put("customer_no", rs.getString("customer_no"));
          m.put("name", rs.getString("name"));
          return m;
        }, append(scope.args(), customerNo));
    if (rows.isEmpty()) throw new BizException(404, "CUSTOMER_NOT_FOUND", "没有这个客户");
    return rows.get(0);
  }

  private boolean inScope(AdminContext ctx, long customerId) {
    DataScope.Clause scope = ctx.scope("c.sales_id");
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM customer c WHERE " + scope.sql() + " AND c.id=?", Integer.class,
        append(scope.args(), customerId));
    return n != null && n > 0;
  }

  private Map<String, Object> byId(long id) {
    Row r = byIdRow(id);
    if (r == null) throw new BizException(404, "RESTRICTION_NOT_FOUND", "没有这条限制");
    Map<String, Object> m = toMap(r);
    Map<String, Object> c = jdbc.query("SELECT customer_no, name FROM customer WHERE id=?", rs -> rs.next()
        ? Map.<String, Object>of("customerNo", rs.getString(1), "customerName", rs.getString(2) == null ? "" : rs.getString(2)) : Map.of(), r.customerId());
    m.putAll(c);
    return m;
  }

  private Row byIdRow(long id) {
    List<Row> rows = jdbc.query("SELECT " + COLS + ", c.customer_no, c.name AS customer_name FROM restriction r"
        + " JOIN customer c ON c.id=r.customer_id WHERE r.id=?", (rs, i) -> {
          Row x = mapRow(rs);
          return new Row(x.id(), x.customerId(), x.type(), x.status(), x.reason(), x.addedByType(), x.addedById(), x.addedByName(),
              x.addedAt(), x.releasedByType(), x.releasedById(), x.releasedByName(), x.releasedAt(), x.releaseReason(), x.suspendedPairs(),
              rs.getString("customer_no"), rs.getString("customer_name"));
        }, id);
    return rows.isEmpty() ? null : rows.get(0);
  }

  private Map<String, Object> map(java.sql.ResultSet rs) throws java.sql.SQLException {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("id", rs.getLong("id"));
    m.put("customerId", rs.getLong("customer_id"));
    m.put("type", rs.getString("type"));
    m.put("status", rs.getString("status"));
    m.put("reason", app.crm.common.text.WalletMask.mask(rs.getString("reason"))); // LB-11（crm-scope-fix#2）
    m.put("addedByType", rs.getString("added_by_type"));
    m.put("addedById", rs.getObject("added_by_id"));
    m.put("addedByName", rs.getString("added_by_name"));
    m.put("addedAt", rs.getObject("added_at_utc", LocalDateTime.class));
    m.put("releasedByType", rs.getString("released_by_type"));
    m.put("releasedById", rs.getObject("released_by_id"));
    m.put("releasedByName", rs.getString("released_by_name"));
    m.put("releasedAt", rs.getObject("released_at_utc", LocalDateTime.class));
    m.put("releaseReason", rs.getString("release_reason"));
    m.put("_at", rs.getObject("added_at_utc", LocalDateTime.class));
    try {
      m.put("customerNo", rs.getString("customer_no"));
      m.put("customerName", rs.getString("customer_name"));
    } catch (java.sql.SQLException ignore) {
      // CURSOR 的列表查询没有 join 客户时不会走到这里；视图查询会补
    }
    return m;
  }

  private static Map<String, Object> toMap(Row r) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("id", r.id());
    m.put("customerId", r.customerId());
    m.put("type", r.type());
    m.put("status", r.status());
    m.put("reason", app.crm.common.text.WalletMask.mask(r.reason())); // LB-11（crm-scope-fix#2）
    m.put("addedByType", r.addedByType());
    m.put("addedById", r.addedById());
    m.put("addedByName", r.addedByName());
    m.put("addedAt", r.addedAt());
    m.put("releasedByType", r.releasedByType());
    m.put("releasedById", r.releasedById());
    m.put("releasedByName", r.releasedByName());
    m.put("releasedAt", r.releasedAt());
    m.put("releaseReason", r.releaseReason());
    m.put("customerNo", r.customerNo());
    m.put("customerName", r.customerName());
    return m;
  }

  private static Row mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
    return new Row(rs.getLong("id"), rs.getLong("customer_id"), rs.getString("type"), rs.getString("status"), rs.getString("reason"),
        rs.getString("added_by_type"), rs.getObject("added_by_id", Long.class), rs.getString("added_by_name"),
        rs.getObject("added_at_utc", LocalDateTime.class), rs.getString("released_by_type"),
        rs.getObject("released_by_id", Long.class), rs.getString("released_by_name"),
        rs.getObject("released_at_utc", LocalDateTime.class), rs.getString("release_reason"), rs.getString("suspended_pairs"),
        rs.getString("customer_no"), rs.getString("customer_name"));
  }

  private static String checkReason(String reason, String emptyMessage) {
    if (reason == null || reason.isBlank()) throw new BizException(400, "REASON_REQUIRED", emptyMessage);
    String r = reason.strip();
    if (r.codePointCount(0, r.length()) > 500) throw new BizException(400, "REASON_TOO_LONG", "原因最多 500 个字");
    return r;
  }

  private static List<Pair> pairs(String s) {
    List<Pair> out = new ArrayList<>();
    if (s == null || s.isBlank()) return out;
    for (String x : s.split(",")) {
      String[] p = x.split(":");
      if (p.length == 2) {
        try {
          out.add(new Pair(Long.parseLong(p[0]), Long.parseLong(p[1])));
        } catch (NumberFormatException ignore) {
          // 坏数据不影响解除限制：跳过这一条
        }
      }
    }
    return out;
  }

  private static Object[] append(List<Object> args, Object last) {
    Object[] out = new Object[args.size() + 1];
    for (int i = 0; i < args.size(); i++) out[i] = args.get(i);
    out[args.size()] = last;
    return out;
  }

  private record Pair(long approvalId, long suspendId) {}

  private record Row(long id, long customerId, String type, String status, String reason, String addedByType, Long addedById,
      String addedByName, LocalDateTime addedAt, String releasedByType, Long releasedById, String releasedByName, LocalDateTime releasedAt,
      String releaseReason, String suspendedPairs, String customerNo, String customerName) {}
}
