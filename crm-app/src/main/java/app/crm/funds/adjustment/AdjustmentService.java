package app.crm.funds.adjustment;

import app.crm.common.money.Amounts;
import app.crm.admin.api.AdminContext;
import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalCenter;
import app.crm.approval.api.Reviewer;
import app.crm.common.audit.Audit;
import app.crm.common.audit.AuditQuery;
import app.crm.common.docno.DocNoAllocator;
import app.crm.common.error.BizException;
import app.crm.common.time.ServerTime;
import app.crm.common.web.DataScope;
import app.crm.common.web.Paging;
import app.crm.customer.api.Customers;
import app.crm.funds.api.AdjustmentOps;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxType;
import app.crm.funds.api.NewFundTx;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import app.crm.funds.api.WithdrawalSuspendOps;
import app.crm.funds.withdraw.WithdrawalRepo;
import app.crm.funds.transfer.TransferService;
import app.crm.ib.api.IbTrees;
import app.crm.restore.api.RestoreGate;
import app.crm.recon.api.ReconDiffs;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * B4-3 调账（R-13-08 / R-13-09、技术方案 7.6）。
 *
 * <p>发起只建单 + 建审批单，不冻结；通过才动钱：普通加 credit（先还欠款）、普通减 debit（再查一次可用）、扣回 claw
 * （扣到可用 0，余下记欠款）。审批人不能是发起人由审批中心统一拦。扣回类从对账差异发起，差异状态跟着走。
 */
