package app.crm.rebate.internal;

import app.crm.common.money.Amounts;
import app.crm.restore.api.RestoreGate;
import app.crm.approval.api.ApprovalCenter;
import app.crm.common.audit.Audit;
import app.crm.common.docno.DocNo;
import app.crm.common.docno.DocNoAllocator;
import app.crm.common.error.BizException;
import app.crm.common.time.ServerTime;
import app.crm.customer.api.Customers;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxStatus;
import app.crm.funds.api.FundTxType;
import app.crm.funds.api.NewFundTx;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import app.crm.risk.api.Restrictions;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * 提佣（第 5 批 B5-4；说明书 R-11-08～R-11-17，技术方案 6.11）。
 *
 * <ul>
 *   <li><b>提交</b>：可提 = 佣金钱包余额 − 冻结；一个事务里建提佣单（fund_tx 类型 COMMISSION_WITHDRAW、请求编号防重）→ 佣金钱包 {@code freeze}（锁住后再判可提）→ 建审批单（类型 CWD）。</li>
 *   <li><b>通过</b>（审批中心调处理器）：处理器已按钱包 id 从小到大锁两只钱包、再锁提佣单；这里再查"余额 ≥ 冻结、冻结 ≥ 这笔"，不满足不让通过、记错误日志告警（11.7）；
 *       佣金钱包 {@code settleFrozen} → 主钱包 {@code credit}（有欠款先还）→ 单子"完成"。</li>
 *   <li><b>驳回 / 撤回</b>：佣金钱包 {@code unfreeze}（有欠款解冻回来的先还，S-Q39）→ 单子"已驳回 / 已撤回"。撤回只在待领取（审批中心的条件更新，领取后不能撤）。</li>
 * </ul>
 * 钱只经 {@link WalletOps}，资金单只经 {@link FundTxService}；通知在事务提交后发（{@link CommissionWithdrawalNotices}）。
 */
@Service
public class CommissionWithdrawalService {
  private static final Logger log = LoggerFactory.getLogger(CommissionWithdrawalService.class);
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final CommissionWithdrawalRepo repo;
  private final FundTxService funds;
  private final WalletOps walletOps;
  private final Wallets wallets;
  private final ApprovalCenter approvals;
  private final Customers customers;
  private final Restrictions restrictions;
  private final DocNoAllocator docNo;
  private final JdbcTemplate jdbc;
  private final ApplicationEventPublisher events;
  private final Clock clock;
  private final TransactionTemplate tx;
  /** 第 7 批 B7-2：恢复数据待确认时不收新提佣、审批通过只记"已通过·等执行" */
  private final RestoreGate restore;

  CommissionWithdrawalService(CommissionWithdrawalRepo repo, FundTxService funds, WalletOps walletOps, Wallets wallets, ApprovalCenter approvals, Customers customers,
      Restrictions restrictions, DocNoAllocator docNo, JdbcTemplate jdbc, ApplicationEventPublisher events, Clock clock, PlatformTransactionManager txm,
      RestoreGate restore) {
    this.restore = restore;
    this.repo = repo;
    this.funds = funds;
    this.walletOps = walletOps;
    this.wallets = wallets;
    this.approvals = approvals;
    this.customers = customers;
    this.restrictions = restrictions;
    this.docNo = docNo;
    this.jdbc = jdbc;
    this.events = events;
    this.clock = clock;
    this.tx = new TransactionTemplate(txm);
  }

  public CommissionWithdrawalRepo repo() {
    return repo;
  }

  /** 这位客户的 IB 号；不是 IB 404 NOT_IB */
  public long ibOf(long customerId) {
    List<Long> ib = jdbc.queryForList("SELECT id FROM ib_node WHERE customer_id = ?", Long.class, customerId);
    if (ib.isEmpty()) throw new BizException(404, "NOT_IB", "你还不是 IB");
    return ib.get(0);
  }

  // ------------------------------------------------------------------ 提交（R-11-08、R-11-09）