@Service
public class AdjustmentService implements AdjustmentOps {
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AdjustmentService.class);
  private static final Paging.CursorCols CURSOR = new Paging.CursorCols("fund_tx", "f", "created_at", "id");

  private final AdjustmentRepo repo;
  private final FundTxService funds;
  private final WalletOps wallet;
  private final Wallets wallets;
  private final ReconDiffs reconDiffs;
  private final IbTrees ibTrees;
  private final TransferService transfers;
  private final ApprovalCenter approvals;
  private final Customers customers;
  private final DocNoAllocator docNo;
  private final Audit audit;
  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final TransactionTemplate tx;
  private final org.springframework.context.ApplicationEventPublisher events;
  /** 第 7 批 B7-2：恢复数据待确认时审批通过只记"已通过·等执行"，不动钱（R-43-01） */
  private final RestoreGate restore;
  /** 第 7 批 B7-4 ②（crm-batch-b#5）：执行失败·可用不足发高级提醒（提醒邮箱"资金单状态不明"那一类，同 E-43） */
  private final app.crm.alert.api.AlertRecipients alertRecipients;
  private final app.crm.notify.api.TemplateMailer mailer;

  public AdjustmentService(AdjustmentRepo repo, FundTxService funds, WalletOps wallet, Wallets wallets, ReconDiffs reconDiffs,
      TransferService transfers, ApprovalCenter approvals, Customers customers, DocNoAllocator docNo, Audit audit, JdbcTemplate jdbc,
      Clock clock, PlatformTransactionManager txm, org.springframework.context.ApplicationEventPublisher events, IbTrees ibTrees,
      RestoreGate restore, app.crm.alert.api.AlertRecipients alertRecipients, app.crm.notify.api.TemplateMailer mailer) {
    this.alertRecipients = alertRecipients;
    this.mailer = mailer;
    this.restore = restore;
    this.repo = repo;
    this.ibTrees = ibTrees;
    this.funds = funds;
    this.wallet = wallet;
    this.wallets = wallets;
    this.reconDiffs = reconDiffs;
    this.transfers = transfers;
    this.approvals = approvals;
    this.customers = customers;
    this.docNo = docNo;
    this.audit = audit;
    this.jdbc = jdbc;
    this.clock = clock;
    this.tx = new TransactionTemplate(txm);
    this.events = events;
  }

  @Override
  public long create(AdminContext ctx, String customerNo, String direction, BigDecimal amount, String source, Long reconDiffId,
      String reason) {
    if (customerNo == null || customerNo.isBlank()) throw new BizException(400, "CUSTOMER_REQUIRED", "客户号必填");
    long customerId = visibleCustomerNo(ctx, customerNo.strip());
    return createForCustomer(ctx, customerId, direction, amount, source, reconDiffId, reason);
  }

  /**
   * 后台发起调账，选钱包（第 5 批 B5-8，R-11-18 / 38 的 F17：佣金钱包调账）：{@code walletKind} 空 = 主钱包；{@code COMMISSION} = 佣金钱包，
   * 普通调账只动"可提"（余额 − 冻结，在审提佣单冻结的钱不动），扣回类扣到可提为 0、剩下记佣金钱包欠款（{@code WalletOps.claw}）。
   */
  public long create(AdminContext ctx, String customerNo, String walletKind, String direction, BigDecimal amount, String source, Long reconDiffId,
      String reason) {
    if (customerNo == null || customerNo.isBlank()) throw new BizException(400, "CUSTOMER_REQUIRED", "客户号必填");
    String kind = walletKind == null || walletKind.isBlank() ? Wallets.MAIN : walletKind.strip().toUpperCase(java.util.Locale.ROOT);
    if (!Wallets.MAIN.equals(kind) && !Wallets.COMMISSION.equals(kind)) throw new BizException(400, "WALLET_KIND_INVALID", "钱包只能选主钱包或佣金钱包");
    long customerId = visibleCustomerNo(ctx, customerNo.strip());
    return createInternal(ctx, customerId, kind, direction, amount, source, reconDiffId, reason, false);
  }

  @Override
  public long createForCustomer(AdminContext ctx, long customerId, String direction, BigDecimal amount, String source, Long reconDiffId,
      String reason) {
    return createInternal(ctx, customerId, Wallets.MAIN, direction, amount, source, reconDiffId, reason, false);
  }

  @Override
  public long createMakeupForCustomer(AdminContext ctx, long customerId, BigDecimal amount, String reason) {
    return createInternal(ctx, customerId, Wallets.MAIN, ADD, amount, NORMAL, null, reason, true);
  }

  private long createInternal(AdminContext ctx, long customerId, String kind, String direction, BigDecimal amount, String source, Long reconDiffId,
      String reason, boolean makeup) {
    String dir = normalizeDirection(direction);
    String src = normalizeSource(source);
    BigDecimal amt = amount(amount);
    String why = reason(reason);
    if (NORMAL.equals(src) && reconDiffId != null) throw new BizException(400, SOURCE_INVALID, "普通调账不能关联对账差异");
    if (CLAWBACK.equals(src)) {
      if (!SUBTRACT.equals(dir)) throw new BizException(400, DIRECTION_INVALID, "扣回类调账只能减钱");
      if (reconDiffId == null) throw new BizException(400, DIFF_REQUIRED, "扣回类调账必须关联对账差异");
    }
    if (ADD_BACK.equals(src)) {
      if (!ADD.equals(dir)) throw new BizException(400, DIRECTION_INVALID, "补加类调账只能加钱");
      if (reconDiffId == null) throw new BizException(400, DIFF_REQUIRED, "补加类调账必须关联对账差异");
    }
    Customers.Customer customer = customers.get(customerId);
    if (!visible(ctx, customerId)) throw new BizException(404, "CUSTOMER_NOT_FOUND", "客户不存在");
    String diffType = reconDiffId == null ? null : checkDiff(ctx, reconDiffId, customerId, kind, amt, src);
    wallets.ensureBoth(customerId); // 事务外（crm-wallet-odku-deadlock#1：createBoth 只许注册和 ensureBoth 调）
    if (NORMAL.equals(src) && SUBTRACT.equals(dir)) {
      WalletOps.State state = wallet.read(customerId, kind);
      if (state.available().compareTo(amt) < 0) {
        throw new BizException(400, WalletOps.AVAILABLE_INSUFFICIENT, "不能调成负数");
      }
    }

    String txNo = docNo.next(FundTxType.ADJUSTMENT.docNoType(), ServerTime.serverDay(clock.instant()));
    String aprNo = approvals.allocateNo();
    Audit.Actor actor = Audit.Actor.staff(ctx.staffId(), ctx.name());
    NewFundTx cmd = NewFundTx.of(FundTxType.ADJUSTMENT).customer(customerId).amount(amt).walletKind(kind)
        .source(src).reason(why).actor(actor).txNo(txNo);
    // 审批摘要：客户没有姓名时用客户号（crm-sysparam-fix#1 第 3 项，回归 R4 看到"null · +10.00"）
    String summary = customer.auditName() + " · " + (ADD.equals(dir) ? "+" : "-") + amt.setScale(2).toPlainString() + " · " + why;
    if (summary.codePointCount(0, summary.length()) > 200) summary = summary.substring(0, summary.offsetByCodePoints(0, 200));
    // crm-batch-b#7：从差异发起的带上差异编号（建单后不变），审批处理器锁差异、判"导入 / 记录这条差异的人不能审"用（锁顺序：客户行 → 对账差异 → 资金单）
    String payload = "{\"direction\":\"" + dir + "\",\"source\":\"" + src + "\",\"customerId\":" + customerId
        + (reconDiffId == null ? "" : ",\"reconDiffId\":" + reconDiffId) + "}";
    final String summaryFinal = summary;
    return tx.execute(s -> {
      // 第 6 批 B6-3：从差异发起时第一句是差异的条件更新（只有本人领取的、处理中的才行），锁顺序 差异 → 调账资金单 → 审批单；
      // 之前不做普通读（RR 快照）
      if (reconDiffId != null && !reconDiffs.beginAdjustment(reconDiffId, customerId, ctx.staffId(), ctx.superAdmin())) {
        throw new BizException(409, DIFF_STATE, "这条差异要先由你领取、处理中才能发起调账（别人领取的、已经处理或在等别的调账的都不行）");
      }
      FundTx fund = funds.createInTx(cmd);
      repo.insert(fund.id(), dir, src, reconDiffId, ctx.staffId());
      if (makeup) jdbc.update("UPDATE fund_tx SET makeup=1 WHERE id=?", fund.id());
      if (reconDiffId != null) reconDiffs.attachAdjustment(reconDiffId, fund.id());
      approvals.createWithNo(aprNo, AdjustmentApprovalHandler.TYPE, String.valueOf(fund.id()), summaryFinal, payload,
          Approval.BY_STAFF, ctx.staffId(), ctx.name(), actor, ctx.ip());
      Map<String, Object> after = new LinkedHashMap<>();
      after.put("txNo", fund.txNo());
      after.put("type", FundTxType.ADJUSTMENT.name());
      after.put("status", fund.status().name());
      after.put("amount", amt.setScale(2).toPlainString());
      after.put("direction", dir);
      after.put("source", src);
      after.put("walletKind", kind);
      after.put("reconDiffId", reconDiffId);
      after.put("makeup", makeup);
      // #355 审查 🟢1：孤儿成交是"比对记下"，不是"导入"，按差异类型给话（类型是 checkDiff 事务外读的，记下后不变）
      if (reconDiffId != null && ctx.superAdmin() && reconDiffs.importedBy(reconDiffId, ctx.staffId())) {
        after.put("adminAlone", ReconDiffs.RESTORE_ORPHAN_DEAL.equals(diffType) ? "管理员单人完成（比对记下这条孤儿成交的也是本人）" : "管理员单人完成（导入这条孤儿付款的也是本人）");
      }
      audit.write(new Audit.Entry(actor, AuditQuery.FUNDS, "fund_tx", String.valueOf(fund.id()), "发起调账", null, after, null,
          ctx.ip(), why, true));
      return fund.id();
    });
  }

  @Override
  public Paging.Page<Map<String, Object>> list(AdminContext ctx, Integer size, String after, String status, String source) {
    return list(ctx, size, after, status, source, null, null, null);
  }

  /** B6-9 LB-2：按发起时间 {@code f.created_at} 筛（span / from / to 都空不筛） */
  public Paging.Page<Map<String, Object>> list(AdminContext ctx, Integer size, String after, String status, String source, String span, String from,
      String to) {
    app.crm.common.web.DayRange range = app.crm.common.web.DayRange.ofOptional(span, from, to, clock);
    Paging p = Paging.of(size, after);
    DataScope.Clause scope = ctx.scope("c.sales_id");
    StringBuilder where = new StringBuilder(scope.sql());
    List<Object> args = new ArrayList<>(scope.args());
    if (status != null && !status.isBlank()) {
      where.append(" AND f.status=?"); args.add(status.strip().toUpperCase(Locale.ROOT));
    }
    if (source != null && !source.isBlank()) {
      where.append(" AND f.adj_source=?"); args.add(source.strip().toUpperCase(Locale.ROOT));
    }
    if (range != null) {
      where.append(range.sql("f.created_at"));
      args.addAll(range.args());
    }
    Long total = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx f"
        + " JOIN customer c ON c.id=f.customer_id WHERE f.type='ADJUSTMENT' AND " + where, Long.class, args.toArray());
    List<Object> pageArgs = new ArrayList<>(args);
    String keyset = p.keyset(CURSOR, false, pageArgs);
    pageArgs.add(p.fetch());
    List<Map<String, Object>> items = jdbc.query("SELECT f.id, f.tx_no, f.status, f.amount, f.reason, f.created_at,"
        + " c.customer_no, c.name AS customer_name, f.adj_direction AS direction, f.adj_source AS adj_source, f.recon_diff_id,"
        + " f.actual_amount, f.debt_amount, f.wallet_kind FROM fund_tx f"
        + " JOIN customer c ON c.id=f.customer_id WHERE f.type='ADJUSTMENT' AND " + where + keyset
        + " ORDER BY f.created_at DESC, f.id DESC LIMIT ?", (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong("id"));
          m.put("txNo", rs.getString("tx_no"));
          m.put("customerNo", rs.getString("customer_no"));
          m.put("customerName", rs.getString("customer_name"));
          m.put("status", rs.getString("status"));
          m.put("amount", rs.getBigDecimal("amount"));
          m.put("direction", rs.getString("direction"));
          m.put("source", rs.getString("adj_source"));
          m.put("walletKind", Wallets.COMMISSION.equals(rs.getString("wallet_kind")) ? Wallets.COMMISSION : Wallets.MAIN);
          m.put("reason", app.crm.common.text.WalletMask.mask(rs.getString("reason"))); // LB-11（crm-scope-fix#2）
          m.put("reconDiffId", rs.getObject("recon_diff_id", Long.class));
          m.put("actualAmount", rs.getBigDecimal("actual_amount"));
          m.put("debtAmount", rs.getBigDecimal("debt_amount"));
          m.put("createdAt", rs.getObject("created_at", LocalDateTime.class));
          m.put("_at", rs.getObject("created_at", LocalDateTime.class));
          return m;
        }, pageArgs.toArray());
    String next = null;
    if (items.size() > p.size()) {
      items = new ArrayList<>(items.subList(0, p.size()));
      Map<String, Object> last = items.get(items.size() - 1);
      next = new Paging.Cursor((LocalDateTime) last.get("_at"), ((Number) last.get("id")).longValue()).encode();
    }
    items.forEach(m -> m.remove("_at"));
    return new Paging.Page<>(items, total == null ? 0 : total, p.size(), next, app.crm.common.web.DayRange.withRange(Map.of(), range));
  }

  @Override
  public Map<String, Object> detail(long id, AdminContext ctx) {
    AdjustmentRepo.Detail d = repo.byFundTx(id);
    if (d == null || !visible(ctx, d.customerId())) throw new BizException(404, ADJUSTMENT_NOT_FOUND, "调账单不存在");
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("id", d.fundTxId());
    out.put("txNo", d.txNo());
    out.put("status", d.status());
    out.put("customerId", d.customerId());
    out.put("customerNo", repo.customerNo(d.customerId()));
    out.put("customerName", customers.get(d.customerId()).name());
    out.put("walletKind", repo.walletKind(d.fundTxId()));
    out.put("amount", d.amount());
    out.put("direction", d.direction());
    out.put("source", d.source());
    out.put("reason", app.crm.common.text.WalletMask.mask(d.reason())); // LB-11（crm-scope-fix#2）
    out.put("reconDiffId", d.reconDiffId());
    out.put("actualAmount", d.actualAmount());
    out.put("debtAmount", d.debtAmount());
    List<Map<String, Object>> approvals = jdbc.queryForList("SELECT id, approval_no, status, summary, deadline_at_utc"
        + " FROM approval WHERE type=? AND ref_id=? ORDER BY id DESC LIMIT 1", AdjustmentApprovalHandler.TYPE, String.valueOf(id));
    if (!approvals.isEmpty()) {
      Map<String, Object> a = new LinkedHashMap<>(approvals.get(0));
      a.put("summary", app.crm.common.text.WalletMask.mask((String) a.get("summary"))); // 摘要带调账原因：LB-11（crm-scope-fix#2）
      out.put("approval", a);
    }
    return out;
  }

  /** 审批锁业务单：只用 TransferService 的已登记加锁点；锁到的那一行直接转成调账详情，锁后不再普通读。 */
  Locked lockDetail(long fundTxId) {
    FundTx f = transfers.lock(fundTxId);
    if (f == null || f.type() != FundTxType.ADJUSTMENT) throw new BizException(404, ADJUSTMENT_NOT_FOUND, "调账单不存在");
    AdjustmentRepo.Detail d = new AdjustmentRepo.Detail(f.id(), f.customerId(), f.amount(), f.status().name(), f.txNo(),
        f.reason(), f.source(), f.adjDirection(), f.reconDiffId(), f.actualAmount(), f.debtAmount(), f.initiatedBy(),
        f.reviewedBy());
    return new Locked(f, d);
  }

  /** 调账动哪只钱包（B5-8：佣金钱包调账；以前的单都是主钱包） */
  static String kindOf(FundTx f) {
    return Wallets.COMMISSION.equals(f.walletKind()) ? Wallets.COMMISSION : Wallets.MAIN;
  }

  /** lockSubject 锁到的那一行 + 由它转出来的调账详情；onApproved / onRejected / onWithdrawn 都只用这一份。 */
  record Locked(FundTx fund, AdjustmentRepo.Detail detail) {}

  static AdjustmentRepo.FundRow fundRow(AdjustmentRepo.Detail d) {
    return new AdjustmentRepo.FundRow(d.fundTxId(), d.customerId(), d.amount(), d.status(), d.txNo(), d.reason(), d.source());
  }

  public long approvalId(long fundTxId) {
    List<Long> ids = jdbc.queryForList("SELECT id FROM approval WHERE type=? AND ref_id=? ORDER BY id DESC LIMIT 1",
        Long.class, AdjustmentApprovalHandler.TYPE, String.valueOf(fundTxId));
    if (ids.isEmpty()) throw new BizException(404, "APPROVAL_NOT_FOUND", "这张调账单没有审批单");
    return ids.get(0);
  }

  /** 审批通过：wallet 操作 + 资金单完成 + 差异已处理 + 客户 E-18；同一事务。 */
  void approved(FundTx fund, AdjustmentRepo.FundRow row, AdjustmentRepo.Detail d, long reviewerId, String reviewerName) {
    if (!"PENDING".equals(row.status())) throw new BizException(409, ADJUSTMENT_STATE, "这张调账单不在待审批状态");
    // 规则 15（crm-rule15-legacy#1 PR②）：审批事务里锁完审批单后看恢复待确认，用加锁读（之后 execute 还要锁钱包、出金挂起）
    if (restore.pendingLocked()) {
      // B7-2：恢复数据待确认 → 已通过·等执行；钱包、差异、挂起都不动，确认后由 B7-4 按审批通过时间执行
      // 后台 B3（crm-batch-b#1）：审批通过不覆盖员工写的调账原因，这句只进审计
      funds.transitionLockedKeepReason(fund, app.crm.funds.api.FundTxStatus.APPROVED_WAITING, Audit.Actor.staff(reviewerId, reviewerName),
          "调账审批通过；恢复数据待确认，确认后自动执行");
      repo.reviewed(row.id(), reviewerId);
      return;
    }
    execute(fund, row, d, Audit.Actor.staff(reviewerId, reviewerName), "调账审批通过", reviewerId);
  }

  /** 动钱 + 资金单完成 + 差异已处理 + 冲正挂起（提交后）+ 客户 E-18；审批通过和恢复确认后执行（B7-4）共用，调用方已锁住资金单。 */
  private void execute(FundTx fund, AdjustmentRepo.FundRow row, AdjustmentRepo.Detail d, Audit.Actor actor, String why, Long reviewerId) {
    WalletOps.State state;
    BigDecimal actual;
    BigDecimal debt = BigDecimal.ZERO;
    String kind = kindOf(fund);
    if (CLAWBACK.equals(d.source())) {
      state = wallet.claw(row.customerId(), kind, row.amount(), row.id());
      debt = state.debtAdded();
      actual = row.amount().subtract(debt);
    } else if (ADD.equals(d.direction())) {
      state = wallet.credit(row.customerId(), kind, row.amount(), row.id());
      actual = row.amount();
    } else {
      state = wallet.debit(row.customerId(), kind, row.amount(), row.id());
      actual = row.amount();
    }
    funds.transitionLockedKeepReason(fund, app.crm.funds.api.FundTxStatus.DONE, actor, why); // 原因列留员工写的（后台 B3），why 只进审计
    if (reviewerId != null) repo.result(row.id(), actual, debt, reviewerId);
    else repo.resultBySystem(row.id(), actual, debt);
    if (d.reconDiffId() != null) reconDiffs.finishAdjustment(d.reconDiffId(), row.id(), ADD_BACK.equals(d.source()) ? ReconDiffs.METHOD_ADD_BACK : ReconDiffs.METHOD_CLAWBACK);
    // Q-D5 / Q-D6：扣回提交后另开事务，冲正差异全部 DONE 才撤 REVERSAL；失败就保持挂起。
    if (CLAWBACK.equals(d.source())) events.publishEvent(new AdjustmentCommitted(row.customerId()));
    notice(row.customerId(), kind, d, actual, debt, state);
  }

  // ------------------------------------------------------------------ 第 7 批 B7-4：恢复确认后执行"已通过·等执行"的调账

  /**
   * 恢复确认后要执行的调账（已通过·等执行），按审批通过时间（审批单的完成时刻）排；只读。
   *
   * @param exclude 不在这一组的（了结孤儿差异的调账，R-43-05 ① 单独一组先执行）
   */
  public List<Long> waitingForRestore(java.util.Collection<Long> exclude) {
    List<Long> ids = jdbc.queryForList("SELECT f.id FROM fund_tx f WHERE f.type = 'ADJUSTMENT' AND f.status = 'APPROVED_WAITING'"
        + " ORDER BY (SELECT MAX(a.finished_at) FROM approval a WHERE a.type = ? AND a.ref_id = CAST(f.id AS CHAR)), f.id", Long.class, AdjustmentApprovalHandler.TYPE);
    return ids.stream().filter(id -> !exclude.contains(id)).toList();
  }

  /** 执行结果：做完 / 可用不足执行失败 / 已不是等执行 */
  public enum Executed { DONE, FAILED_AVAILABLE, SKIPPED }

  /**
   * 恢复确认后执行一张"已通过·等执行"的调账（R-43-05 ②、R-43-06、R-43-07），经办人"系统"，自己开事务。
   * 锁顺序同审批通过：客户行 → 资金单（lockDetail，审批中心"员工 → 业务单 → 审批单"里的业务单层；这里没有员工、审批单已结束）→ 钱包（WalletOps 里锁）。
   * 扣回照常扣到 0、剩下记欠款；撤冲正挂起原因（提交后的事件）、差异标已处理都在这里做（R-43-06），不在审批通过时做。
   * 普通减钱可用不够 → "执行失败·可用不足"、不动钱（R-43-07）。
   */
  public Executed executeWaiting(long fundTxId) {
    // 客户号在事务外先拿（建单后不变；恢复执行任务不在事务里调，RestoreResumeJob#runOnce），事务里先锁客户行（同审批通过，#177 审查 🔴1）
    List<Long> owner = jdbc.queryForList("SELECT customer_id FROM fund_tx WHERE id=? AND type='ADJUSTMENT'", Long.class, fundTxId);
    if (owner.isEmpty() || owner.get(0) == null) return Executed.SKIPPED;
    long customerId = owner.get(0);
    return tx.execute(s -> {
      customers.lockForUpdate(customerId);
      Locked l = lockDetail(fundTxId);
      if (l.detail().customerId() != customerId) throw new IllegalStateException("调账单的客户变了");
      if (l.fund().status() != app.crm.funds.api.FundTxStatus.APPROVED_WAITING) return Executed.SKIPPED;
      AdjustmentRepo.FundRow row = fundRow(l.detail());
      try {
        execute(l.fund(), row, l.detail(), Audit.Actor.system(), "恢复数据确认后执行（审批已通过）", null);
        return Executed.DONE;
      } catch (BizException e) {
        if (!WalletOps.AVAILABLE_INSUFFICIENT.equals(e.code())) throw e;
        // WalletOps 的业务拒绝不把事务标成只能回滚（WalletOps 类注释），同一事务里转执行失败
        funds.transitionLocked(l.fund(), app.crm.funds.api.FundTxStatus.EXEC_FAILED, Audit.Actor.system(), "恢复数据确认后执行：可用余额不足，未动钱，回财务处理");
        alertExecFailed(l.fund(), row); // B7-4 ②：同一事务、只在转执行失败这一次发；普通读提醒邮箱，放在所有加锁读之后
        return Executed.FAILED_AVAILABLE;
      }
    });
  }

  /**
   * 第 7 批 B7-4 ②（crm-batch-b#5）：恢复确认后执行调账时可用不够 → 执行失败，发一封高级提醒（和财务待办 {@link AdjustmentExecFailedTodoSource} 一起回财务）。
   * 收件人是提醒邮箱"资金单状态不明"那一类（资金单异常都发这一类，同划转的 E-43）。
   */
  private void alertExecFailed(FundTx f, AdjustmentRepo.FundRow row) {
    String amt = f.amount().setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
    String no = customers.get(row.customerId()).no(); // 普通读（客户行本事务开头已锁）
    mailer.alertList(app.crm.notify.api.TemplateKey.FUND_ALERT, alertRecipients.emailsOf(app.crm.alert.api.AlertCategory.UNK), app.crm.notify.api.MailVars.of()
        .put("level", "高级", "High")
        .put("what", "调账执行失败·可用不足（" + f.txNo() + "）", "Adjustment failed: not enough available balance (" + f.txNo() + ")")
        .put("detail", "调账 " + f.txNo() + "（客户 " + no + "，减 " + amt + " USDT）恢复期间已审批通过，恢复确认后执行时客户可用余额不够，没有动钱，已转"
                + "\"执行失败·可用不足\"。请到 资金管理 › 调账 处理（重新发起或放弃）。",
            "The adjustment " + f.txNo() + " (customer " + no + ", −" + amt + " USDT) was approved during the data restore; when it ran after the restore was"
                + " confirmed the customer did not have enough available balance. No money moved and it is now \"failed: not enough available\". Handle it in"
                + " Funds › Adjustments (start a new one or drop it)."));
  }

  void rejected(FundTx fund, AdjustmentRepo.FundRow row, long reviewerId, String reviewerName, String reason) {
    if (!"PENDING".equals(row.status())) return;
    funds.transitionLocked(fund, app.crm.funds.api.FundTxStatus.REJECTED, Audit.Actor.staff(reviewerId, reviewerName),
        "调账驳回：" + reason);
    repo.reviewed(row.id(), reviewerId);
    reconDiffs.reopenAdjustment(row.id());
  }

  void withdrawn(FundTx fund, AdjustmentRepo.FundRow row) {
    if (!"PENDING".equals(row.status())) return;
    funds.transitionLocked(fund, app.crm.funds.api.FundTxStatus.WITHDRAWN, Audit.Actor.system(), "发起人撤回调账");
    reconDiffs.reopenAdjustment(row.id());
  }

  private void notice(long customerId, String kind, AdjustmentRepo.Detail d, BigDecimal actual, BigDecimal debt, WalletOps.State state) {
    String delta = (ADD.equals(d.direction()) ? "+" : "-") + d.amount().setScale(2).toPlainString();
    String extra = debt.signum() > 0 ? "；实际扣到 " + actual.setScale(2).toPlainString() + "，新记欠款 " + debt.setScale(2).toPlainString() : "";
    // crm-batch-b#1（遗留 资金 B11，Amos 01-01 定）：员工填的调整原因不给客户看，站内信只写"人工调整"和金额；原因只在后台
    customers.addNotice(customerId, "E-18", "人工调整", "Manual adjustment",
        "你的" + (Wallets.COMMISSION.equals(kind) ? "佣金钱包" : "钱包") + "已人工调整 " + delta + " USDT" + extra + "。",
        "Your " + (Wallets.COMMISSION.equals(kind) ? "commission wallet" : "wallet") + " was manually adjusted by " + delta + " USDT" + (debt.signum() > 0 ? " (new debt " + debt.setScale(2).toPlainString() + ")" : "") + ".");
  }

  private static String normalizeDirection(String direction) {
    String d = direction == null ? "" : direction.strip().toUpperCase(Locale.ROOT);
    if (!ADD.equals(d) && !SUBTRACT.equals(d)) throw new BizException(400, DIRECTION_INVALID, "方向只能是 ADD / SUBTRACT");
    return d;
  }

  private static String normalizeSource(String source) {
    String s = source == null || source.isBlank() ? NORMAL : source.strip().toUpperCase(Locale.ROOT);
    if (!NORMAL.equals(s) && !CLAWBACK.equals(s) && !ADD_BACK.equals(s)) throw new BizException(400, SOURCE_INVALID, "来源只能是 NORMAL / CLAWBACK / ADD_BACK");
    return s;
  }

  private static BigDecimal amount(BigDecimal amount) {
    if (amount == null || amount.signum() <= 0 || amount.scale() > 2) {
      throw new BizException(400, "AMOUNT_INVALID", "金额必须大于 0、最多两位小数");
    }
    Amounts.requireNotTooLarge(amount);
    return amount.setScale(2);
  }

  private static String reason(String reason) {
    if (reason == null || reason.isBlank()) throw new BizException(400, REASON_REQUIRED, "原因必填");
    String r = reason.strip();
    if (r.codePointCount(0, r.length()) > 500) throw new BizException(400, "REASON_TOO_LONG", "原因最多 500 个字");
    return r;
  }

  /**
   * 从差异发起前在事务外核一遍（给清楚的错误；真正挡并发的是事务第一句的条件更新）：差异要有、是这个客户的；
   * TopUP 冲正、出金退回后又付：只能扣主钱包、金额等于差异上的 crm 金额（差异的类型和金额记下后不变，事务外核即可）；
   * 佣金类（成交被删 / 成交量变了，按 IB 拆的那几行）只能扣 IB 的佣金钱包（任务书 Q3）。
   */
  private String checkDiff(AdminContext ctx, long diffId, long customerId, String kind, BigDecimal amt, String src) {
    ReconDiffs.Diff d = reconDiffs.find(diffId);
    if (d == null) throw new BizException(400, DIFF_STATE, "这条差异不存在或不是这个客户的");
    // 第 6 批 B6-6："MT5 有、crm 没完成"的划转单改判完成后：钱包 → MT5 扣回（AC-06-07）、MT5 → 钱包补加（AC-06-53），主钱包、金额 = 单子金额；
    // 补加只认这一种差异（改判过没有由差异的条件更新挡）
    boolean transfer = ReconDiffs.CRM_NOT_DONE.equals(d.type());
    // B7-5 ②：恢复后孤儿成交（MT5 有这笔余额成交、库里没有资金单）按方向——MT5 加了钱（crm 金额正）只能扣回，扣了钱（负）只能补加；
    // 主钱包、金额 = 成交金额的绝对值；比对时记下这条的人不能发起（超管例外，beginAdjustment 的条件更新再把一次关）
    if (ReconDiffs.RESTORE_ORPHAN_DEAL.equals(d.type())) {
      if (d.customerId() == null || d.customerId() != customerId) throw new BizException(400, DIFF_STATE, "这条差异不存在或不是这个客户的");
      if (!ctx.superAdmin() && reconDiffs.importedBy(diffId, ctx.staffId())) {
        throw new BizException(409, "IMPORTER_SELF", "这条孤儿成交是你比对 MT5 成交时记下的，请换一位同事处理");
      }
      if (d.crmAmount() == null || d.crmAmount().signum() == 0) throw new BizException(400, "DIFF_NO_AMOUNT", "这条孤儿成交没有金额，请核实后标已处理");
      String want = d.crmAmount().signum() > 0 ? CLAWBACK : ADD_BACK;
      if (!src.equals(want)) throw new BizException(400, SOURCE_INVALID, "MT5 多加了钱的孤儿成交只能扣回，MT5 扣了钱的只能补加");
      if (!Wallets.MAIN.equals(kind)) throw new BizException(400, "DIFF_WALLET", "孤儿成交只能调主钱包");
      if (amt.compareTo(d.crmAmount().abs()) != 0) {
        throw new BizException(400, "DIFF_AMOUNT", "金额要等于这笔成交的金额 " + d.crmAmount().abs().setScale(2).toPlainString(),
            java.util.Map.of("max", d.crmAmount().abs().setScale(2).toPlainString()));
      }
      return d.type();
    }
    if (ADD_BACK.equals(src) && !transfer) throw new BizException(400, SOURCE_INVALID, "补加类调账只能从\"MT5 有、crm 没完成\"的划转差异发起");
    if (transfer) {
      if (d.customerId() == null || d.customerId() != customerId) throw new BizException(400, DIFF_STATE, "这条差异不存在或不是这个客户的");
      String ref = d.refNo() == null ? "" : d.refNo();
      String want = ref.startsWith("M2W-") ? ADD_BACK : ref.startsWith("W2M-") ? CLAWBACK : null;
      if (!src.equals(want)) {
        throw new BizException(400, SOURCE_INVALID, "钱包 → MT5 的单改判完成后只能扣回，MT5 → 钱包的单改判完成后只能补加");
      }
      if (!Wallets.MAIN.equals(kind)) throw new BizException(400, "DIFF_WALLET", "划转差异只能调主钱包");
      if (d.crmAmount() == null || amt.compareTo(d.crmAmount().abs()) != 0) {
        throw new BizException(400, "DIFF_AMOUNT", "金额要等于划转单金额 " + (d.crmAmount() == null ? "-" : d.crmAmount().abs().setScale(2).toPlainString()));
      }
      return d.type();
    }
    boolean commission = ReconDiffs.DEAL_MISSING.equals(d.type()) || ReconDiffs.VOLUME_MISMATCH.equals(d.type());
    if (!commission) {
      if (d.customerId() == null || d.customerId() != customerId) throw new BizException(400, DIFF_STATE, "这条差异不存在或不是这个客户的");
      // TopUP 冲正（B6-4）、出金退回后又付（B6-5）：钱是从主钱包多给的，扣回只能扣主钱包、金额等于差异上的 crm 金额（B304、#118、#119 审查，第 3 次）
      // B7-5：恢复后孤儿付款（TopUP 付了、库里没有这张单）同样从主钱包扣回付款金额（R-43-08）
      if (ReconDiffs.TOPUP_REVERSED.equals(d.type()) || ReconDiffs.PAYOUT_PAID_AFTER_REFUND.equals(d.type())
          || ReconDiffs.RESTORE_ORPHAN_PAYOUT.equals(d.type())) {
        // 第 7 批 B7-5 #161 复审：导入这份付款清单的人不能对同一条孤儿付款发起扣回（条件更新 beginAdjustment 里再把一次关）
        // Amos 12-23：管理员（超管）一个人就可以做所有事情，这条对管理员不适用（发起时审计标"管理员单人完成"）
        if (ReconDiffs.RESTORE_ORPHAN_PAYOUT.equals(d.type()) && !ctx.superAdmin() && reconDiffs.importedBy(diffId, ctx.staffId())) {
          throw new BizException(409, "IMPORTER_SELF", "这条孤儿付款是你导入清单时记下的（或你最后改了它的 TopUP 状态），请换一位同事处理");
        }
        if (!Wallets.MAIN.equals(kind)) throw new BizException(400, "DIFF_WALLET", "TopUP 冲正 / 出金退回后又付的差异只能扣回主钱包");
        if (d.crmAmount() == null || amt.compareTo(d.crmAmount()) != 0) {
          String want = d.crmAmount() == null ? "（差异上没有金额）" : d.crmAmount().setScale(2).toPlainString();
          throw new BizException(400, "DIFF_AMOUNT", "扣回金额要等于差异上的 crm 金额 " + want,
              java.util.Map.of("max", d.crmAmount() == null ? "" : d.crmAmount().setScale(2).toPlainString()));
        }
      }
      return d.type();
    }
    // 佣金类（第 6 批 B6-3，#114 审查 🟡3）：扣回对象只看差异上的 ib_id，不看 customer_id（整笔一条的 customer_id 是交易员）
    if (d.ibId() == null) {
      throw new BizException(400, "DIFF_NO_IB", "这条是整笔一条（这笔成交没有佣金明细），没有扣回对象，不能从交易员的钱包扣；请核实后标已处理");
    }
    ReconDiffs.Clawback cb = ReconDiffs.clawbackOf(d.type(), d.ibId(), d.crmAmount(), d.crmVolumeRaw(), d.partyVolumeRaw());
    if (cb == null) throw new BizException(400, "DIFF_NO_AMOUNT", "这条差异不用扣回（没有佣金，或成交量变大了），请核实后标已处理");
    IbTrees.Node ib = ibTrees.node(cb.ibId());
    if (ib == null || ib.customerId() != customerId) {
      throw new BizException(400, DIFF_STATE, "扣回对象是这笔成交上拿佣金的那个 IB，不是这个客户");
    }
    if (!Wallets.COMMISSION.equals(kind)) throw new BizException(400, "DIFF_WALLET", "成交被删 / 成交量变了的差异只能扣回 IB 的佣金钱包");
    if (cb.exact() ? amt.compareTo(cb.max()) != 0 : amt.compareTo(cb.max()) > 0) {
      throw new BizException(400, "DIFF_AMOUNT", cb.exact() ? "成交被删：扣回金额要等于这个 IB 在这笔成交上的佣金 " + cb.max().toPlainString()
          : "成交量变了：扣回金额不能超过这个 IB 在这笔成交上拿的佣金 " + cb.max().toPlainString(), java.util.Map.of("max", cb.max().toPlainString()));
    }
    return d.type();
  }


  private long visibleCustomerNo(AdminContext ctx, String customerNo) {
    DataScope.Clause scope = ctx.scope("c.sales_id");
    List<Object> args = new ArrayList<>(scope.args());
    args.add(customerNo);
    List<Long> ids = jdbc.queryForList("SELECT c.id FROM customer c WHERE " + scope.sql() + " AND c.customer_no=?",
        Long.class, args.toArray());
    if (ids.isEmpty()) throw new BizException(404, "CUSTOMER_NOT_FOUND", "客户不存在");
    return ids.get(0);
  }

  private boolean visible(AdminContext ctx, long customerId) {
    DataScope.Clause scope = ctx.scope("c.sales_id");
    List<Object> args = new ArrayList<>(scope.args());
    args.add(customerId);
    Long n = jdbc.queryForObject("SELECT COUNT(*) FROM customer c WHERE " + scope.sql() + " AND c.id=?", Long.class, args.toArray());
    return n != null && n > 0;
  }
}