  public CommissionWithdrawalRepo.Row submit(long customerId, BigDecimal amount, String requestId, String ip) {
    long ib = ibOf(customerId);
    String rid = requestId == null ? "" : requestId.strip();
    if (rid.isEmpty() || rid.length() > 64) throw new BizException(400, "REQUEST_ID_INVALID", "请求编号必填（最多 64 个字符）");
    CommissionWithdrawalRepo.Row first = repo.byRequest(customerId, rid);
    if (first != null) return replay(first, amount);
    restore.requireOpen("提佣"); // B7-2：409，不建单、不冻结
    if (amount == null || amount.signum() <= 0 || amount.scale() > 2) throw new BizException(400, "AMOUNT_INVALID", "金额必须大于 0、最多两位小数");
    Amounts.requireNotTooLarge(amount);
    // R-11-09：佣金冻结 → 按钮灰、后端也拦（冻结 / 解冻入口在 B5-8）。这里事务外先看一眼、快速给提示；定论在事务里锁住客户行之后（#96 审查 🟡2）
    if (restrictions.active(customerId, Restrictions.COMMISSION_FREEZE)) throw frozen();
    // 事务外先看一眼给出"最多可提多少"；真正的判断在事务里 freeze 锁住钱包之后（可用不足 → 拦）。没有佣金钱包 = 可提 0
    WalletOps.State w = readOrNull(customerId, Wallets.COMMISSION);
    BigDecimal available = w == null ? BigDecimal.ZERO : w.available();
    if (amount.compareTo(available) > 0) throw overAvailable(available);
    // 通过时要往主钱包 credit：主钱包没建的先建（日结入账已建过两只，一般都在；ensureBoth 都在时只读不写，事务外调，crm-wallet-odku-deadlock#1）
    wallets.ensureBoth(customerId);
    Customers.Customer c = customers.get(customerId);
    Audit.Actor actor = new Audit.Actor(Audit.ActorType.CUSTOMER, customerId, who(c));
    // 单号、审批单号在事务外取（技术方案 3.6）
    String txNo = docNo.next(DocNo.Type.CWD, ServerTime.serverDay(clock.instant()));
    String aprNo = approvals.allocateNo();
    String payload = payload(c, ib, amount, repo.lastDoneAt(customerId));
    String summary = who(c) + " · " + money(amount) + " USDT → 主钱包";
    NewFundTx cmd = NewFundTx.of(FundTxType.COMMISSION_WITHDRAW).customer(customerId).amount(amount).walletKind(Wallets.COMMISSION)
        .request("CUSTOMER", customerId, rid).actor(actor).source("PORTAL").txNo(txNo);
    try {
      FundTx f = tx.execute(s -> {
        // 客户行 → 客户限制：风控加冻结也先锁客户行，锁住后读到的冻结是定论，不会和风控冻结交错（#96 审查 🟡2）
        customers.lockForUpdate(customerId);
        if (restrictions.activeLocked(customerId, Restrictions.COMMISSION_FREEZE)) throw frozen();
        FundTx created = funds.createInTx(cmd);
        try {
          walletOps.freeze(customerId, Wallets.COMMISSION, amount, created.id());
        } catch (BizException e) {
          if (WalletOps.AVAILABLE_INSUFFICIENT.equals(e.code())) throw overAvailable(null);
          throw e;
        }
        approvals.createWithNo(aprNo, CommissionWithdrawalApprovalHandler.TYPE, String.valueOf(created.id()), summary, payload, "CUSTOMER", customerId, who(c),
            actor, ip == null ? "127.0.0.1" : ip);
        events.publishEvent(new CommissionWithdrawalNotices.Event(CommissionWithdrawalNotices.Kind.SUBMITTED, customerId, amount, null, BigDecimal.ZERO));
        return created;
      });
      return repo.byId(f.id());
    } catch (DuplicateKeyException e) {
      CommissionWithdrawalRepo.Row again = repo.byRequest(customerId, rid);
      if (again == null) throw e;
      return replay(again, amount);
    }
  }

  private WalletOps.State readOrNull(long customerId, String kind) {
    try {
      return walletOps.read(customerId, kind);
    } catch (BizException e) {
      if (WalletOps.WALLET_NOT_FOUND.equals(e.code())) return null;
      throw e;
    }
  }

  private static CommissionWithdrawalRepo.Row replay(CommissionWithdrawalRepo.Row first, BigDecimal amount) {
    if (amount == null || first.amount().compareTo(amount) != 0) throw new BizException(409, FundTxService.REQUEST_ID_USED, "请求编号已用过");
    return first;
  }

  private static BizException frozen() {
    return new BizException(409, "COMMISSION_FROZEN", "佣金已冻结，请联系客服");
  }

  private static BizException overAvailable(BigDecimal available) {
    return available == null ? new BizException(409, "COMMISSION_OVER_AVAILABLE", "超过可提余额")
        : new BizException(409, "COMMISSION_OVER_AVAILABLE", "超过可提余额，最多可提 " + money(available.max(BigDecimal.ZERO)) + " USDT",
            Map.<String, Object>of("available", money(available.max(BigDecimal.ZERO))));
  }

  /** 审批单附带：IB、金额、"重算一遍"的起点（上次提佣完成时刻；提交那一刻定下，审批时不再读 fund_tx，LockOrder 规则 8） */
  private static String payload(Customers.Customer c, long ib, BigDecimal amount, LocalDateTime since) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("customerNo", c.no());
    m.put("customerName", c.name());
    m.put("ibId", ib);
    m.put("amount", money(amount));
    m.put("since", since == null ? null : since.toString());
    return JSON.writeValueAsString(m);
  }

  /** 审批单附带里的 IB 号、起点 */
  record Scope(long ibId, LocalDateTime since) {}

  static Scope scope(String payloadJson) {
    var n = JSON.readTree(payloadJson);
    var s = n.get("since");
    return new Scope(n.get("ibId").asLong(), s == null || s.isNull() ? null : LocalDateTime.parse(s.asString()));
  }

  // ------------------------------------------------------------------ 撤回（R-11-15）

  public CommissionWithdrawalRepo.Row cancel(long customerId, String requestId, String ip) {
    CommissionWithdrawalRepo.Row row = requestId == null ? null : repo.byRequest(customerId, requestId);
    if (row == null) throw new BizException(404, "WITHDRAWAL_NOT_FOUND", "没有这笔提佣");
    if (!"PENDING".equals(row.status())) throw new BizException(409, "NOT_WITHDRAWABLE", "现在不能撤回");
    Customers.Customer c = customers.get(customerId);
    try {
      // 事务外定位审批单（LockOrder 规则 15，"RR 快照早于加锁"第 7 次：以前事务里先 idByRef 普通读，快照定在锁之前）
      app.crm.approval.api.ApprovalCenter.Located located = approvals.locateByCustomer(CommissionWithdrawalApprovalHandler.TYPE, String.valueOf(row.id()), customerId);
      tx.executeWithoutResult(s -> {
        // 客户撤回的事务第一把锁：客户行（按主键，全局锁顺序里客户行在这三种单的业务单之前）。审批单已在事务外定位，事务里不再有加锁前的普通读（规则 15）；
        // 也让处理器里带 CTE 的加锁读不会成为事务第一句（规则 13）
        customers.lockForUpdate(customerId);
        approvals.withdrawByCustomer(located, new Audit.Actor(Audit.ActorType.CUSTOMER, customerId, who(c)), ip);
      });
    } catch (BizException e) {
      // S-Q37：领取后不能撤，提示"财务已在处理"
      if ("NOT_WITHDRAWABLE".equals(e.code())) throw new BizException(409, "NOT_WITHDRAWABLE", "财务已在处理，不能撤回");
      throw e;
    }
    return repo.byId(row.id());
  }

  /** 门户"能不能撤回"：提佣单待审核、审批单还没人领取 */
  public boolean cancellable(CommissionWithdrawalRepo.Row r) {
    if (!"PENDING".equals(r.status())) return false;
    List<String> st = jdbc.queryForList("SELECT status FROM approval WHERE type = ? AND ref_id = ? ORDER BY id DESC LIMIT 1", String.class,
        CommissionWithdrawalApprovalHandler.TYPE, String.valueOf(r.id()));
    return !st.isEmpty() && ("PENDING".equals(st.get(0)) || "SUSPENDED".equals(st.get(0))); // 挂起期间也能撤（R-11-15，B5-8）
  }

  // ------------------------------------------------------------------ 审批结果（处理器在审批中心的事务里调；钱包、提佣单都已锁住）

  void approved(CommissionWithdrawalApprovalHandler.Subject s, long reviewerId, String reviewerName) {
    FundTx f = s.fund();
    if (f.status() != FundTxStatus.PENDING) throw new BizException(409, "WITHDRAWAL_STATE", "这张提佣单不在待审核状态");
    // 规则 15（crm-rule15-legacy#1 PR②）：审批通过事务里锁完审批单后看恢复待确认，用加锁读（「审批时核对」层；之后还要锁钱包）
    if (restore.pendingLocked()) {
      // B7-2：恢复数据待确认 → 已通过·等执行；佣金钱包仍冻结、主钱包不加，确认后执行（B7-4）
      funds.transitionLocked(f, FundTxStatus.APPROVED_WAITING, Audit.Actor.staff(reviewerId, reviewerName), "提佣审批通过；恢复数据待确认，确认后自动执行");
      return;
    }
    WalletOps.State cw = s.commission();
    // 11.7：扣之前再查"余额 ≥ 冻结、冻结 ≥ 这笔"，不满足不让通过、告警
    if (cw == null || s.main() == null || cw.balance().compareTo(cw.frozen()) < 0 || cw.frozen().compareTo(f.amount()) < 0) {
      log.error("提佣单 {} 通过前核对佣金钱包不对：余额 {}、冻结 {}、本单 {}，不让通过", f.txNo(), cw == null ? null : cw.balance(), cw == null ? null : cw.frozen(),
          f.amount());
      throw new BizException(409, "COMMISSION_WALLET_MISMATCH", "佣金钱包余额 / 冻结和单子对不上，不能通过，已告警");
    }
    walletOps.settleFrozen(f.customerId(), Wallets.COMMISSION, f.amount(), f.id());
    WalletOps.State main = walletOps.credit(f.customerId(), Wallets.MAIN, f.amount(), f.id());
    funds.transitionLocked(f, FundTxStatus.DONE, Audit.Actor.staff(reviewerId, reviewerName), "提佣审批通过，转入主钱包");
    events.publishEvent(new CommissionWithdrawalNotices.Event(CommissionWithdrawalNotices.Kind.ARRIVED, f.customerId(), f.amount(), null, main.repaid()));
  }

  // ------------------------------------------------------------------ 第 7 批 B7-4：恢复确认后执行"已通过·等执行"的提佣（提佣转入）

  /** 恢复确认后要执行的提佣单（已通过·等执行），按单号先后；只读 */
  List<Long> waitingForRestore() {
    return jdbc.queryForList("SELECT id FROM fund_tx WHERE type='COMMISSION_WITHDRAW' AND status='APPROVED_WAITING' ORDER BY id", Long.class);
  }

  /**
   * 恢复确认后执行一张（R-43-05 ③"提佣转入"）：经办人"系统"，自己开事务。锁顺序同审批通过（lockSubject）：客户行 → 钱包（id 从小到大）→ 提佣单；
   * 锁后再判状态，再核"余额 ≥ 冻结 ≥ 这笔"（11.7，对不上不动钱、留在等执行、记错误日志）；佣金钱包结算冻结 + 主钱包加钱，到账通知照旧。
   *
   * @return true = 执行了
   */
  boolean executeWaiting(long id) {
    FundTx peek = funds.byId(id);
    if (peek == null || peek.status() != FundTxStatus.APPROVED_WAITING) return false;
    return Boolean.TRUE.equals(tx.execute(st -> {
      customers.lockForUpdate(peek.customerId());
      Map<String, WalletOps.State> w = repo.lockWallets(peek.customerId());
      FundTx f = repo.lockForUpdate(id);
      if (f == null || f.status() != FundTxStatus.APPROVED_WAITING) return false;
      WalletOps.State cw = w.get(Wallets.COMMISSION);
      if (cw == null || w.get(Wallets.MAIN) == null || cw.balance().compareTo(cw.frozen()) < 0 || cw.frozen().compareTo(f.amount()) < 0) {
        log.error("提佣单 {} 恢复确认后执行前核对佣金钱包不对：余额 {}、冻结 {}、本单 {}，先不执行", f.txNo(), cw == null ? null : cw.balance(), cw == null ? null : cw.frozen(),
            f.amount());
        throw new BizException(409, "COMMISSION_WALLET_MISMATCH", "佣金钱包余额 / 冻结和单子对不上");
      }
      walletOps.settleFrozen(f.customerId(), Wallets.COMMISSION, f.amount(), f.id());
      WalletOps.State main = walletOps.credit(f.customerId(), Wallets.MAIN, f.amount(), f.id());
      funds.transitionLocked(f, FundTxStatus.DONE, Audit.Actor.system(), "恢复数据确认后执行（提佣审批已通过），转入主钱包");
      events.publishEvent(new CommissionWithdrawalNotices.Event(CommissionWithdrawalNotices.Kind.ARRIVED, f.customerId(), f.amount(), null, main.repaid()));
      return true;
    }));
  }

  void rejected(CommissionWithdrawalApprovalHandler.Subject s, long reviewerId, String reviewerName, String reason) {
    FundTx f = s.fund();
    if (f.status() != FundTxStatus.PENDING) throw new BizException(409, "WITHDRAWAL_STATE", "这张提佣单不在待审核状态");
    WalletOps.State cw = walletOps.unfreeze(f.customerId(), Wallets.COMMISSION, f.amount(), f.id());
    funds.transitionLocked(f, FundTxStatus.REJECTED, Audit.Actor.staff(reviewerId, reviewerName), "提佣审批驳回：" + reason);
    events.publishEvent(new CommissionWithdrawalNotices.Event(CommissionWithdrawalNotices.Kind.REJECTED, f.customerId(), f.amount(), reason, cw.repaid()));
  }

  void withdrawn(CommissionWithdrawalApprovalHandler.Subject s, String byName) {
    FundTx f = s.fund();
    if (f.status() != FundTxStatus.PENDING) throw new BizException(409, "WITHDRAWAL_STATE", "这张提佣单不在待审核状态");
    WalletOps.State cw = walletOps.unfreeze(f.customerId(), Wallets.COMMISSION, f.amount(), f.id());
    funds.transitionLocked(f, FundTxStatus.WITHDRAWN, new Audit.Actor(Audit.ActorType.CUSTOMER, f.customerId(), byName), "IB 撤回提佣");
    events.publishEvent(new CommissionWithdrawalNotices.Event(CommissionWithdrawalNotices.Kind.WITHDRAWN, f.customerId(), f.amount(), null, cw.repaid()));
  }

  // ------------------------------------------------------------------ 后台列表

  static final app.crm.common.web.Paging.CursorCols CURSOR = new app.crm.common.web.Paging.CursorCols("fund_tx", "f", "created_at", "id");
  static final java.util.Set<String> STATUSES = java.util.Set.of("PENDING", "APPROVED_WAITING", "DONE", "REJECTED", "WITHDRAWN"); // APPROVED_WAITING：第 7 批 B7-2

  /** 后台提佣单列表（GET /api/admin/commission/withdrawals）：状态、IB 客户号筛选，按建单时间倒序 */
  public app.crm.common.web.Paging.Page<Map<String, Object>> adminList(String status, String ibNo, Integer size, String after) {
    return adminList(status, ibNo, null, null, null, size, after);
  }

  /**
   * 同上，按申请（建单）时间段筛（第 6 批 B6-9d，LB-2 / AC-35-06 L7；"前端显式发"：span / from / to 都不给就不筛，页面总发、默认近 30 天；
   * 给了回 stats.from / to）。EXPLAIN 实测（测试库造 10 万条资金单、其中提佣 3.3 万，2026-12-22）：列表和计数都走 V51 的 {@code idx_fund_tx_type_created (type, created_at, id)}（range，列表 Backward index scan、不 filesort）。
   */
  public app.crm.common.web.Paging.Page<Map<String, Object>> adminList(String status, String ibNo, String span, String from, String to, Integer size, String after) {
    app.crm.common.web.Paging pg = app.crm.common.web.Paging.of(size, after);
    StringBuilder where = new StringBuilder(" WHERE f.type = '" + CommissionWithdrawalRepo.TYPE + "'");
    List<Object> args = new java.util.ArrayList<>();
    app.crm.common.web.DayRange range = app.crm.common.web.DayRange.ofOptional(span, from, to, clock);
    if (range != null) {
      where.append(range.sql("f.created_at"));
      args.addAll(range.args());
    }
    if (status != null && !status.isBlank()) {
      if (!STATUSES.contains(status)) throw new BizException(400, "BAD_FILTER", "没有这种提佣单状态");
      where.append(" AND f.status = ?");
      args.add(status);
    }
    if (ibNo != null && !ibNo.isBlank()) {
      var no = app.crm.customer.api.CustomerNo.normalize(ibNo);
      if (no.isEmpty()) return new app.crm.common.web.Paging.Page<>(List.of(), 0, pg.size(), null, app.crm.common.web.DayRange.withRange(Map.of(), range));
      where.append(" AND c.customer_no = ?");
      args.add(no.get());
    }
    String base = " FROM fund_tx f JOIN customer c ON c.id = f.customer_id" + where;
    Long total = jdbc.queryForObject("SELECT COUNT(*)" + base, Long.class, args.toArray());
    List<Object> pageArgs = new java.util.ArrayList<>(args);
    String keyset = pg.keyset(CURSOR, false, pageArgs);
    pageArgs.add(pg.fetch());
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT f.id, f.tx_no, f.status, f.amount, f.created_at, f.updated_at, c.customer_no, c.name" + base + keyset
        + " ORDER BY f.created_at DESC, f.id DESC LIMIT ?", pageArgs.toArray());
    List<Map<String, Object>> items = new java.util.ArrayList<>();
    String next = null;
    for (int k = 0; k < rows.size(); k++) {
      Map<String, Object> r = rows.get(k);
      if (k == pg.size()) {
        Map<String, Object> last = rows.get(k - 1);
        next = new app.crm.common.web.Paging.Cursor((LocalDateTime) last.get("created_at"), ((Number) last.get("id")).longValue()).encode();
        break;
      }
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("id", ((Number) r.get("id")).longValue());
      m.put("txNo", r.get("tx_no"));
      m.put("ibNo", r.get("customer_no"));
      m.put("ibName", r.get("name"));
      m.put("status", r.get("status"));
      m.put("amount", money((BigDecimal) r.get("amount")));
      m.put("createdAt", String.valueOf(r.get("created_at")));
      m.put("updatedAt", String.valueOf(r.get("updated_at")));
      items.add(m);
    }
    return new app.crm.common.web.Paging.Page<>(items, total == null ? 0 : total, pg.size(), next, app.crm.common.web.DayRange.withRange(Map.of(), range));
  }

  /** 发起人 / 审计里的名字：没填姓名用客户号（同改杠杆 🔴I；approval.initiator_name 不许空） */
  static String who(Customers.Customer c) {
    return c.auditName();
  }

  static String money(BigDecimal v) {
    return v.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
  }
}
