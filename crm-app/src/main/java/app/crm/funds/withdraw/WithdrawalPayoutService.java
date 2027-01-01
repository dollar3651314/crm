package app.crm.funds.withdraw;

import app.crm.common.money.Amounts;
import app.crm.sales.api.PerfEvents;
import app.crm.approval.api.ApprovalCenter;
import app.crm.common.audit.Audit;
import app.crm.common.audit.AuditQuery;
import app.crm.common.dispatch.AfterCommitDispatcher;
import app.crm.common.docno.DocNo;
import app.crm.common.docno.DocNoAllocator;
import app.crm.common.error.BizException;
import app.crm.common.ratelimit.FixedWindowLimiter;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.common.web.DataScope;
import app.crm.common.web.Paging;
import app.crm.customer.api.Customers;
import app.crm.admin.api.AdminContext;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxStatus;
import app.crm.funds.api.FundTxType;
import app.crm.funds.api.NewFundTx;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import app.crm.funds.api.WithdrawalPayoutApply;
import app.crm.funds.api.WithdrawalPayoutOps;
import app.crm.funds.api.WithdrawalSuspendOps;
import app.crm.funds.api.ReversalSuspendOps;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import app.crm.payment.api.TopUpPayout;
import app.crm.recon.api.ReconDiffs;
import app.crm.restore.api.RestoreGate;
import app.crm.risk.api.Restrictions;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * 第 4 批 B4-1：出金主路径。
 *
 * <p>提交（门户）：一个事务建出金单 + 冻结钱包 + 建 WITHDRAW 审批单。审批通过：先把单原子认领成 PAYING，事务提交后同一线程发
 * TopUP；回调 / 每 5 分钟查询都只走 {@link #applyPayout(long, String, String, String)}。
 * 钱只经 {@link WalletOps}；出金单的锁只经 {@link WithdrawalRepo#lockForUpdate(long)}，锁顺序是钱包行 → 出金单 → 审批单。
 */
@Service
public class WithdrawalPayoutService implements WithdrawalPayoutOps, WithdrawalPayoutApply, WithdrawalSuspendOps, ReversalSuspendOps {
  private static final Logger log = LoggerFactory.getLogger(WithdrawalPayoutService.class);
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Paging.CursorCols CURSOR = new Paging.CursorCols("fund_tx", "f", "created_at", "id");
  private static final String WAIT_PAYMENT = "WAIT_PAYMENT";
  private static final String PENDING_FIN_CONFIRM = "PENDING_FIN_CONFIRM";
  private static final String WITHDRAWN = "WITHDRAWN";
  private static final String REFUNDED = "REFUNDED";

  private final WithdrawalRepo repo;
  private final WithdrawalSuspendRepo suspendRepo;
  private final FundTxService funds;
  private final WalletOps wallet;
  private final Wallets wallets;
  private final ApprovalCenter approvals;
  private final Customers customers;
  private final DocNoAllocator docNo;
  private final TopUpPayout topUp;
  private final TemplateMailer mailer;
  private final Restrictions restrictions;
  private final WithdrawSettings settings;
  private final FixedWindowLimiter limiter;
  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final Audit audit;
  private final TransactionTemplate tx;
  /**
   * 审批通过后发 TopUP 交给发送线程（crm-async-dispatch#1）：审批请求提交后马上还连接，发送线程不在事务里、发 HTTP 时不占连接，
   * savePayoutNo / markUnknown 这些 tx 各自开事务、写完就提交（#274 前是提交后回调里同一线程发，占两条连接）
   */
  private final AfterCommitDispatcher dispatcher;
  /** 发送抢占超过这么久没清（发到一半进程挂了）算没人在发，扫描可以再抢（V74 dispatch_at_utc） */
  static final Duration DISPATCH_STALE = Duration.ofMinutes(2);

  /**
   * crm-async-dispatch#2（#276 审查 🔴1）：自动补发只补"转成付款中不到 23 小时"的单。补发用的 Idempotency-Key 和中断的那次相同
   * （次数只在拿到结果后才写），TG-1 之前 TopUP 只按 Key 去重、防重记录 24 小时后清掉——超过 24 小时再用同一个 Key 发，
   * TopUP 认不出是同一笔，会再付一笔。进付款中时写了 {@code paying_since_utc}（V75；crm-async-dispatch#3 前认 {@code updated_at}，谁改一下都会变），
   * 之后的每一次发送都晚于它，所以按它算留出 1 小时余量；
   * 超过的不发，转付款状态不明（{@link #expireUndispatched}），由财务按 TopUP 后台核对。
   */
  static final Duration DISPATCH_MAX_AGE = Duration.ofHours(23);

  /** 只给测试用：抢占之后、发前再核对之前调（模拟这段时间别的路径改了这张单）；生产为空。经方法设（这个类有代理，测试直接写字段写不到本体上） */
  private volatile Runnable beforeRecheckForTest;

  void beforeRecheckForTest(Runnable hook) {
    this.beforeRecheckForTest = hook;
  }
  private final PerfEvents perf;
  private final ReconDiffs reconDiffs;
  private final WithdrawAddressService addresses;

  /** B6-10（N13、说明书 32 的 E-46）：TG-1 前人工核对后退回 ≥ 5,000 发安全提醒 */
  private final app.crm.approval.api.LargeAmountAlerts largeAlerts;
  /** 第 7 批 B7-2：恢复数据待确认时，提交、重发、审批通过后的发送都停（R-43-01、02） */
  private final RestoreGate restore;
  /** 查询一轮里处理出错的单子记一条高级提醒（#347 审查 crm-review#78 🟡2） */
  private final app.crm.mtsync.api.MtAlerts alerts;
  /** 上面那条提醒的种类（mt_alert.category，最多 16 个字符） */
  static final String QUERY_FAILED_ALERT = "WDR_QUERY_FAIL";
  /** crm-batch-b#2（#332 审查 🟡1）：出金详情"谁退回的"只给名字 */
  private final app.crm.admin.api.StaffDirectory staffDir;

  public WithdrawalPayoutService(WithdrawalRepo repo, WithdrawalSuspendRepo suspendRepo, FundTxService funds, WalletOps wallet, Wallets wallets,
      ApprovalCenter approvals, Customers customers, DocNoAllocator docNo, TopUpPayout topUp, TemplateMailer mailer,
      Restrictions restrictions, WithdrawSettings settings, FixedWindowLimiter limiter, JdbcTemplate jdbc, Clock clock,
      Audit audit, PlatformTransactionManager txm, PerfEvents perf, ReconDiffs reconDiffs, app.crm.approval.api.LargeAmountAlerts largeAlerts,
      WithdrawAddressService addresses, RestoreGate restore, AfterCommitDispatcher dispatcher, app.crm.admin.api.StaffDirectory staffDir,
      app.crm.mtsync.api.MtAlerts alerts) {
    this.staffDir = staffDir;
    this.dispatcher = dispatcher;
    this.alerts = alerts;
    this.largeAlerts = largeAlerts;
    this.restore = restore;
    this.perf = perf;
    this.reconDiffs = reconDiffs;
    this.addresses = addresses;
    this.repo = repo;
    this.suspendRepo = suspendRepo;
    this.funds = funds;
    this.wallet = wallet;
    this.wallets = wallets;
    this.approvals = approvals;
    this.customers = customers;
    this.docNo = docNo;
    this.topUp = topUp;
    this.mailer = mailer;
    this.restrictions = restrictions;
    this.settings = settings;
    this.limiter = limiter;
    this.jdbc = jdbc;
    this.clock = clock;
    this.audit = audit;
    this.tx = new TransactionTemplate(txm);
  }

  @Override
  public View submit(long customerId, String chain, String address, BigDecimal amount, String requestId) {
    return submit(customerId, chain, address, amount, requestId, () -> {});
  }

  /**
   * 门户提交用：{@code inTxFirst} 在建单事务里锁完客户行后第一个跑（门户传"用掉出金验证码"）。所有业务检查都在它前面，
   * 被拒的提交不用掉验证码；建单事务回滚（比如并发下余额不够冻结）码也跟着回滚（crm-regression-fix-a#1 X11 / X34）。
   * 同一请求编号的重放不跑它（不建单）。
   */
  public View submit(long customerId, String chain, String address, BigDecimal amount, String requestId, Runnable inTxFirst) {
    // AC-05-73 / 限流规矩：同一请求编号的重复提交只算一次，所以先按（客户、请求编号）查回，查到就原样返回、不计数。
    String rid = requestId == null ? "" : requestId.strip();
    if (rid.isEmpty() || rid.length() > 64) throw new BizException(400, "REQUEST_ID_INVALID", "请求编号必填（最多 64 个字符）");
    WithdrawalRepo.Row first = repo.byRequest(customerId, rid);
    if (first != null) {
      return replay(first, chain, address, amount);
    }
    // B7-2：恢复数据待确认 → 409，不建单、不冻结、不计限次（放在计数前面，被拦下没有任何副作用）
    restore.requireOpen("提交出金");

    // 被后续规则拦下的提交也算一次（任务书：被拦下的也算一次）；限流坏了不放行，和验证码一致。
    WithdrawSettings.Snapshot s = settings.snapshot();
    try {
      FixedWindowLimiter.Result hit = limiter.hit("wdr:submit:" + customerId, s.ratePerMinute(), Duration.ofMinutes(1));
      if (!hit.allowed()) {
        // #263 审查 🟡2（Amos 12-30 定：被业务规则拒的照旧算次数，但提示要讲清楚）
        throw new BizException(429, "WITHDRAW_RATE_LIMITED", "提交太频繁：每分钟最多提交 " + s.ratePerMinute() + " 次出金（被金额、地址等规则拒绝的也算），请 1 分钟后再试",
            Map.of("limit", s.ratePerMinute(), "retryAfter", Math.max(1, hit.retryAfterSeconds())));
      }
    } catch (FixedWindowLimiter.Unavailable e) {
      try {
        mailer.alert(TemplateKey.LIMITER_DOWN, MailVars.of().put("service", "Redis 固定窗口"));
      } catch (RuntimeException alertError) {
        log.error("出金限流服务不可用，告警邮件也没发出去", alertError);
      }
      throw new BizException(503, "LIMITER_UNAVAILABLE", "系统繁忙，请稍后再试");
    }

    String c = chain(chain);
    // R-05-02 原文顺序：限制出金 → 改邮箱后 N 小时内 → 单笔 / 当天上限 → 下限 → 地址格式 → 出金开关 → 欠款 → 可用余额 → 可出金额。
    if (!restrictions.canWithdraw(customerId)) {
      throw new BizException(409, "WITHDRAW_RESTRICTED", "暂不能出金，请联系客服");
    }
    rejectIfEmailJustChanged(customerId, s.emailChangeHoldHours());
    if (amount == null || amount.signum() <= 0 || amount.scale() > 2) {
      throw new BizException(400, "AMOUNT_INVALID", "金额必须大于 0、最多两位小数");
    }
    Amounts.requireNotTooLarge(amount);
    if (amount.compareTo(s.maxPerTx()) > 0) {
      throw new BizException(409, "WITHDRAW_LIMIT_PER_TX", "单笔最多 " + money(s.maxPerTx()) + " USDT");
    }
    BigDecimal used = submittedToday(customerId);
    if (used.add(amount).compareTo(s.maxPerDay()) > 0) {
      BigDecimal remaining = s.maxPerDay().subtract(used).max(BigDecimal.ZERO);
      throw new BizException(409, "WITHDRAW_LIMIT_PER_DAY", "今日最多 " + money(s.maxPerDay())
          + " USDT，已提交 " + money(used) + "，剩余 " + money(remaining) + " USDT");
    }
    if (amount.compareTo(s.min()) < 0) {
      throw new BizException(400, "WITHDRAW_BELOW_MIN", "单笔最少 " + money(s.min()) + " USDT");
    }
    String addr = address == null ? "" : address.strip();
    validateAddress(c, addr);
    // B6-11b：后台停用了的地址（KH-07★）不能再出金；在途的单不受影响（只在提交时核）
    if (addresses.blocked(customerId, c, addr)) {
      throw new BizException(409, "WITHDRAW_ADDRESS_BLOCKED", "这个地址已停用，请换一个地址或联系客服");
    }
    if (!s.enabled()) {
      throw new BizException(503, "WITHDRAW_DISABLED", "出金暂不可用，请稍后再试");
    }

    wallets.ensureBoth(customerId); // 事务外（crm-wallet-odku-deadlock#1：createBoth 只许注册和 ensureBoth 调）
    WalletOps.State st = wallet.read(customerId, Wallets.MAIN);
    if (st.debt() != null && st.debt().signum() > 0) {
      throw new BizException(409, "WITHDRAW_DEBT", "请先处理欠款");
    }
    BigDecimal available = st.available();
    if (available.compareTo(amount) < 0) {
      throw new BizException(409, "WITHDRAW_INSUFFICIENT", "可用余额不足");
    }
    BigDecimal held = makeupHeld(customerId, available, s.makeupHoldHours());
    BigDecimal withdrawable = available.subtract(held);
    if (amount.compareTo(withdrawable) > 0) {
      if (held.signum() > 0) {
        throw new BizException(409, "WITHDRAW_MAKEUP_HOLD", "其中 " + money(held) + " 为补单入账，"
            + makeupUnlockAt(customerId, s.makeupHoldHours()).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
            + " 起可提");
      }
      throw new BizException(409, "WITHDRAW_OVER_AVAILABLE", "超过可出金额，最多可出 " + money(withdrawable) + " USDT");
    }

    Customers.Customer customer = customers.get(customerId);

    // 单号、审批单号都在事务外取（技术方案 3.6；事务里取号会一个请求占两个连接）
    String txNo = docNo.next(DocNo.Type.WDR, ServerTime.serverDay(clock.instant()));
    String aprNo = approvals.allocateNo();
    String payload = payload(customer, c, addr, amount);
    String summary = customer.auditName() + " · " + amount.setScale(2).toPlainString() + " USDT · " + c;
    NewFundTx cmd = NewFundTx.of(FundTxType.WITHDRAW).customer(customerId).amount(amount).walletKind(Wallets.MAIN)
        .request("CUSTOMER", customerId, rid).actor(new Audit.Actor(Audit.ActorType.CUSTOMER, customerId, customer.auditName()))
        .source("PORTAL").to(c, addr).txNo(txNo);

    try {
      FundTx fund = tx.execute(txSt -> {
        // #177 方向 B：第一步锁客户行（全局"客户行 → 钱包 → 出金单"；本事务会写站内信 / 业绩 / 差异等带客户外键的行）
        Customers.Customer lockedCustomer = customers.lockAndRead(customerId).customer();
        inTxFirst.run();
        FundTx f = funds.createInTx(cmd);
        wallet.freeze(customerId, Wallets.MAIN, amount, f.id());
        approvals.createWithNo(aprNo, WithdrawalApprovalHandler.TYPE, String.valueOf(f.id()), summary, payload,
            "CUSTOMER", customerId, customer.auditName(),
            new Audit.Actor(Audit.ActorType.CUSTOMER, customerId, customer.auditName()), "127.0.0.1");
        // 资金 1 / 通知 1 第一步：站内信、发件箱和建单同一事务（以前提交后在事务外写，提交后连不上库就丢）；
        // 客户行第一步已锁，用锁住时读到的客户（规则 15 #11），写失败整个提交回滚
        notifySubmitted(customerId, amount, lockedCustomer, addr, c);
        return f;
      });
      return view(repo.byId(fund.id()));
    } catch (org.springframework.dao.DuplicateKeyException e) {
      WithdrawalRepo.Row again = repo.byRequest(customerId, rid);
      if (again == null) throw e;
      if (!again.chain().equals(c) || !again.address().equals(addr) || again.amount().compareTo(amount) != 0) {
        throw new BizException(409, FundTxService.REQUEST_ID_USED, "请求编号已用过");
      }
      return view(again);
    }
  }

  /**
   * 第 7 批 B7-7（R-05-02、AC-05-53）：改邮箱后 {@code hours} 小时内不能出金。按 {@code customer.email_changed_at} + 时长判，
   * 现在（crm 时钟）<b>早于</b>解禁时刻就拦：改后 23:59:59 拦、正好 24:00:00 放。没改过（空）不拦。只读、不写任何东西（拒绝没有副作用）。
   */
  private void rejectIfEmailJustChanged(long customerId, int hours) {
    LocalDateTime changed = customers.emailChangedAt(customerId);
    if (changed == null) return;
    java.time.Instant unlock = changed.toInstant(ZoneOffset.UTC).plus(Duration.ofHours(hours));
    if (clock.instant().isBefore(unlock)) {
      throw new BizException(409, "WITHDRAW_EMAIL_CHANGED", "改邮箱后 " + hours + " 小时内不能出金", Map.of("hours", hours));
    }
  }

  @Override
  public long approvalId(long withdrawalId) {
    List<Long> ids = jdbc.queryForList("SELECT id FROM approval WHERE type=? AND ref_id=? ORDER BY id DESC LIMIT 1",
        Long.class, WithdrawalApprovalHandler.TYPE, String.valueOf(withdrawalId));
    if (ids.isEmpty()) throw new BizException(404, "APPROVAL_NOT_FOUND", "这张出金单没有审批单");
    return ids.get(0);
  }

  @Override
  public View get(long withdrawalId) {
    WithdrawalRepo.Row row = repo.byId(withdrawalId);
    if (row == null) throw new BizException(404, "WITHDRAWAL_NOT_FOUND", "出金单不存在");
    return view(row);
  }

  /**
   * 每 5 分钟查询一轮（回调和查询走同一个函数）。有付款编号的按编号查；TG-1 上线后，
   * 没有编号的（发送超时 / 丢回应）按出金单号查回来，补上 TopUP 的付款编号。
   * 返回这一轮真正推进了状态的笔数，给契约 C-3 和定时任务日志用。
   */
  @Override
  public int queryRound() {
    // B7-2：恢复数据待确认，这一轮不查（查到的结果会退回钱包 / 结算，等财务核对后由 B7-3 / B7-4 处理）
    if (restore.pending()) return 0;
    int changed = 0;
    // #347 审查 crm-review#78 🟡2：逐单 try/catch。一张单出错（例如客户通知写失败、整张单回滚）记日志和一条高级提醒，接着查下一张；
    // 出错的单下一轮照样再查（提醒按单号去重：同一张单还有一条待处理的就不再写、不再发信）
    for (Long id : repo.queryCandidates(200)) {
      try {
        if (queryOne(id)) changed++;
      } catch (RuntimeException e) {
        log.error("出金 {} 这一轮查询 / 处理出错，跳过，下一轮再查", id, e);
        alertQueryFailed(id, e);
      }
    }
    return changed;
  }

  /** 查一张并处理；true = 状态变了 */
  private boolean queryOne(long id) {
    WithdrawalRepo.Row row = repo.byId(id);
    if (row == null || DONE.equals(row.status()) || REFUNDED.equals(row.status())) return false;
    TopUpPayout.PayoutResponse r;
    if (row.payoutNo() != null) {
      r = topUp.queryWithdrawal(row.payoutNo());
    } else if (topUp.tg1Online()) {
      r = topUp.queryByMerchantRef(row.txNo());
    } else {
      return false;
    }
    if (!r.ok()) return false;
    if (row.payoutNo() == null && r.withdrawalNo() != null) {
      savePayoutNo(id, r.withdrawalNo(), attempts(row) + 1, r.status());
      row = repo.byId(id);
      if (row == null) return false;
    }
    return applyPayout(id, r.status(), r.txid(), r.reason());
  }

  private void alertQueryFailed(long id, RuntimeException cause) {
    try {
      String why = cause.getClass().getSimpleName();
      // crm-review#79 🟢：正文带单号（财务按单号找单），取不到单号时只写 id
      String txNo = null;
      try {
        WithdrawalRepo.Row row = repo.byId(id);
        txNo = row == null ? null : row.txNo();
      } catch (RuntimeException ignore) {
        // 库连不上时提醒多半也写不进去，下面照样试一次
      }
      String which = txNo == null ? "出金单 id " + id : "出金单 " + txNo + "（id " + id + "）";
      String whichEn = txNo == null ? "withdrawal id " + id : "withdrawal " + txNo + " (id " + id + ")";
      alerts.raiseMonitor(new app.crm.mtsync.api.MtAlerts.Alert(app.crm.mtsync.api.MtAlerts.Level.HIGH, QUERY_FAILED_ALERT, QUERY_FAILED_ALERT + ":" + id,
          "出金查询处理出错（" + which + "）", "Withdrawal status query failed (" + whichEn + ")",
          "定时查询 TopUP 出金状态时，" + which + " 处理出错（" + why + "），这张单整张回滚、状态没变；其余单照常处理，这张下一轮会再查。一直出错请看应用日志。",
          "While querying TopUP for withdrawal status, " + whichEn + " failed (" + why + "). It was rolled back and its status is unchanged; the others"
              + " went on as usual and this one will be queried again next round. If it keeps failing, check the application log."),
          java.util.Set.of(app.crm.alert.api.AlertCategory.UNK), false, null);
    } catch (RuntimeException alertError) {
      log.error("出金 {} 查询出错的提醒也没写进去", id, alertError);
    }
  }

  /** 定时重发：转成 B4-6 的自动再发（同一单号、锁里重查、发前查限制和欠款）。 */
  public int retryWaiting() {
    return resendRound();
  }

  // ------------------------------------------------------------------ 契约 D：挂起 / 欠款 / 撤回

  private static String reasonText(String reason) {
    return switch (reason == null ? "" : reason) {
      case RISK -> "风控限制出金";
      case REVERSAL -> "入金冲正";
      case DEBT -> "客户有欠款";
      case RESTORE_DIFF -> "恢复后差异";
      default -> throw new BizException(400, "REASON_INVALID", "挂起原因只能是 RISK / REVERSAL / DEBT / RESTORE_DIFF");
    };
  }

  private static void requireTx() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new org.springframework.transaction.IllegalTransactionStateException("出金挂起必须在调用方事务里调用");
    }
  }

  @Override
  public boolean add(long withdrawalId, String reason, Audit.Actor actor) {
    requireTx();
    String text = reasonText(reason);
    WithdrawalRepo.Row peek = repo.byId(withdrawalId);
    if (peek == null) return false;
    if ("PENDING".equals(peek.status())) {
      repo.lockWallet(peek.customerId(), Wallets.MAIN);
      repo.lockForUpdate(withdrawalId);
      return addApprovalReason(withdrawalId, reason, text, actor);
    }
    if (WAIT_PAYMENT.equals(peek.status())) {
      repo.lockWallet(peek.customerId(), Wallets.MAIN);
      WithdrawalRepo.Row row = repo.lockForUpdate(withdrawalId);
      if (row == null || !WAIT_PAYMENT.equals(row.status())) return false;
      return addPayoutReasonLocked(row, reason, text, actor);
    }
    return false;
  }

  @Override
  public boolean remove(long withdrawalId, String reason, Audit.Actor actor) {
    requireTx();
    reasonText(reason);
    WithdrawalRepo.Row peek = repo.byId(withdrawalId);
    if (peek == null) return false;
    if ("PENDING".equals(peek.status())) {
      repo.lockWallet(peek.customerId(), Wallets.MAIN);
      repo.lockForUpdate(withdrawalId);
      return removeApprovalReason(withdrawalId, reason, actor);
    }
    if (WAIT_PAYMENT.equals(peek.status())) {
      repo.lockWallet(peek.customerId(), Wallets.MAIN);
      repo.lockForUpdate(withdrawalId);
      return removePayoutReasonLocked(withdrawalId, reason, actor);
    }
    return false;
  }

  @Override
  public int addForCustomer(long customerId, String reason, Audit.Actor actor) {
    requireTx();
    // #177 方向 B：调用方已锁这位客户的客户行（审批中心按客户挂起 / 撤挂起不再自己锁、也不重锁），测试配置下断言
    app.crm.customer.api.CustomerLocks.requireHeld(customerId, "按客户挂起 / 撤挂起出金");
    String text = reasonText(reason);
    repo.lockWallet(customerId, Wallets.MAIN);
    List<WithdrawalRepo.Row> open = repo.lockOpenByCustomer(customerId);
    int n = 0;
    // 先审批单（审批层，两段式：先锁完所有审批单再锁原因行，规则 15 #21），再待付款原因（挂起原因层）；LockOrder 按源码顺序看。
    // 某一张状态已变（FINISHED / WITHDRAWN / STATE_CHANGED）只跳过这一张
    n += approvals.addSuspendForWithdrawals(pendingIds(open), reason, text, actor == null ? Audit.Actor.system() : actor);
    // 存量 #4（crm-gap-insert-legacy#1）：待付款原因先全插、再逐张加锁读判重（WithdrawalSuspendRepo#addAll）
    n += addPayoutReasonsLocked(open.stream().filter(r -> WAIT_PAYMENT.equals(r.status()))
        .map(r -> new WithdrawalSuspendRepo.Want(r.id(), reason)).toList(), text, actor, false);
    return n;
  }

  @Override
  public int removeForCustomer(long customerId, String reason, Audit.Actor actor) {
    requireTx();
    // #177 方向 B：调用方已锁这位客户的客户行（审批中心按客户挂起 / 撤挂起不再自己锁、也不重锁），测试配置下断言
    app.crm.customer.api.CustomerLocks.requireHeld(customerId, "按客户挂起 / 撤挂起出金");
    reasonText(reason);
    repo.lockWallet(customerId, Wallets.MAIN);
    List<WithdrawalRepo.Row> open = repo.lockOpenByCustomer(customerId);
    int n = 0;
    n += approvals.removeSuspendForWithdrawals(pendingIds(open), reason, actor == null ? Audit.Actor.system() : actor);
    for (WithdrawalRepo.Row row : open) {
      if (WAIT_PAYMENT.equals(row.status()) && removePayoutReasonLocked(row.id(), reason, actor)) n++;
    }
    return n;
  }

  /** 待审批（PENDING）的出金单号，按出金单号从小到大（lockOpenByCustomer 已排好） */
  private static List<Long> pendingIds(List<WithdrawalRepo.Row> rows) {
    return rows.stream().filter(r -> "PENDING".equals(r.status())).map(WithdrawalRepo.Row::id).toList();
  }

  private boolean addApprovalReason(long withdrawalId, String code, String text, Audit.Actor actor) {
    return approvals.addSuspendForWithdrawal(withdrawalId, code, text, actor == null ? Audit.Actor.system() : actor);
  }

  private boolean removeApprovalReason(long withdrawalId, String code, Audit.Actor actor) {
    return approvals.removeSuspendForWithdrawal(withdrawalId, code, actor == null ? Audit.Actor.system() : actor);
  }

  /**
   * 回调冲正专用：调用方已锁客户行；锁钱包 → 加锁读出金单（rule15-fix #3：以前普通读，排在锁审批单、挂起原因之前定下快照）→ 先审批单（PENDING，两段式）
   * 再待付款原因（WAIT_PAYMENT）。
   */
  @Override
  public int addReversalForCustomer(long customerId) {
    requireTx();
    // #177 方向 B：调用方已锁这位客户的客户行（审批中心按客户挂起 / 撤挂起不再自己锁、也不重锁），测试配置下断言
    app.crm.customer.api.CustomerLocks.requireHeld(customerId, "按客户挂起 / 撤挂起出金");
    // 客户行由调用方先锁（接口注释；rule15-fix：调用方锁客户行后先锁入金单，这里再锁客户行会违反全局锁顺序；CallerLocksCustomerTest 守）
    repo.lockWallet(customerId, Wallets.MAIN);
    List<WithdrawalRepo.Row> open = repo.lockOpenByCustomer(customerId);
    int n = approvals.addSuspendForWithdrawals(pendingIds(open), REVERSAL, reasonText(REVERSAL), Audit.Actor.system());
    // 存量 #7（crm-gap-insert-legacy#1）：先全插、再逐张加锁读判重；回调冲正不记审计（同以前）
    n += suspendRepo.addAll(open.stream().filter(r -> WAIT_PAYMENT.equals(r.status()))
        .map(r -> new WithdrawalSuspendRepo.Want(r.id(), REVERSAL)).toList(), ClockConfig.utc(clock), false).size();
    return n;
  }

  /** Q-D5：钱包锁已拿到后，撤这个客户全部 REVERSAL（approval_suspend + payout_suspend），不锁 fund_tx。 */
  public int clearReversalForCustomer(long customerId) {
    requireTx();
    // #177 方向 B：调用方已锁这位客户的客户行（审批中心按客户挂起 / 撤挂起不再自己锁、也不重锁），测试配置下断言
    app.crm.customer.api.CustomerLocks.requireHeld(customerId, "按客户挂起 / 撤挂起出金");
    repo.lockWallet(customerId, Wallets.MAIN);
    int n = approvals.removeSuspendForWithdrawals(pendingIds(repo.lockOpenByCustomer(customerId)), REVERSAL, Audit.Actor.system());
    n += suspendRepo.removeByCustomerReason(customerId, REVERSAL, ClockConfig.utc(clock));
    return n;
  }

  @Override
  public List<String> activeReasons(long withdrawalId) {
    List<String> out = new ArrayList<>(suspendRepo.activeReasons(withdrawalId));
    for (String code : approvals.activeCodesForWithdrawal(withdrawalId)) {
      if (!out.contains(code)) out.add(code);
    }
    return out;
  }

  @Override
  public WithdrawalPayoutOps.View withdrawByCustomer(long customerId, long withdrawalId, String ip) {
    WithdrawalRepo.Row peek = repo.byId(withdrawalId);
    if (peek == null || peek.customerId() != customerId) {
      throw new BizException(404, "WITHDRAWAL_NOT_FOUND", "没有这笔出金");
    }
    if (PENDING_FIN_CONFIRM.equals(peek.status())) {
      // B7-2（S-Q60）：恢复数据后待财务确认的出金不能撤回（钱可能已经付出去了）
      throw new BizException(409, RestoreGate.CODE, "这笔出金在付款处理中，暂时不能撤回");
    }
    if ("PENDING".equals(peek.status())) {
      Audit.Actor actor = new Audit.Actor(Audit.ActorType.CUSTOMER, customerId, customerName(customerId));
      // 事务外定位审批单，再开事务（在调用方事务里调时并进去）；LockOrder 规则 15
      app.crm.approval.api.ApprovalCenter.Located located = approvals.locateByCustomer(WithdrawalApprovalHandler.TYPE, String.valueOf(withdrawalId), customerId);
      tx.executeWithoutResult(s -> {
        // 客户撤回的事务第一把锁：客户行（按主键，全局锁顺序里客户行在这三种单的业务单之前）。审批单已在事务外定位，事务里不再有加锁前的普通读（规则 15）；
        // 也让处理器里带 CTE 的加锁读不会成为事务第一句（规则 13）
        customers.lockForUpdate(customerId);
        approvals.withdrawByCustomer(located, actor, ip);
      });
      return get(withdrawalId);
    }
    if (!WAIT_PAYMENT.equals(peek.status())) {
      throw new BizException(409, STATE_CHANGED, "状态已变化，请刷新");
    }
    // AC-05-80：TG-1 上线后，撤回前按单号查一次 TopUP；查到已有付款就不让撤，冻结不动，转财务待办。
    if (topUp.tg1Online()) {
      TopUpPayout.PayoutResponse found = topUp.queryByMerchantRef(peek.txNo());
      if (found.ok() && found.withdrawalNo() != null) {
        markUnknown(peek, attempts(peek), "按单号在 TopUP 查到已有付款，客户撤回被拒，转财务待办");
        throw new BizException(409, STATE_CHANGED, "状态已变化，请刷新");
      }
    }
    Audit.Actor actor = new Audit.Actor(Audit.ActorType.CUSTOMER, customerId, customerName(customerId));
    tx.executeWithoutResult(s -> {
      // #177 方向 B：第一步锁客户行（全局"客户行 → 钱包 → 出金单"；本事务会写站内信 / 业绩 / 差异等带客户外键的行）
      customers.lockForUpdate(customerId);
      repo.lockWallet(customerId, Wallets.MAIN);
      WithdrawalRepo.Row row = repo.lockForUpdate(withdrawalId);
      if (row == null || row.customerId() != customerId) throw new BizException(404, "WITHDRAWAL_NOT_FOUND", "没有这笔出金");
      if (!WAIT_PAYMENT.equals(row.status()) || suspendRepo.lockActive(withdrawalId).isEmpty()) {
        throw new BizException(409, STATE_CHANGED, "状态已变化，请刷新");
      }
      wallet.unfreeze(customerId, Wallets.MAIN, row.amount(), withdrawalId);
      funds.transition(withdrawalId, FundTxStatus.WITHDRAWN, actor, "客户撤回待付款挂起中的出金");
      suspendRepo.removeAll(withdrawalId, ClockConfig.utc(clock));
      audit.write(new Audit.Entry(actor, AuditQuery.FUNDS, "fund_tx", String.valueOf(withdrawalId), "客户撤回出金",
          Map.of("status", WAIT_PAYMENT), Map.of("status", WITHDRAWN, "amount", row.amount().setScale(2).toPlainString()),
          null, ip, "待付款挂起中客户撤回", false));
    });
    return get(withdrawalId);
  }

  @Override
  public int resendRound() {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("resendRound 不能在事务里调（要发 HTTP）");
    }
    // B7-2：恢复数据待确认，这一轮不重发（待付款的单启动转换后已是待财务确认；转换之前也不能发）
    if (restore.pending()) return 0;
    int sent = 0;
    for (Long id : repo.waitPaymentIds(200)) {
      WithdrawalRepo.Row peek = repo.byId(id);
      if (peek == null || !WAIT_PAYMENT.equals(peek.status())) continue;
      Boolean claimed = tx.execute(s -> {
        // #177 方向 B：第一步锁客户行（全局"客户行 → 钱包 → 出金单"；本事务会写站内信 / 业绩 / 差异等带客户外键的行）
        customers.lockForUpdate(peek.customerId());
        // 规则 15 #27（crm-rule15-legacy#1 PR②）：冲正差异、风控限制在锁客户行后马上加锁读（「对账差异」「客户限制」两层都在客户行之后、钱包之前），
        // 以前锁完挂起原因后才普通读，快照定在那里、之后补挂起还要再锁
        boolean reversal = hasUnresolvedReversalLocked(peek.customerId());
        boolean canWithdraw = restrictions.canWithdrawLocked(peek.customerId());
        WalletOps.State walletState = repo.lockWallet(peek.customerId(), Wallets.MAIN);
        WithdrawalRepo.Row row = repo.lockForUpdate(id);
        if (row == null || !WAIT_PAYMENT.equals(row.status())) return false;
        if (row.restoreCheck()) return false; // B7-3 标了再发：等 B7-4 确认后按顺序发，这里不捡（#157 审查 🟡4）
        // 存量 #4（crm-gap-insert-legacy#1）：要补挂的先插、再加锁读（已经挂着任何原因就删掉刚插的、跳过，同以前）；不补挂的才只加锁读
        String hold = !canWithdraw ? RISK : walletState.debt().signum() > 0 ? DEBT : reversal ? REVERSAL : null;
        if (hold != null) {
          addPayoutReasonsLocked(List.of(new WithdrawalSuspendRepo.Want(id, hold)), HOLD_TEXT.get(hold), Audit.Actor.system(), true);
          return false;
        }
        if (!suspendRepo.lockActive(id).isEmpty()) return false;
        funds.transition(id, FundTxStatus.PAYING, Audit.Actor.system(), "挂起解除，同一单号自动再发");
        return true;
      });
      // crm-async-dispatch#2（#276 审查 🟡3）：真发了才算（别人抢占着、发前核对没过的不算）
      if (Boolean.TRUE.equals(claimed) && sendPayout(id)) sent++;
    }
    return sent;
  }

  // ------------------------------------------------------------------ 第 7 批 B7-4：恢复确认后发标了再发的出金

  /** 恢复确认后要发的出金：核对标了再发（待付款、restore_check 还是 PENDING_CHECK）、没在挂起中；按单号先后，只读 */
  public List<Long> restoreResendIds() {
    return jdbc.queryForList("SELECT f.id FROM fund_tx f WHERE f.type='WITHDRAW' AND f.status='WAIT_PAYMENT' AND f.restore_check='PENDING_CHECK'"
        + " AND NOT EXISTS (SELECT 1 FROM payout_suspend s WHERE s.fund_tx_id=f.id AND s.removed_at_utc IS NULL) ORDER BY f.id", Long.class);
  }

  /** 标了再发、但还在挂起中的出金（预览单列，不计入合计；挂起解除后进 {@link #restoreResendIds}）；只读 */
  public List<Long> restoreResendHeldIds() {
    return jdbc.queryForList("SELECT f.id FROM fund_tx f WHERE f.type='WITHDRAW' AND f.status='WAIT_PAYMENT' AND f.restore_check='PENDING_CHECK'"
        + " AND EXISTS (SELECT 1 FROM payout_suspend s WHERE s.fund_tx_id=f.id AND s.removed_at_utc IS NULL) ORDER BY f.id", Long.class);
  }

  /**
   * 恢复确认后发一张标了再发的出金（R-43-05 ③、R-05-19、AC-05-74、AC-05-75 a）：原单号、新 Idempotency-Key（第 n+1 次），出金开关关着也发（开关只拦新提交）。
   * 锁顺序同 {@link #resendRound}：钱包行 → 出金单；锁后再判状态和标记，发前查风控限制、欠款、冲正（R-05-20，有就挂起、不发）。
   * 认领时同一事务清掉标记和旧的付款编号（旧编号是备份里的，TopUP 查不到才标的再发）；HTTP 在事务提交后发，409 查回照旧走 {@link #sendPayout}（AC-05-75 b～d）。
   *
   * @return true = 这次发出了
   */
  public boolean resendAfterRestore(long id) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("resendAfterRestore 不能在事务里调（要发 HTTP）");
    if (restore.pending()) return false;
    WithdrawalRepo.Row peek = repo.byId(id);
    if (peek == null || !WAIT_PAYMENT.equals(peek.status())) return false;
    Boolean claimed = tx.execute(s -> {
      // #177 方向 B：第一步锁客户行（全局"客户行 → 钱包 → 出金单"；本事务会写站内信 / 业绩 / 差异等带客户外键的行）
      customers.lockForUpdate(peek.customerId());
      // 规则 15（crm-rule15-legacy#1 PR②，同 resendRound）：风控限制、未处理冲正用加锁读，紧跟客户行（「对账差异」「客户限制」两层在钱包之前）
      boolean reversal = hasUnresolvedReversalLocked(peek.customerId());
      boolean canWithdraw = restrictions.canWithdrawLocked(peek.customerId());
      WalletOps.State walletState = repo.lockWallet(peek.customerId(), Wallets.MAIN);
      WithdrawalRepo.Row row = repo.lockForUpdate(id);
      if (row == null || !WAIT_PAYMENT.equals(row.status()) || !row.restoreCheck()) return false;
      // 存量 #4（crm-gap-insert-legacy#1）：要补挂的先插、再加锁读（已经挂着任何原因就删掉刚插的、跳过，同以前）；不补挂的才只加锁读
      String hold = !canWithdraw ? RISK : walletState.debt().signum() > 0 ? DEBT : reversal ? REVERSAL : null;
      if (hold != null) {
        addPayoutReasonsLocked(List.of(new WithdrawalSuspendRepo.Want(id, hold)), HOLD_TEXT.get(hold), Audit.Actor.system(), true);
        return false;
      }
      if (!suspendRepo.lockActive(id).isEmpty()) return false;
      funds.transition(id, FundTxStatus.PAYING, Audit.Actor.system(), "恢复数据确认后，核对标了再发的出金用原单号发出");
      jdbc.update("UPDATE fund_tx SET restore_check='NONE', payout_no=NULL, payout_state=NULL, updated_at=? WHERE id=? AND type='WITHDRAW' AND status='PAYING'",
          ClockConfig.utc(clock), id);
      return true;
    });
    if (!Boolean.TRUE.equals(claimed)) return false;
    sendPayout(id);
    return true;
  }

  private boolean addPayoutReasonLocked(WithdrawalRepo.Row row, String reason, String text, Audit.Actor actor) {
    return addPayoutReasonsLocked(List.of(new WithdrawalSuspendRepo.Want(row.id(), reason)), text, actor, false) == 1;
  }

  /** 系统补挂的原因写进审计的说明（以前各处写死的同一组文字） */
  private static final Map<String, String> HOLD_TEXT = Map.of(RISK, "风控限制出金", DEBT, "客户有欠款", REVERSAL, "入金冲正");

  /**
   * 加待付款挂起原因：先全插、再逐张加锁读判重（{@link WithdrawalSuspendRepo#addAll}，存量 #4），每条真加上的记一条"出金挂起"审计；
   * text 为 null 时按原因取 {@link #HOLD_TEXT}。调用方已锁钱包 → 出金单。返回加上了几条
   */
  private int addPayoutReasonsLocked(List<WithdrawalSuspendRepo.Want> wants, String text, Audit.Actor actor, boolean skipIfAnyActive) {
    if (wants.isEmpty()) return 0;
    List<WithdrawalSuspendRepo.Want> added = suspendRepo.addAll(wants, ClockConfig.utc(clock), skipIfAnyActive);
    for (WithdrawalSuspendRepo.Want w : added) {
      audit.write(new Audit.Entry(actor == null ? Audit.Actor.system() : actor, AuditQuery.FUNDS, "fund_tx",
          String.valueOf(w.fundTxId()), "出金挂起", Map.of("status", WAIT_PAYMENT),
          Map.of("status", WAIT_PAYMENT, "reason", w.reason()), null, null, text != null ? text : HOLD_TEXT.get(w.reason()), false));
    }
    return added.size();
  }

  private boolean removePayoutReasonLocked(long withdrawalId, String reason, Audit.Actor actor) {
    boolean removed = suspendRepo.remove(withdrawalId, reason, ClockConfig.utc(clock));
    if (removed) {
      audit.write(new Audit.Entry(actor == null ? Audit.Actor.system() : actor, AuditQuery.FUNDS, "fund_tx",
          String.valueOf(withdrawalId), "出金解除挂起", Map.of("status", WAIT_PAYMENT),
          Map.of("status", WAIT_PAYMENT, "reason", reason), null, null, null, false));
    }
    return removed;
  }

  /** 撤回出金的审计经办人名：姓名空白用客户号（{@link Customers.Customer#auditName}）；读不到客户也不给 null（audit_log.actor_name 非空） */
  private String customerName(long customerId) {
    try {
      return customers.get(customerId).auditName();
    } catch (RuntimeException e) {
      return "客户 " + customerId;
    }
  }

  /** 回调和查询的共同入口。返回 true = 这次推进了状态（用于查询计数）；幂等，重复调用不重复动钱。 */
  public boolean applyPayout(long id, String topUpStatus, String txid, String reason) {
    // 客户号在开事务之前读：事务里必须在拿到钱包行、出金单两把锁之前不做普通读，
    // 否则可重复读的快照会定在旧状态，后面 funds.transition 的条件更新会改 0 行（契约 C-4 偶发 409）。
    WithdrawalRepo.Row before = repo.byId(id);
    String s = topUpStatus == null ? "" : topUpStatus.strip().toLowerCase(Locale.ROOT);
    if (before == null || DONE.equals(before.status())) return false;
    // B7-2（R-43-02）：待财务确认的出金收到付款结果——回调入口照常记 provider_callback，这里不改状态、不解冻、不再查
    if (PENDING_FIN_CONFIRM.equals(before.status())) return false;
    // B7-2（#150 审查 🟡②）：恢复数据待确认、单子没到终态（应用启动到转换做完之间还是付款中 / 待付款 / 不明）——同样只记、不推进，
    // 堵住"转换前回调把付款中改成已退回、钱退回钱包"的窗口；已完成 / 已退回等终态照旧（已退回再收"已付款"只记差异）
    if (heldOpen(before)) return false;
    // B6-5（R-05-16、AC-05-60）：已退回钱包之后又说"已付款"——单子不动，记差异 + 财务待办；别的状态对已退回的单照旧不理
    if (REFUNDED.equals(before.status())) {
      if (!"completed".equals(s)) return false;
      return Boolean.TRUE.equals(tx.execute(x -> applyPayoutInTx(id, before.customerId(), "completed", txid, reason)));
    }

    // 没有付款编号时无法按编号复核拒绝，不能直接退款。
    if ("rejected".equals(s) && before.payoutNo() == null) {
      // 没有付款编号无法再查：按付款状态不明处理（B4-4 的既有行为），仍不自动退款。
      markUnknown(before, attempts(before), "回调拒绝但没有付款编号，无法复核");
      markRejectedUnconfirmed(id, "回调拒绝但没有付款编号，无法复核");
      return true;
    }
    // AC-05-66：回调说 rejected，但再查一次仍是处理中——不退回、不改状态，只进财务待办。
    if ("rejected".equals(s) && before.payoutNo() != null) {
      TopUpPayout.PayoutResponse again = topUp.queryWithdrawal(before.payoutNo());
      if (!again.ok()) {
        markRejectedUnconfirmed(id, "回调拒绝后查询失败，未确认是否真的拒绝");
        return true;
      }
      String qs = lower(again.status());
      if ("rejected".equals(qs)) {
        s = "rejected";
      } else if ("completed".equals(qs)) {
        s = "completed"; // 回调拒绝但查询已付：按查询完成，不能把钱退回去
      } else if ("failed".equals(qs) || "cancelled".equals(qs) || "canceled".equals(qs)) {
        s = qs;
      } else {
        markRejectedUnconfirmed(id, "TopUP 回调拒绝但查询仍是 " + qs + "，不退回");
        return true;
      }
    }
    final String outcome = s;
    return Boolean.TRUE.equals(tx.execute(x -> applyPayoutInTx(id, before.customerId(), outcome, txid, reason)));
  }

  /** 按付款编号找回调和查询（回调只给 TopUP 的 withdrawal_no）。找不到返回 false，不抛给回调入口。 */
  public boolean applyPayoutByPayoutNo(String payoutNo, String topUpStatus, String txid, String reason) {
    WithdrawalRepo.Row row = repo.byPayoutNo(payoutNo);
    return row != null && applyPayout(row.id(), topUpStatus, txid, reason);
  }

  /** 锁住的出金单（{@link WithdrawalRepo#lockForUpdate}）转成 {@link FundTxService#transitionLocked} 要的那一份：只用到单号 / 类型 / 状态 / 金额 / 客户，其余列不读 */
  static FundTx lockedFund(WithdrawalRepo.Row row) {
    return new FundTx(row.id(), row.txNo(), app.crm.funds.api.FundTxType.WITHDRAW, FundTxStatus.valueOf(row.status()), row.customerId(), null, null, null,
        row.amount(), Wallets.MAIN, row.requestId(), null, null, null, null, null, null, null, null, null, null, row.payoutNo(), row.payoutAttempt(),
        row.chain(), row.address(), row.sentAt(), row.unknownAt(), null, false, row.reason(), row.createdAt(), null, null, null, null, null, null, null, null);
  }

  private boolean applyPayoutInTx(long id, long customerId, String topUpStatus, String txid, String reason) {
    // 锁顺序：客户行 → 钱包行 → 出金单 →（审批单由审批中心自己锁；这里不动审批单）。锁之前没有普通读。
    // #177 方向 B：第一步锁客户行（全局"客户行 → 钱包 → 出金单"；本事务会写站内信 / 业绩 / 差异等带客户外键的行）
    customers.lockForUpdate(customerId);
    repo.lockWallet(customerId, Wallets.MAIN);
    WithdrawalRepo.Row row = repo.lockForUpdate(id);
    String s = topUpStatus == null ? "" : topUpStatus.strip().toLowerCase(Locale.ROOT);
    if (row == null || DONE.equals(row.status())) return false;
    // 规则 15 #3（crm-rule15-legacy#1 PR②）：改状态用锁住时读到的这一份（transitionLocked），不走 transition 里的普通读回
    // （普通读定了快照，之后还要锁钱包结算 / 退回；各分支按源码先后都算走到）
    FundTx held = lockedFund(row);
    if (PENDING_FIN_CONFIRM.equals(row.status())) return false; // B7-2：锁后再判一次（转换和回调并发）
    if (REFUNDED.equals(row.status())) {
      // B6-5：锁住出金单后才判（和财务退回钱包同一把锁串行）；单子、钱包都不动
      if (!"completed".equals(s)) return false;
      return recordPaidAfterRefund(row, txid, null, "TopUP " + (reason == null ? "回调 / 查询" : reason) + "：已付款");
    }
    // 规则 15（crm-rule15-legacy#1 PR②）两段式：完成 / 拒绝两条分支先只做加锁和写（改状态、结算 / 解冻钱包），
    // 普通读（记业绩查当时的销售、读客户发通知）统一放到第二段。锁顺序检查把各分支按源码先后都算走到，
    // 以前"完成"分支记业绩的普通读排在"拒绝"分支解冻（锁钱包）之前
    String settled = null;
    if ("completed".equals(s)) {
      // 先改状态再结算：并发 / 重复回调下只有一个事务能走到这里；结算失败整个事务回滚，状态也不会留下。
      funds.transitionLocked(held, FundTxStatus.DONE, Audit.Actor.system(), "TopUP 付款完成" + (reason == null ? "" : "：" + reason));
      if (txid != null && !txid.isBlank()) {
        jdbc.update("UPDATE fund_tx SET paid_raw=?, updated_at=? WHERE id=? AND type='WITHDRAW'",
            txid.strip(), ClockConfig.utc(clock), id);
      }
      wallet.settleFrozen(row.customerId(), Wallets.MAIN, row.amount(), id);
      settled = "completed";
    } else if ("rejected".equals(s)) {
      // B4-5 / AC-05-03：只有「回调拒绝 + 再查仍是 rejected」才自动退回钱包，并给客户邮件 + 站内信。
      if (!PAYING.equals(row.status()) && !PAYOUT_UNKNOWN.equals(row.status())) return false;
      if (row.payoutMismatch()) { // 409 查回对不上：人工核对前不能自动退
        markPayoutState(id, "MISMATCH", true, row.unknownAt(), "查回对不上，等待人工核对");
        return false;
      }
      wallet.unfreeze(row.customerId(), Wallets.MAIN, row.amount(), id);
      funds.transitionLocked(held, FundTxStatus.REFUNDED, Audit.Actor.system(), "TopUP 审核拒绝，退回钱包");
      markPayoutState(id, "REJECTED", false, ClockConfig.utc(clock), null);
      settled = "rejected";
    }
    if ("completed".equals(settled)) {
      // B5-9 业绩"出金"（技术方案 7.7、R-12-09）：已完成那一刻、同一事务；记给那一刻的销售和团队（PerfEvents 按 MT5 时钟取"现在"再找段，crm-a-batch#2#4）
      perf.recordNow(PerfEvents.WITHDRAW, row.txNo(), row.customerId(), row.amount().negate());
      // 资金 1 / 通知 1 第二步：站内信 + 发件箱和回调事务同提交，写失败整个回滚（单子、钱包都不动，TopUP 重试 / 5 分钟查询再走一遍）
      writeDone(row, txid);
      return true;
    }
    if ("rejected".equals(settled)) {
      writeRefunded(row, "TopUP 审核拒绝", TemplateKey.CUST_WITHDRAW_REJECTED);
      return true;
    }

    // AC-05-04：failed / cancelled 是终态，不自动退；转财务待办，财务核对后可手动退回。
    if ("failed".equals(s) || "cancelled".equals(s) || "canceled".equals(s)) {
      if (PAYING.equals(row.status()) || WAIT_PAYMENT.equals(row.status())) {
        funds.transitionLocked(held, FundTxStatus.PAYOUT_UNKNOWN, Audit.Actor.system(), "TopUP 终态：" + s);
      }
      markPayoutState(id, "cancelled".equals(s) || "canceled".equals(s) ? "CLOSED" : "FAILED", false,
          row.unknownAt() == null ? ClockConfig.utc(clock) : row.unknownAt(), "TopUP 终态：" + s);
      return true;
    }

    // pending / approved / broadcast / reviewing / processing：还在处理，保持 / 回到付款中
    if (PAYOUT_UNKNOWN.equals(row.status())) {
      funds.transitionLocked(held, FundTxStatus.PAYING, Audit.Actor.system(), "TopUP 查询：仍在处理");
    }
    if ("reviewing".equals(s)) {
      markPayoutState(id, "REVIEWING", false, row.unknownAt(), "TopUP 审核中");
      return false;
    }
    if ("pending".equals(s) || "approved".equals(s) || "broadcast".equals(s)
        || "processing".equals(s) || "processing_withdrawal".equals(s)) {
      return false;
    }
    // B115：TopUP 回不认识的状态，不能继续当作付款中；转付款状态不明等人工处理。
    // 本事务已按"客户行 → 钱包 → 出金单"锁住这张单（之后还锁了挂起原因），不再重锁出金单（LockOrder 规则 1）。
    // 原状态按锁后读到的真实状态传（#290 审查 🟡1）：状态不明的上面已经转回付款中，传付款中；别的照实传——待付款的单
    // （回调入口没按状态挡，或查完到加锁之间被改成待付款）也转状态不明，不留在待付款等重发；付款中 / 待付款 / 状态不明以外的不动
    String from = PAYOUT_UNKNOWN.equals(row.status()) ? PAYING : row.status();
    markPayoutUnknownLocked(row, from, attempts(row), "UNKNOWN", 0, "TopUP 未知状态：" + s);
    return true;
  }

  /** 审批通过：原子认领成付款中；事务提交后交给发送线程发 TopUP（不能在事务里发 HTTP）。
   * 审批中心已经按「钱包行 → 出金单 → 审批单」锁好，这里不再加锁（同一事务里重锁更高层会被 LockOrder 报）。 */
  /**
   * 审批通过（审批中心通过事务里，处理器 lockSubject 已锁钱包行、出金单）：客户、状态是锁住时读的，不再普通读出金单
   * （规则 15：普通读定了快照、之后还要再锁钱包；crm-rule15-legacy#1 PR②）
   */
  void approved(long id, long customerId, String status, long reviewerId, String reviewerName, boolean restoreCheck) {
    if (!"PENDING".equals(status)) throw new BizException(409, "WITHDRAWAL_STATE", "这张出金单不在待审批状态");
    WalletOps.State walletState = repo.lockWallet(customerId, Wallets.MAIN);
    if (walletState.debt().signum() > 0) {
      throw new BizException(409, "CUSTOMER_HAS_DEBT", "客户有欠款 " + money(walletState.debt()) + "，请先处理");
    }
    // B7-2（N17 ①）：恢复数据待确认，或这张单恢复后被标了要核对 → 待财务确认，不进付款、不发
    // 规则 15（crm-rule15-legacy#1 PR②）：审批通过事务里锁完审批单后看恢复待确认，用加锁读（「审批时核对」层）
    if (restore.pendingLocked() || restoreCheck) {
      funds.transition(id, FundTxStatus.PENDING_FIN_CONFIRM, Audit.Actor.staff(reviewerId, reviewerName), "出金审批通过；恢复数据待确认，等财务确认后再发");
      // B7-3：核对页"恢复前"一列（审批中通过的，恢复前是待审批；从没发过 TopUP）
      jdbc.update("UPDATE fund_tx SET restore_prev_status='PENDING' WHERE id=? AND type='WITHDRAW' AND status='PENDING_FIN_CONFIRM'", id);
      return;
    }
    funds.transition(id, FundTxStatus.PAYING, Audit.Actor.staff(reviewerId, reviewerName), "出金审批通过，发 TopUP");
    dispatcher.afterCommit("出金 " + id + " 发 TopUP", () -> sendPayout(id));
  }

  /** 审批驳回（审批中心驳回事务里，处理器已锁钱包行、出金单）：状态、客户、金额是锁住时读的，不再普通读出金单（规则 15，同上） */
  void rejected(long id, long customerId, BigDecimal amount, String status, long reviewerId, String reviewerName, String reason) {
    if (!"PENDING".equals(status)) return;
    // WalletOps.unfreeze 自己锁同一行钱包；审批中心在 lockSubject 里已经锁过它（RELOCK 登记的同一行重锁）
    wallet.unfreeze(customerId, Wallets.MAIN, amount, id);
    funds.transition(id, FundTxStatus.REJECTED, Audit.Actor.staff(reviewerId, reviewerName), "出金审批驳回：" + reason);
    notifyRejected(customerId, amount, reason);
  }

  /** 客户撤回出金（审批中心撤回事务里，处理器已锁钱包行、出金单）：状态、客户、金额是锁住时读的 */
  void withdrawn(long id, long customerId, java.math.BigDecimal amount, String status) {
    if (!"PENDING".equals(status)) return;
    wallet.unfreeze(customerId, Wallets.MAIN, amount, id);
    funds.transition(id, FundTxStatus.WITHDRAWN, Audit.Actor.system(), "客户撤回出金");
  }

  /**
   * 补发（crm-async-dispatch#1，{@link WithdrawalPayoutJob} 每分钟调）：付款中、还没有付款编号、2 分钟没人在发的单再发一次。
   * 补的是"提交后交给发送线程、还没发进程就重启了 / 队列满没交进去 / 发到一半进程挂了"的单——以前（同一线程发的时候）进程在提交后、发 HTTP 前挂掉，
   * 这张单就一直停在付款中：{@link #queryRound} 没付款编号时只有 TG-1 上线才按单号查，{@link #resendRound} 只捡待付款（问题索引《资金》）。
   * 恢复数据待确认时整轮不发（同 resendRound）；标了"恢复核对"的、挂起中的不捡。发之前同样抢占（{@link #sendPayout}），和发送线程同时到也只发一次。
   */
  public int redispatchRound() {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("redispatchRound 不能在事务里调（要发 HTTP）");
    }
    if (restore.pending()) return 0;
    LocalDateTime now = ClockConfig.utc(clock);
    LocalDateTime before = now.minus(DISPATCH_STALE);
    expireUndispatched(now);
    int sent = 0;
    for (Long id : repo.undispatchedIds(before, now.minus(DISPATCH_MAX_AGE), 200)) {
      if (sendPayout(id)) sent++;
    }
    return sent;
  }

  /**
   * crm-async-dispatch#2（#276 审查 🔴1）：付款中、没有付款编号、转成付款中已超过 {@link #DISPATCH_MAX_AGE}、没人在发的出金，不再自动补发，
   * 转付款状态不明（原因"发送中断超过 24 小时，转人工核对"）。不动次数、不写发送时刻：可能发出去过一次（结果没落库），也可能一次都没发，
   * 由财务按 TopUP 后台核对（状态不明满 24 小时、TG-1 前退回要附核对结果，同已有规则）。条件更新：别人这时抢占着（2 分钟内）的不转。
   * crm-async-dispatch#3：进付款中的时刻认 {@code paying_since_utc}，为空（某条路径进付款中没记）也转——不知道多久了就不自动发（🟡4）；
   * 挂起中的不转，和补发扫描同一口径（🟡3：两边都只在选单时排除，条件更新里不再查挂起表，挂起恰好插在选单和更新之间的这一张照转，往人工核对的方向错）。
   * 返回转了几张。
   */
  int expireUndispatched(LocalDateTime now) {
    int n = 0;
    for (Long id : repo.expiredUndispatchedIds(now.minus(DISPATCH_STALE), now.minus(DISPATCH_MAX_AGE), 200)) {
      // crm-async-dispatch#4（#284 审查 🟡1）：转人工也写状态变更审计（单号、金额建单后不变，事务外读）
      WithdrawalRepo.Row row = repo.byId(id);
      if (row == null) continue;
      Integer got = tx.execute(s -> {
        int c = jdbc.update("UPDATE fund_tx SET status='PAYOUT_UNKNOWN', payout_state='UNKNOWN', payout_mismatch=0,"
          + " unknown_at_utc=COALESCE(unknown_at_utc, ?), reason=?, updated_at=?"
          + " WHERE id=? AND type='WITHDRAW' AND status='PAYING' AND payout_no IS NULL AND restore_check<>'PENDING_CHECK'"
          + " AND (paying_since_utc IS NULL OR paying_since_utc <= ?) AND (dispatch_at_utc IS NULL OR dispatch_at_utc < ?)",
            now, EXPIRED_REASON, now, id, now.minus(DISPATCH_MAX_AGE), now.minus(DISPATCH_STALE));
        if (c > 0) auditStatus(row, PAYING, PAYOUT_UNKNOWN, EXPIRED_REASON);
        return c;
      });
      if (got != null && got > 0) {
        log.warn("出金 {} 付款中超过 23 小时还没拿到付款编号，不再自动补发（同一个 Key 会超出 TopUP 24 小时防重期），转付款状态不明等人工核对", id);
        n++;
      }
    }
    return n;
  }

  static final String EXPIRED_REASON = "发送中断超过 24 小时，转人工核对";

  /**
   * 发 TopUP：merchant_ref 永远是出金单号（Q5 A），Idempotency-Key 是单号-第 n 次；已经拿到付款编号就不再发。
   * 白名单（余额不足 / 每天上限 / 连不上）→ 待付款；超时 / 5xx / 409 查回对不上 → 付款状态不明。
   * 包内可见只为测试直接调（别人抢占着时不发）；生产只从本类调。
   */
  boolean sendPayout(long id) {
    // crm-async-dispatch#1：先抢占（条件更新，V74）。发送线程、补发扫描、重发任务谁先抢到谁发，其余直接返回；发完不管结果都清回 NULL，
    // 发到一半进程挂了的 2 分钟后可以再抢。状态、付款编号的认领还在 resendRound / approved 的加锁事务里，这里只防"同一单两边同时发 HTTP"
    // 抢占时刻要和库里 DATETIME(3) 存的一模一样，清的时候才对得上：ClockConfig.utc 已截到毫秒（时钟本身也按毫秒走，机器检查 arch/ClockMillisTest）
    LocalDateTime claim = ClockConfig.utc(clock);
    // crm-async-dispatch#2（🔴1）：转成付款中超过 23 小时的不抢（同一个 Key 可能已出 TopUP 防重期），由 expireUndispatched 转人工
    Integer got = tx.execute(s -> jdbc.update("UPDATE fund_tx SET dispatch_at_utc=? WHERE id=? AND type='WITHDRAW' AND status='PAYING'"
        + " AND payout_no IS NULL AND paying_since_utc > ? AND (dispatch_at_utc IS NULL OR dispatch_at_utc < ?)",
        claim, id, claim.minus(DISPATCH_MAX_AGE), claim.minus(DISPATCH_STALE)));
    if (got == null || got == 0) return false;
    boolean sent;
    try {
      sent = sendClaimed(id, claim);
    } finally {
      tx.executeWithoutResult(s -> jdbc.update("UPDATE fund_tx SET dispatch_at_utc=NULL WHERE id=? AND dispatch_at_utc=?", id, claim));
    }
    return sent;
  }

  /** 发了 HTTP 返回 true；发前核对没过（单子已不是自己抢着的付款中）返回 false */
  private boolean sendClaimed(long id, LocalDateTime claim) {
    WithdrawalRepo.Row row = repo.byId(id);
    if (row == null || row.payoutNo() != null) return false;
    if (!PAYING.equals(row.status())) return false;
    Runnable hook = beforeRecheckForTest;
    if (hook != null) hook.run();
    // crm-async-dispatch#2（#276 审查 🟡4）：发 HTTP 之前在一个事务里加锁再核对一次——条件更新锁住这一行，同时核对仍是付款中、没有付款编号、
    // 没超 23 小时、抢占仍是自己这一次。抢占之后到这里，别的路径改了状态（退回、恢复转换……）或者自己的抢占过期被别人接手，就不发。
    // 退回那边也认抢占（refund 的条件更新要求没人在发），所以"退回"和"发送"只会成一个
    Integer still = tx.execute(s -> jdbc.update("UPDATE fund_tx SET dispatch_at_utc=? WHERE id=? AND type='WITHDRAW' AND status='PAYING'"
        + " AND payout_no IS NULL AND paying_since_utc > ? AND dispatch_at_utc=?",
        claim, id, ClockConfig.utc(clock).minus(DISPATCH_MAX_AGE), claim));
    if (still == null || still == 0) {
      log.warn("出金 {} 发 TopUP 前再核对：已不是本次抢占的付款中，不发", row.txNo());
      return false;
    }
    // Idempotency-Key 的"第几次" = 库里已记的次数 + 1；次数只在拿到结果后（savePayoutNo / markUnknown / markWaitingPayment / markMismatch）才写，
    // 所以发到一半进程挂了、补发时用的还是同一个 Key（TG-1 前 TopUP 只按 Key 去重，24 小时内同 Key 同请求回第一次的结果）
    int attempt = attempts(row) + 1;
    TopUpPayout.PayoutResponse r;
    try {
      r = topUp.payout(row.chain(), row.address(), row.amount(), String.valueOf(row.customerId()), row.txNo(),
          row.txNo() + "-" + attempt);
    } catch (RuntimeException e) {
      log.warn("出金 {} 发 TopUP 抛异常，记付款状态不明", row.txNo(), e);
      markUnknown(row, attempt, "发送异常：" + e.getMessage());
      return true;
    }
    if (r.ok() && r.withdrawalNo() != null) {
      savePayoutNo(id, r.withdrawalNo(), attempt, r.status());
      return true;
    }
    if (isWaiting(r)) {
      markWaitingPayment(id, attempt, waitingReason(r));
      return true;
    }
    // 409 duplicate_merchant_ref：按出金单号查回 TopUP 原单，金额/地址/链都对上才认；对不上标「查回对不上」。
    if (r.withdrawalNo() != null || r.httpStatus() == 409) {
      TopUpPayout.PayoutResponse q = topUp.queryByMerchantRef(row.txNo());
      if (q.ok() && samePayment(q, row) && q.withdrawalNo() != null) {
        savePayoutNo(id, q.withdrawalNo(), attempt, q.status());
        return true;
      }
      if (q.ok() && !samePayment(q, row)) {
        markMismatch(row, attempt, "409 查回金额/地址/链对不上");
        return true;
      }
      // 查不到 / 查不了：仍按状态不明，等下一轮查询或人工核对
      markUnknown(row, attempt, "409 查回失败：" + (q.errorCode() == null ? "HTTP " + q.httpStatus() : q.errorCode()));
      return true;
    }
    markUnknown(row, attempt, "TopUP HTTP " + r.httpStatus() + (r.errorCode() == null ? "" : " " + r.errorCode()));
    return true;
  }

  private static boolean isWaiting(TopUpPayout.PayoutResponse r) {
    if (r == null) return false;
    if (r.transport() && "TOPUP_UNREACHABLE".equals(r.errorCode())) return true;
    return r.httpStatus() == 422
        && ("insufficient_balance".equals(r.errorCode()) || "daily_limit_exceeded".equals(r.errorCode()));
  }

  private static String waitingReason(TopUpPayout.PayoutResponse r) {
    if (r.transport()) return "TopUP 连不上";
    return "TopUP 明确未受理：" + r.errorCode();
  }

  private void savePayoutNo(long id, String payoutNo, int attempt, String topUpStatus) {
    String state = "reviewing".equals(lower(topUpStatus)) ? "REVIEWING" : "ACCEPTED";
    tx.executeWithoutResult(s -> jdbc.update("UPDATE fund_tx SET payout_no=?, payout_attempt=?, sent_at_utc=?, payout_state=?,"
        + " updated_at=? WHERE id=? AND type='WITHDRAW' AND status IN ('PAYING','WAIT_PAYMENT') AND payout_no IS NULL",
        payoutNo, attempt, ClockConfig.utc(clock), state, ClockConfig.utc(clock), id));
  }

  /** 同 AdjustmentReversalListener 那一句：钉死 idx_recon_diff_customer（crm-lock-index-check#1：表上有两个以上能用的二级索引，不指定时优化器随统计信息换索引，并发的两个事务锁的顺序不同会死锁，同 #223；scripts/check-lock-index.mjs 检查） */
  static final String OPEN_REVERSAL_SQL = "SELECT COUNT(*) FROM recon_diff d FORCE INDEX (idx_recon_diff_customer) WHERE d.customer_id=? AND d.diff_type=? AND d.status<>?"
      + " FOR SHARE OF d";

  /** Q-D4：这个客户还有没扣回完的 TopUP 冲正差异；有就挂 REVERSAL、先不发。 */
  /** 同 {@link #hasUnresolvedReversal}，加锁读（「对账差异」层，调用方已锁客户行；沿 idx_recon_diff_customer 锁这位客户的差异行，同 AdjustmentReversalListener） */
  private boolean hasUnresolvedReversalLocked(long customerId) {
    Long n = jdbc.queryForObject(OPEN_REVERSAL_SQL,
        Long.class, customerId, ReconDiffs.TOPUP_REVERSED, ReconDiffs.DONE);
    return n != null && n > 0;
  }

  private boolean hasUnresolvedReversal(long customerId) {
    Long n = jdbc.queryForObject("SELECT COUNT(*) FROM recon_diff WHERE customer_id=? AND diff_type=? AND status<>?",
        Long.class, customerId, ReconDiffs.TOPUP_REVERSED, ReconDiffs.DONE);
    return n != null && n > 0;
  }

  private void markWaitingPayment(long id, int attempt, String reason) {
    try {
      WithdrawalRepo.Row peek = repo.byId(id);
      if (peek == null) return;
      tx.executeWithoutResult(s -> {
        // #177 方向 B：第一步锁客户行（全局"客户行 → 钱包 → 出金单"；本事务会写站内信 / 业绩 / 差异等带客户外键的行）
        customers.lockForUpdate(peek.customerId());
        // 规则 15 #25（crm-rule15-legacy#1 PR②）：冲正差异、风控限制锁客户行后马上加锁读；出金单改加锁读（以前普通读定了快照、之后补挂起还要锁）
        boolean reversal = hasUnresolvedReversalLocked(peek.customerId());
        boolean canWithdraw = restrictions.canWithdrawLocked(peek.customerId());
        WalletOps.State walletState = repo.lockWallet(peek.customerId(), Wallets.MAIN);
        WithdrawalRepo.Row row = repo.lockForUpdate(id);
        if (row == null) return;
        // Q-D4：付款中被挡回成待付款时，风控 / 冲正 / 欠款还在就补挂，别等下一轮盲目重发。
        // 规则 15 #25：补挂（锁挂起原因行）挪到改状态之前——funds.transition 里普通读资金单，之后不能再加锁；同一事务，提交后的结果不变
        // 存量 #4（crm-gap-insert-legacy#1）：几个原因先全插、再加锁读判重
        List<WithdrawalSuspendRepo.Want> holds = new java.util.ArrayList<>();
        if (!canWithdraw) holds.add(new WithdrawalSuspendRepo.Want(id, RISK));
        if (walletState.debt().signum() > 0) holds.add(new WithdrawalSuspendRepo.Want(id, DEBT));
        if (reversal) holds.add(new WithdrawalSuspendRepo.Want(id, REVERSAL));
        addPayoutReasonsLocked(holds, null, Audit.Actor.system(), false);
        funds.transition(id, FundTxStatus.WAIT_PAYMENT, Audit.Actor.system(), "TopUP 未受理，待恢复后重发");
        jdbc.update("UPDATE fund_tx SET payout_attempt=?, sent_at_utc=?, payout_state='WAIT_PAYMENT', reason=?, updated_at=?"
            + " WHERE id=? AND type='WITHDRAW'", attempt, ClockConfig.utc(clock), trim(reason, 500), ClockConfig.utc(clock), id);
      });
    } catch (RuntimeException e) {
      log.error("出金 {} 记待付款失败", id, e);
    }
  }

  private void markUnknown(WithdrawalRepo.Row row, int attempt, String reason) {
    markPayoutUnknown(row, attempt, "UNKNOWN", 0, reason, "记付款状态不明失败");
  }

  private void markMismatch(WithdrawalRepo.Row row, int attempt, String reason) {
    markPayoutUnknown(row, attempt, "MISMATCH", 1, reason, "记查回对不上失败");
  }

  /**
   * 转付款状态不明（含查回对不上）。crm-async-dispatch#4（#284 审查 🟡1）：这里不经过 {@code transitionLocked}，以前没写状态变更审计；
   * 真变了状态的写一条"资金单状态变更"（系统经办，同 transitionLocked 的格式）；本来就是状态不明的只改付款状态 / 次数，状态没变不写。
   * crm-a-batch#2（#286 审查 🟡2）：先锁住这张出金单读原状态，再按读到的原状态条件更新一次——不靠"三次条件更新之间没人插进来"
   * （那要可重复读；读已提交下三次都可能改不到）。只有付款中 / 待付款 / 已是状态不明的转，别的状态（已退回、已完成……）不动。
   */
  private void markPayoutUnknown(WithdrawalRepo.Row row, int attempt, String payoutState, int mismatch, String reason, String failLog) {
    try {
      tx.executeWithoutResult(s -> {
        WithdrawalRepo.Row cur = repo.lockForUpdate(row.id());
        if (cur != null) markPayoutUnknownLocked(row, cur.status(), attempt, payoutState, mismatch, reason);
      });
    } catch (RuntimeException e) {
      log.error("出金 {} " + failLog, row.id(), e);
    }
  }

  /** 调用方已在本事务锁住这张出金单、知道它此刻的状态 {@code from}：按它条件更新一次，真变了状态的写审计 */
  private void markPayoutUnknownLocked(WithdrawalRepo.Row row, String from, int attempt, String payoutState, int mismatch, String reason) {
    if (!PAYING.equals(from) && !WAIT_PAYMENT.equals(from) && !PAYOUT_UNKNOWN.equals(from)) return;
    LocalDateTime now = ClockConfig.utc(clock);
    String why = trim(reason, 500);
    int n = jdbc.update("UPDATE fund_tx SET payout_attempt=?, sent_at_utc=?, unknown_at_utc=COALESCE(unknown_at_utc, ?),"
        + " status='PAYOUT_UNKNOWN', payout_state=?, payout_mismatch=?, reason=?, updated_at=?"
        + " WHERE id=? AND type='WITHDRAW' AND status=?",
        attempt, now, now, payoutState, mismatch, why, now, row.id(), from);
    if (n > 0 && !PAYOUT_UNKNOWN.equals(from)) auditStatus(row, from, PAYOUT_UNKNOWN, why);
  }

  /** crm-async-dispatch#4（#284 审查 🟡1）：不经过 transitionLocked 的出金状态变化，补一条和它同格式的"资金单状态变更"审计（系统经办；和改状态同一事务） */
  private void auditStatus(WithdrawalRepo.Row row, String from, String to, String reason) {
    Map<String, Object> before = new LinkedHashMap<>();
    before.put("status", from);
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("txNo", row.txNo());
    after.put("type", "WITHDRAW");
    after.put("status", to);
    if (row.amount() != null) after.put("amount", row.amount().toPlainString());
    audit.write(new Audit.Entry(Audit.Actor.system(), AuditQuery.FUNDS, "fund_tx", String.valueOf(row.id()), "资金单状态变更", before, after,
        null, null, reason, false));
  }

  private void markRejectedUnconfirmed(long id, String reason) {
    try {
      tx.executeWithoutResult(s -> jdbc.update("UPDATE fund_tx SET payout_state='REJECTED_UNCONFIRMED', reason=?, updated_at=?"
          + " WHERE id=? AND type='WITHDRAW' AND status IN ('PAYING','PAYOUT_UNKNOWN')",
          trim(reason, 500), ClockConfig.utc(clock), id));
    } catch (RuntimeException e) {
      log.error("出金 {} 记拒绝未确认失败", id, e);
    }
  }

  private void markPayoutState(long id, String state, boolean mismatch, LocalDateTime unknownAt, String reason) {
    jdbc.update("UPDATE fund_tx SET payout_state=?, payout_mismatch=?, unknown_at_utc=COALESCE(unknown_at_utc, ?),"
        + " reason=COALESCE(?, reason), updated_at=? WHERE id=? AND type='WITHDRAW'",
        state, mismatch ? 1 : 0, unknownAt, trim(reason, 500), ClockConfig.utc(clock), id);
  }

  private static boolean samePayment(TopUpPayout.PayoutResponse q, WithdrawalRepo.Row row) {
    if (q.to() == null || q.chain() == null || q.amount() == null) return false;
    String chain = switch (row.chain() == null ? "" : row.chain()) {
      case "TRC20" -> "tron";
      case "ERC20" -> "eth";
      case "BSC" -> "bsc";
      default -> "";
    };
    boolean addressMatch = "tron".equals(chain) ? row.address().equals(q.to()) : row.address().equalsIgnoreCase(q.to());
    return addressMatch && chain.equalsIgnoreCase(q.chain()) && row.amount().compareTo(q.amount()) == 0;
  }

  private static int attempts(WithdrawalRepo.Row row) {
    return row.payoutAttempt() == null ? 0 : row.payoutAttempt();
  }

  private static String lower(String s) {
    return s == null ? "" : s.strip().toLowerCase(Locale.ROOT);
  }

  /** 站内信文字（标题、正文，中英） */
  private record Text(String titleZh, String titleEn, String bodyZh, String bodyEn) {}

  private static Text refundedText(WithdrawalRepo.Row row, String why) {
    return new Text("出金已退回钱包", "Withdrawal refunded",
        "你的出金申请 " + money(row.amount()) + " USDT 已退回钱包。原因：" + why + "。",
        "Your withdrawal of " + money(row.amount()) + " USDT has been refunded to your wallet. Reason: " + why + ".");
  }

  private static Text doneText(WithdrawalRepo.Row row, String txid) {
    return new Text("出金已完成", "Withdrawal completed",
        "你申请的 " + money(row.amount()) + " USDT 已付款完成，收款地址 " + mask(row.address()) + "。交易哈希：" + (txid == null ? "—" : txid),
        "Your withdrawal of " + money(row.amount()) + " USDT has been paid to " + mask(row.address()) + ". Transaction hash: " + (txid == null ? "—" : txid));
  }

  /**
   * 退回钱包的站内信（+ 邮件）：调用方事务里、已锁本客户行（规则 15 #11：站内信用锁住时读到的客户状态）。出错往外抛、让调用方的业务事务整个回滚
   * （资金 1 / 通知 1 第一步：财务退回、恢复核对"终态失败"；第二步：TopUP 回调 / 查询"再查仍是拒绝"）。
   * 站内信 + 发件箱都在调用方事务里写，提交了就一定都在、回滚了就都没有；mail = null 只写站内信。
   */
  void writeRefunded(WithdrawalRepo.Row row, String reason, TemplateKey mail) {
    String why = reason == null ? "TopUP 付款未成功" : reason;
    Text t = refundedText(row, why);
    customers.addNotice(row.customerId(), "E-14", t.titleZh(), t.titleEn(), t.bodyZh(), t.bodyEn());
    if (mail != null) refundedMail(row, why, mail);
  }

  private void refundedMail(WithdrawalRepo.Row row, String why, TemplateKey key) {
    Customers.Customer c = customers.get(row.customerId());
    mailer.send(key, c.email(), MailVars.of().put("amount", money(row.amount())).put("reason", why));
  }

  /** 付款完成的站内信 + 邮件：调用方事务里、已锁本客户行；出错往外抛、业务事务整个回滚（资金 1 / 通知 1：恢复核对"已付"、TopUP 回调 / 查询"已付款"） */
  void writeDone(WithdrawalRepo.Row row, String txid) {
    Text t = doneText(row, txid);
    customers.addNotice(row.customerId(), "E-14", t.titleZh(), t.titleEn(), t.bodyZh(), t.bodyEn());
    doneMail(row);
  }

  private void doneMail(WithdrawalRepo.Row row) {
    Customers.Customer c = customers.get(row.customerId());
    mailer.send(TemplateKey.CUST_WITHDRAW_COMPLETED, c.email(),
        MailVars.of().put("amount", money(row.amount())).put("chain", row.chain()).put("addressMasked", mask(row.address())));
  }

  /** 出金已提交的站内信 + 邮件：建单事务里、已锁本客户行（customer 是锁住时读到的）；出错往外抛，建单整个回滚 */
  private void notifySubmitted(long customerId, BigDecimal amount, Customers.Customer customer, String address, String chain) {
    customers.addNotice(customerId, "E-14", "出金申请已提交", "Withdrawal submitted",
        "你提交了 " + money(amount) + " USDT 的出金申请（收款地址 " + mask(address) + "），等待审核。",
        "Your withdrawal of " + money(amount) + " USDT to " + mask(address) + " was submitted and is waiting for review.");
    mailer.send(TemplateKey.CUST_WITHDRAW_SUBMITTED, customer.email(), MailVars.of().put("amount", money(amount)));
  }

  /** KH-06（看银行和钱包地址，31 §2）：详情有 KH-06 才给完整地址，没有按 LB-11 只留前 6 后 4 */
  static final String ADDRESS_PERM = "KH-06";

  public static String addressFor(AdminContext ctx, String address) {
    if (address == null || ctx.has(ADDRESS_PERM)) return address;
    return listAddress(address);
  }

  /** 35 LB-11：列表里钱包地址一律只显示前 6 后 4（不论权限点）；短得不够打码的整段不给 */
  static String listAddress(String address) {
    if (address == null) return null;
    return address.length() > 10 ? address.substring(0, 6) + "…" + address.substring(address.length() - 4) : "…";
  }

  static String mask(String address) {
    if (address == null || address.length() <= 12) return address == null ? "—" : address;
    return address.substring(0, 6) + "…" + address.substring(address.length() - 4);
  }

  /** 审批驳回的站内信 + 邮件：审批中心驳回事务里、已锁本客户行；出错往外抛、驳回整个回滚（资金 1 / 通知 1 第二步，同审批站内信 NoticeWriteFailsTest） */
  private void notifyRejected(long customerId, BigDecimal amount, String reason) {
    String why = reason == null ? "请联系客服" : reason;
    // #265 审查 🟡5（主会话定）：驳回统一说"已驳回"，和门户出金记录、资金记录同一套
    customers.addNotice(customerId, "E-14", "出金已驳回", "Withdrawal rejected",
        "你的出金申请已驳回：" + why + "。冻结金额已退回钱包。",
        "Your withdrawal was rejected: " + (reason == null ? "please contact support" : reason) + ". The frozen amount has been returned to your wallet.");
    Customers.Customer c = customers.get(customerId);
    mailer.send(TemplateKey.CUST_WITHDRAW_REJECTED, c.email(), MailVars.of()
        .put("amount", money(amount)).put("reason", why, reason == null ? "please contact support" : reason));
  }

  private static String money(BigDecimal v) {
    return v == null ? "—" : v.setScale(2).toPlainString();
  }

  private static String trim(String s, int max) {
    if (s == null) return null;
    return s.length() <= max ? s : s.substring(0, max);
  }

  private static String chain(String chain) {
    String c = chain == null ? "" : chain.strip().toUpperCase(Locale.ROOT);
    if (!List.of("TRC20", "ERC20", "BSC").contains(c)) throw new BizException(400, "CHAIN_INVALID", "只支持 TRC20、ERC20、BSC");
    return c;
  }

  private static void validateAddress(String chain, String address) {
    boolean ok = switch (chain) {
      case "TRC20" -> address.matches("T[1-9A-HJ-NP-Za-km-z]{33}") && tronChecksumOk(address);
      case "ERC20", "BSC" -> address.matches("0x[0-9a-fA-F]{40}");
      default -> false;
    };
    if (!ok) throw new BizException(400, "ADDRESS_INVALID", "收款地址格式不对");
  }

  private static final String BASE58 = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz";

  /**
   * TRC20 地址的校验和（crm-a-batch#3，#144 审查 🟡6）：base58 解出 25 字节 = 0x41 + 20 字节 + 4 字节校验和（前 21 字节两次 SHA-256 的前 4 字节）。
   * 以前只核字符集和长度，抄错一位也能提交，到付款时才被 TopUP 拒。调用前已核过 T 开头、34 位 base58（34 位 base58 最大不到 58^34 < 2^200，解出来不会超过 25 字节）
   */
  static boolean tronChecksumOk(String address) {
    java.math.BigInteger n = java.math.BigInteger.ZERO;
    java.math.BigInteger b58 = java.math.BigInteger.valueOf(58);
    for (int i = 0; i < address.length(); i++) n = n.multiply(b58).add(java.math.BigInteger.valueOf(BASE58.indexOf(address.charAt(i))));
    byte[] raw = n.toByteArray();
    byte[] b = new byte[25];
    int len = Math.min(raw.length, 25);
    System.arraycopy(raw, raw.length - len, b, 25 - len, len);
    if (b[0] != 0x41) return false;
    try {
      java.security.MessageDigest sha = java.security.MessageDigest.getInstance("SHA-256");
      byte[] h = sha.digest(sha.digest(java.util.Arrays.copyOf(b, 21)));
      return java.util.Arrays.equals(java.util.Arrays.copyOf(h, 4), java.util.Arrays.copyOfRange(b, 21, 25));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private View replay(WithdrawalRepo.Row row, String chain, String address, BigDecimal amount) {
    String c = chain(chain);
    String addr = address == null ? "" : address.strip();
    if (!row.chain().equals(c) || !row.address().equals(addr)
        || amount == null || row.amount().compareTo(amount) != 0) {
      throw new BizException(409, FundTxService.REQUEST_ID_USED, "请求编号已用过");
    }
    return view(row);
  }

  /** 当天已提交（服务器日）：已拒绝、已撤回、已退回的不算；被其它状态占住的额度都算，防止并发多笔把日上限打穿。 */
  private BigDecimal submittedToday(long customerId) {
    java.time.Instant start = ServerTime.dayStartUtc(ServerTime.serverDay(clock.instant()));
    java.time.Instant end = ServerTime.dayEndUtc(ServerTime.serverDay(clock.instant()));
    BigDecimal sum = jdbc.queryForObject("SELECT COALESCE(SUM(amount),0) FROM fund_tx WHERE type='WITHDRAW'"
        + " AND customer_id=? AND status NOT IN ('REJECTED','WITHDRAWN','FAILED','FAILED_VOID','REFUNDED')"
        + " AND created_at >= ? AND created_at < ?", BigDecimal.class, customerId,
        LocalDateTime.ofInstant(start, ZoneOffset.UTC), LocalDateTime.ofInstant(end, ZoneOffset.UTC));
    return sum == null ? BigDecimal.ZERO : sum;
  }

  /** 近 N 小时补单入账（只算 makeup=1 资金单写出的 CREDIT，REPAY 不算）；最多只能冻住当前可用余额。 */
  private BigDecimal makeupHeld(long customerId, BigDecimal available, int holdHours) {
    if (available.signum() <= 0) return BigDecimal.ZERO;
    BigDecimal sum = makeupCreditSum(customerId, holdHours);
    if (sum == null || sum.signum() <= 0) return BigDecimal.ZERO;
    return sum.min(available);
  }

  private BigDecimal makeupCreditSum(long customerId, int holdHours) {
    BigDecimal sum = jdbc.queryForObject("SELECT COALESCE(SUM(l.delta),0) FROM wallet_ledger l"
        + " JOIN fund_tx f ON f.id=l.fund_tx_id JOIN wallet w ON w.id=l.wallet_id"
        + " WHERE w.customer_id=? AND w.kind='MAIN' AND l.kind='CREDIT' AND f.makeup=1 AND l.at_utc > ?",
        BigDecimal.class, customerId, ClockConfig.utc(clock).minusHours(holdHours));
    return sum == null ? BigDecimal.ZERO : sum;
  }

  /** 当前这笔受限额全部解锁的时刻：最晚一笔补单入账 + 限制时长（保守口径，到点后不会再有余额被冻住）。 */
  private LocalDateTime makeupUnlockAt(long customerId, int holdHours) {
    LocalDateTime latest = jdbc.queryForObject("SELECT MAX(l.at_utc) FROM wallet_ledger l"
        + " JOIN fund_tx f ON f.id=l.fund_tx_id JOIN wallet w ON w.id=l.wallet_id"
        + " WHERE w.customer_id=? AND w.kind='MAIN' AND l.kind='CREDIT' AND f.makeup=1 AND l.at_utc > ?",
        LocalDateTime.class, customerId, ClockConfig.utc(clock).minusHours(holdHours));
    return (latest == null ? ClockConfig.utc(clock) : latest).plusHours(holdHours);
  }

  private String payload(Customers.Customer customer, String chain, String address, BigDecimal amount) {    Map<String, Object> m = new LinkedHashMap<>();
    m.put("customerNo", customer.no());
    m.put("customerName", customer.name());
    m.put("chain", chain);
    m.put("address", address);
    m.put("amount", amount.setScale(2).toPlainString());
    // R-05-06 / S-Q23 五项只提示、不拦流程：首次、大额 ≥ 5,000、入金后 24 小时内、新地址、地址被别的客户用过。
    m.put("riskFlags", riskFlags(customer.id(), chain, address, amount));
    return JSON.writeValueAsString(m);
  }

  private List<String> riskFlags(long customerId, String chain, String address, BigDecimal amount) {
    List<String> flags = new ArrayList<>();
    Long done = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE type='WITHDRAW' AND customer_id=? AND status='DONE'",
        Long.class, customerId);
    if (done == null || done == 0) flags.add("FIRST_WITHDRAWAL");
    if (amount.compareTo(new BigDecimal("5000.00")) >= 0) flags.add("LARGE");
    Long recent = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE type='DEPOSIT' AND customer_id=?"
        + " AND status IN ('RECEIVED','DONE') AND created_at >= ?", Long.class, customerId,
        ClockConfig.utc(clock).minusHours(24));
    if (recent != null && recent > 0) flags.add("RECENT_DEPOSIT");
    Long same = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE type='WITHDRAW' AND customer_id=? AND to_address=?",
        Long.class, customerId, address);
    if (same == null || same == 0) flags.add("NEW_ADDRESS");
    Long other = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE type='WITHDRAW' AND customer_id<>? AND to_address=?",
        Long.class, customerId, address);
    if (other != null && other > 0) flags.add("ADDRESS_USED_BY_OTHER");
    return flags;
  }

  private static View view(WithdrawalRepo.Row r) {
    return new View(r.id(), r.txNo(), r.customerId(), r.status(), r.amount(), r.chain(), r.address(), r.payoutNo(), r.txHash());
  }

  /** 给后台列表用的一行（不带内部审批 id 给门户；后台可以看单号） */
  public Map<String, Object> adminRow(WithdrawalRepo.Row r) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("id", r.id());
    m.put("txNo", r.txNo());
    m.put("customerId", r.customerId());
    m.put("status", r.status());
    m.put("amount", r.amount());
    m.put("chain", r.chain());
    m.put("address", r.address());
    m.put("payoutNo", r.payoutNo());
    m.put("txHash", r.txHash());
    m.put("createdAt", r.createdAt());
    m.put("sentAt", r.sentAt());
    m.put("payoutState", r.payoutState());
    m.put("payoutMismatch", r.payoutMismatch());
    m.put("unknownAt", r.unknownAt());
    m.put("reason", app.crm.common.text.WalletMask.mask(r.reason())); // LB-11（crm-scope-fix#2）
    m.put("manualCheckResult", r.manualCheckResult());
    m.put("refundedAt", r.refundedAt());
    m.put("refundedBy", r.refundedBy());
    return m;
  }

  @Override
  public boolean heldForRestore(String payoutNo) {
    WithdrawalRepo.Row row = repo.byPayoutNo(payoutNo);
    return row != null && (PENDING_FIN_CONFIRM.equals(row.status()) || heldOpen(row));
  }

  /** 出金在恢复数据期间还没到终态的状态（转换会把后三种改成待财务确认；待审批的通过后也只到待财务确认） */
  static final java.util.Set<String> RESTORE_OPEN = java.util.Set.of("PENDING", "WAIT_PAYMENT", "PAYING", "PAYOUT_UNKNOWN");

  /** 恢复数据待确认、这张出金单还没到终态：付款结果只记不推进（B7-2 #150 🟡②） */
  private boolean heldOpen(WithdrawalRepo.Row row) {
    return RESTORE_OPEN.contains(row.status()) && restore.pending();
  }

  @Override
  public Target byPayoutNo(String payoutNo) {
    WithdrawalRepo.Row row = repo.byPayoutNo(payoutNo);
    return row == null ? null : new Target(row.id(), row.customerId(), row.chain(), row.address());
  }

  @Override
  public boolean apply(String payoutNo, String topUpStatus, String txid, String reason) {
    return applyPayoutByPayoutNo(payoutNo, topUpStatus, txid, reason);
  }

  /** 后台资金管理·出金列表（分页、数据范围按客户当前销售；路径写死）。 */
  public Paging.Page<Map<String, Object>> adminList(AdminContext ctx, Integer size, String after, String status, String chain) {
    return adminList(ctx, size, after, status, chain, null, null, null);
  }

  /** B6-9 LB-2：按申请时间 {@code f.created_at} 筛（span / from / to 都空不筛） */
  public Paging.Page<Map<String, Object>> adminList(AdminContext ctx, Integer size, String after, String status, String chain, String span, String from,
      String to) {
    app.crm.common.web.DayRange range = app.crm.common.web.DayRange.ofOptional(span, from, to, clock);
    Paging p = Paging.of(size, after);
    DataScope.Clause scope = ctx.scope("c.sales_id");
    StringBuilder where = new StringBuilder(scope.sql());
    List<Object> args = new ArrayList<>(scope.args());
    if (status != null && !status.isBlank()) {
      where.append(" AND f.status=?"); args.add(status.strip().toUpperCase(Locale.ROOT));
    }
    if (chain != null && !chain.isBlank()) {
      where.append(" AND f.to_chain=?"); args.add(chain.strip().toUpperCase(Locale.ROOT));
    }
    if (range != null) {
      where.append(range.sql("f.created_at"));
      args.addAll(range.args());
    }
    Long total = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx f JOIN customer c ON c.id=f.customer_id"
        + " WHERE f.type='WITHDRAW' AND " + where, Long.class, args.toArray());
    List<Object> pageArgs = new ArrayList<>(args);
    String keyset = p.keyset(CURSOR, false, pageArgs);
    pageArgs.add(p.fetch());
    List<Map<String, Object>> items = jdbc.query("SELECT f.*, c.customer_no, c.name AS customer_name,"
        + " (SELECT COUNT(*) FROM payout_suspend s WHERE s.fund_tx_id=f.id AND s.removed_at_utc IS NULL) AS payout_suspends,"
        + " (SELECT COUNT(*) FROM approval_suspend s JOIN approval a ON a.id=s.approval_id WHERE a.type='WITHDRAW'"
        + "  AND a.ref_id=CAST(f.id AS CHAR) AND s.removed_at_utc IS NULL AND s.code IS NOT NULL) AS approval_suspends"
        + " FROM fund_tx f"
        + " JOIN customer c ON c.id=f.customer_id WHERE f.type='WITHDRAW' AND " + where + keyset
        + " ORDER BY f.created_at DESC, f.id DESC LIMIT ?", (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong("id"));
          m.put("txNo", rs.getString("tx_no"));
          m.put("customerId", rs.getLong("customer_id"));
          m.put("customerNo", rs.getString("customer_no"));
          m.put("customerName", rs.getString("customer_name"));
          m.put("status", rs.getString("status"));
          m.put("amount", rs.getBigDecimal("amount"));
          m.put("chain", rs.getString("to_chain"));
          m.put("address", listAddress(rs.getString("to_address"))); // LB-11：列表一律前 6 后 4，不论有没有 KH-06
          m.put("payoutNo", rs.getString("payout_no"));
          m.put("payoutState", rs.getString("payout_state"));
          m.put("txHash", rs.getString("paid_raw"));
          m.put("requestId", rs.getString("request_id"));
          m.put("createdAt", rs.getObject("created_at", LocalDateTime.class));
          m.put("sentAt", rs.getObject("sent_at_utc", LocalDateTime.class));
          long ps = rs.getLong("payout_suspends");
          long as = rs.getLong("approval_suspends");
          m.put("suspended", ps + as > 0);
          m.put("suspendReasons", ps + as > 0 ? "SUSPENDED" : null);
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

  /** 后台出金详情：出金单 + 审批单 + 风险标记 riskFlags（提交时按这笔单算好、存在审批 payload 里）。 */
  public Map<String, Object> adminDetail(long id, AdminContext ctx) {
    return adminDetail(id, ctx, "GET /api/admin/funds/withdrawals/{id}");
  }

  /** 同上；{@code api} 写进"越权访问"审计（范围外的单和不存在一样 404，但存在的记一条，和客户、划转、差异同一口径，AC-31-02） */
  public Map<String, Object> adminDetail(long id, AdminContext ctx, String api) {
    DataScope.Clause check = ctx.scope("c.sales_id");
    Long visible = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx f JOIN customer c ON c.id=f.customer_id"
        + " WHERE " + check.sql() + " AND f.id=? AND f.type='WITHDRAW'", Long.class, appendArgs(check.args(), id));
    if (visible == null || visible == 0) {
      Long exists = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE id=? AND type='WITHDRAW'", Long.class, id);
      if (exists != null && exists > 0) {
        audit.writeAlone(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "账号与权限", "fund_tx", String.valueOf(id), "越权访问",
            null, null, Map.of("api", api, "why", "不在数据范围"), ctx.ip(), null, false));
      }
      throw new BizException(404, "WITHDRAWAL_NOT_FOUND", "出金单不存在");
    }
    WithdrawalRepo.Row row = repo.byId(id);
    if (row == null) throw new BizException(404, "WITHDRAWAL_NOT_FOUND", "出金单不存在");
    Map<String, Object> out = adminRow(row);
    out.put("address", addressFor(ctx, row.address()));
    // crm-batch-b#2（#332 审查 🟡1）：谁退回的，只给名字（资金类只给经办人名字）；员工号 refundedBy 仍在 adminRow 里
    if (row.refundedBy() != null) out.put("refundedByName", staffDir.name(row.refundedBy()));
    List<Map<String, Object>> approvals = jdbc.queryForList("SELECT id, approval_no, status, summary, payload_json, deadline_at_utc"
        + " FROM approval WHERE type='WITHDRAW' AND ref_id=? ORDER BY id DESC LIMIT 1", String.valueOf(id));
    if (!approvals.isEmpty()) {
      Map<String, Object> a = new LinkedHashMap<>(approvals.get(0));
      a.put("summary", app.crm.common.text.WalletMask.mask((String) a.get("summary"))); // LB-11（crm-scope-fix#2）
      out.put("approval", a);
      try {
        String payload = (String) a.get("payload_json");
        if (payload != null) out.put("riskFlags", JSON.readTree(payload).path("riskFlags"));
      } catch (RuntimeException ignore) {
        out.put("riskFlags", List.of());
      }
      // 审批 payload 里也有收款地址：没有 KH-06 的不回原文（风险标记已经单独给了）
      if (!ctx.has(ADDRESS_PERM)) a.remove("payload_json");
    }
    out.put("customer", customers.get(row.customerId()));
    // crm-regression-fix-a#1：删掉写死的 riskHints（五个固定词、和这笔单无关）；真实的风险标记是上面的 riskFlags（提交时算好存在审批 payload 里）
    out.put("suspendReasons", activeReasons(id));
    RefundInfo refund = refundInfo(row, paidDiffBlock(row.customerId(), row.txNo()));
    out.put("refundable", refund.ok());
    out.put("refundBlockedReason", refund.reason());
    // crm-batch-b#1（遗留 资金 B3）：原因另给一个码 + 参数，英文界面按码翻译（refundBlockedReason 的中文留给旧页面和审计）
    out.put("refundBlockedCode", refund.code() == null ? null : refund.code().name());
    out.put("refundBlockedDiff", refund.diff());
    out.put("needManualCheck", refund.manualCheck());
    out.put("tg1Online", topUp.tg1Online());
    return out;
  }

  /** 财务退回钱包：F1 单人确认；TG-1 未上线且已满 24 小时时必须带 TopUP 后台核对结果。 */
  public Map<String, Object> refund(long id, String reason, String manualCheckResult, AdminContext ctx) {
    adminDetail(id, ctx, "POST /api/admin/funds/withdrawals/{id}/refund"); // 数据范围校验：看不到的单按不存在
    restore.requireOpen("退回钱包"); // B7-2：恢复数据待确认，在途出金由核对页处理（B7-3），这里不退
    WithdrawalRepo.Row row = repo.byId(id);
    if (row == null) throw new BizException(404, "WITHDRAWAL_NOT_FOUND", "出金单不存在");
    RefundInfo info = refundInfo(row, paidDiffBlock(row.customerId(), row.txNo()));
    if (!info.ok()) throw info.blocked();
    String why = reason == null ? "" : reason.strip();
    if (why.isEmpty()) throw new BizException(400, "REFUND_REASON_REQUIRED", "请填写退回原因");
    String manual = manualCheckResult == null ? "" : manualCheckResult.strip();
    if (info.manualCheck() && manual.isEmpty()) {
      throw new BizException(400, "MANUAL_CHECK_REQUIRED", "请先填写 TopUP 后台核对结果");
    }
    tx.executeWithoutResult(s -> {
      // #177 方向 B：第一步锁客户行（全局"客户行 → 钱包 → 出金单"；本事务会写站内信 / 业绩 / 差异等带客户外键的行）
      customers.lockForUpdate(row.customerId());
      // 规则 15 #15（crm-rule15-legacy#1 PR②）："TopUP 已付款、差异没处理完"在锁客户行后马上加锁读（「对账差异」层），
      // 以前锁完出金单后普通读，快照定在那里、之后 unfreeze 还要锁钱包和挂起。客户号、单号建单后不变，用事务外读到的
      Long paid = paidDiffBlockLocked(row.customerId(), row.txNo());
      repo.lockWallet(row.customerId(), Wallets.MAIN);
      WithdrawalRepo.Row locked = repo.lockForUpdate(id);
      if (locked == null) throw new BizException(404, "WITHDRAWAL_NOT_FOUND", "出金单不存在");
      RefundInfo again = refundInfo(locked, paid);
      if (!again.ok()) throw again.blocked();
      wallet.unfreeze(locked.customerId(), Wallets.MAIN, locked.amount(), locked.id());
      LocalDateTime at = ClockConfig.utc(clock);
      // crm-async-dispatch#2（#276 审查 🟡4）：发送线程 / 补发扫描正抢占着（2 分钟内）的不退：它在发 HTTP 前加锁核对时会看到我们，
      // 我们这里也认它——两边都在这一行上条件更新，退回和发送只成一个。改到 0 行整个退回回滚（解冻一起撤）
      int changed = jdbc.update("UPDATE fund_tx SET status='REFUNDED', refunded_at_utc=?, refunded_by=?, manual_check_result=?,"
              + " reason=?, updated_at=? WHERE id=? AND type='WITHDRAW' AND status IN ('PAYING','PAYOUT_UNKNOWN')"
              + " AND (dispatch_at_utc IS NULL OR dispatch_at_utc < ?)",
          at, ctx.staffId(), manual.isEmpty() ? null : manual, trim(why, 500), at, id, at.minus(DISPATCH_STALE));
      if (changed == 0) throw new BizException(409, "WITHDRAW_SENDING", "这笔出金正在发给 TopUP，稍后刷新再看");
      Map<String, Object> before = new LinkedHashMap<>();
      before.put("status", locked.status());
      before.put("payoutState", locked.payoutState());
      Map<String, Object> after = new LinkedHashMap<>();
      after.put("status", "REFUNDED");
      after.put("amount", locked.amount().setScale(2).toPlainString());
      after.put("manualCheckResult", manual.isEmpty() ? null : manual);
      audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), AuditQuery.FUNDS, "fund_tx",
          String.valueOf(id), "出金退回钱包", before, after, null, ctx.ip(), why, true));
      // B6-10（E-46）：要附人工核对结果的退回（TG-1 没上线）才算"TG-1 前退回"；和退回同一事务
      if (again.manualCheck()) largeAlerts.refunded(locked.txNo(), locked.amount(), ctx.staffId(), ctx.name());
      // crm-a-batch#1#12：财务手工退回也给客户发邮件（以前只有站内信）；资金记录不另加一行（Amos 定）
      // 资金 1 / 通知 1 第一步：和退回同一事务（客户行第一步已锁，规则 15 #11），写失败整个退回回滚
      writeRefunded(locked, why, TemplateKey.CUST_WITHDRAW_REFUNDED);
    });
    return adminDetail(id, ctx);
  }

  /** paid：{@link #paidDiffBlock}（事务外）或 {@link #paidDiffBlockLocked}（退回事务里）的结果 */
  private RefundInfo refundInfo(WithdrawalRepo.Row r, Long paid) {
    if (r.payoutMismatch()) return RefundInfo.no(RefundBlockCode.MISMATCH, MISMATCH_BLOCK);
    if (REFUNDED.equals(r.status())) return RefundInfo.no(RefundBlockCode.REFUNDED, "已经退回钱包");
    if (DONE.equals(r.status())) return RefundInfo.no(RefundBlockCode.DONE, "已完成，不能退回");
    // B6-5（R-13-07、AC-05-54）：对账发现 TopUP 已付款、差异还没处理完 → 不能退回。退回事务里在锁住出金单之后再调一次（锁后再查）
    if (paid != null) return new RefundInfo(false, paidText(paid), false, RefundBlockCode.PAID_DIFF, paid);
    if ("REJECTED".equals(r.payoutState()) || "FAILED".equals(r.payoutState()) || "CLOSED".equals(r.payoutState())) {
      return new RefundInfo(true, null, false, null, null);
    }
    if ("REJECTED_UNCONFIRMED".equals(r.payoutState())) {
      return RefundInfo.no(RefundBlockCode.REJECTED_UNCONFIRMED, "TopUP 回调拒绝但查询仍在处理，不能退回");
    }
    if (WAIT_PAYMENT.equals(r.status())) return RefundInfo.no(RefundBlockCode.WAIT_PAYMENT, "待付款，TopUP 恢复后自动重发");
    if (!PAYOUT_UNKNOWN.equals(r.status())) return RefundInfo.no(RefundBlockCode.BAD_STATUS, "当前状态不能退回");
    if (r.unknownAt() == null) return RefundInfo.no(RefundBlockCode.UNKNOWN_AT_MISSING, "进入状态不明的时间缺失");
    if (Duration.between(r.unknownAt(), ClockConfig.utc(clock)).getSeconds() < 24 * 3600) {
      return RefundInfo.no(RefundBlockCode.UNDER_24H, "付款状态不明未满 24 小时");
    }
    return new RefundInfo(true, null, !topUp.tg1Online(), null, null);
  }

  /**
   * 不能退回的原因（crm-batch-b#1，遗留 资金 B3）：code 给前端按码翻译（英文界面不再显示后端中文），reason 是同一句中文（审计、旧页面）；
   * diff 只在"TopUP 已付款、差异没处理完"时是对账差异号。
   */
  private record RefundInfo(boolean ok, String reason, boolean manualCheck, RefundBlockCode code, Long diff) {
    static RefundInfo no(RefundBlockCode code, String reason) { return new RefundInfo(false, reason, false, code, null); }
    BizException blocked() { return refundBlocked(code, reason, diff); }
  }

  /** 不能退回的 409：extra.reason = 原因码（前端取 err.WITHDRAW_REFUND_BLOCKED_<码>），extra.diff = 对账差异号（没有就不带） */
  static BizException refundBlocked(RefundBlockCode code, String reason, Long diff) {
    Map<String, Object> extra = new java.util.HashMap<>();
    extra.put("reason", code.name());
    if (diff != null) extra.put("diff", diff);
    return new BizException(409, "WITHDRAW_REFUND_BLOCKED", reason, extra);
  }

  /**
   * 出金"不能退回"的原因码（409 {@code WITHDRAW_REFUND_BLOCKED} 的 {@code extra.reason}，前端取 {@code err.WITHDRAW_REFUND_BLOCKED_<码>}、
   * {@code funds.refundBlocked.<码>}）。#340 审查 crm-review#65 🟡1：以前是 {@code RB_} 字符串常量，拼个字符串传进去检查就看不见；
   * 改成枚举后 {@link #refundBlocked}、{@code RefundInfo}、{@link RefundBlock} 只收枚举（{@code RefundBlockedKeysTest} 核参数类型）
   */
  public enum RefundBlockCode { MISMATCH, REFUNDED, DONE, PAID_DIFF, REJECTED_UNCONFIRMED, WAIT_PAYMENT, BAD_STATUS, UNKNOWN_AT_MISSING, UNDER_24H }

  private static final String MISMATCH_BLOCK = "查回金额/地址/链对不上，不能退回";

  private static String paidText(long diff) { return "TopUP 已付款（对账差异 " + diff + "）"; }

  /** 同 {@link #paidDiffBlock}，加锁读（调用方已锁客户行；「对账差异」层，要在钱包之前）。返回没处理完的对账差异号，没有就 null */
  Long paidDiffBlockLocked(long customerId, String txNo) {
    return reconDiffs.openDiffLocked(customerId, ReconDiffs.PAYOUT_STATUS_MISMATCH, txNo);
  }

  private Long paidDiffBlock(long customerId, String txNo) {
    return reconDiffs.openDiff(customerId, ReconDiffs.PAYOUT_STATUS_MISMATCH, txNo);
  }

  /**
   * B7-3（#157 审查 🔴2）：恢复核对"终态失败"退回钱包前，和 {@link #refund} 同样的两道拦截——查回金额 / 地址 / 链对不上、
   * 对账发现 TopUP 已付款且差异没处理完（AC-05-54）。调用方锁住出金单后再调一次（{@link #refundBlock}）。
   * 给恢复核对页用（#327 审查 crm-review#57 🟡4）：拦下时回原因码（{@link RefundBlockCode}，前端按
   * {@code funds.refundBlocked.<码>} 翻译，英文界面不再显示后端中文）、中文原话、对账差异号；放行返回 null
   */
  RefundBlock topUpRefundBlockInfo(boolean payoutMismatch, long customerId, String txNo) {
    if (payoutMismatch) return new RefundBlock(RefundBlockCode.MISMATCH, MISMATCH_BLOCK, null);
    Long paid = paidDiffBlock(customerId, txNo);
    return paid == null ? null : new RefundBlock(RefundBlockCode.PAID_DIFF, paidText(paid), paid);
  }

  /** 不能退回：原因码、中文原话、对账差异号（只有 PAID_DIFF 有） */
  record RefundBlock(RefundBlockCode code, String reason, Long diff) {}

  /** {@link #topUpRefundBlockInfo} 的加锁版拼法（规则 15 #12）：paid 是 {@link #paidDiffBlockLocked} 在锁钱包之前查好的 */
  static String refundBlock(boolean payoutMismatch, Long paid) {
    if (payoutMismatch) return MISMATCH_BLOCK;
    return paid == null ? null : paidText(paid);
  }

  /** {@link #refundBlock} 拦下时的 409（带原因码，同 {@link #refund}）；放行返回 null */
  static BizException refundBlockError(boolean payoutMismatch, Long paid) {
    if (payoutMismatch) return refundBlocked(RefundBlockCode.MISMATCH, MISMATCH_BLOCK, null);
    return paid == null ? null : refundBlocked(RefundBlockCode.PAID_DIFF, paidText(paid), paid);
  }

  // ---------------------------------------------------------------- 第 6 批 B6-5 出金付款对账

  /** 出金单差异的唯一键：出金单建单那天（日对账、回调、查询见到同一单都算出同一天，只更新） */
  private static java.time.LocalDate diffDay(WithdrawalRepo.Row row) {
    return ServerTime.serverDay(row.createdAt().toInstant(ZoneOffset.UTC));
  }

  /** 已退回钱包后 TopUP 又付了：记 {@link ReconDiffs#PAYOUT_PAID_AFTER_REFUND}（调用方已锁住出金单；单子和钱包都不动）。新记的返回 true */
  boolean recordPaidAfterRefund(WithdrawalRepo.Row row, String txid, java.math.BigDecimal paid, String source) {
    return reconDiffs.record(new ReconDiffs.NewDiff(diffDay(row), ReconDiffs.PARTY_TOPUP, ReconDiffs.PAYOUT_PAID_AFTER_REFUND, row.txNo(), row.customerId(),
        row.id(), row.amount(), paid, paid == null ? null : paid.toPlainString(),
        "crm：已退回钱包；" + source + (txid == null || txid.isBlank() ? "" : "（交易 " + txid.strip() + "）") + "。改判已完成后从主钱包扣回"));
  }

  /**
   * 日对账一张出金单（{@link WithdrawalPayoutReconService}）：TopUP 查询（事务外）说已付款时进来。事务第一句锁住这张出金单（和退回钱包同一把锁），
   * 按锁住的状态判：付款状态不明 / 失败 → {@link ReconDiffs#PAYOUT_STATUS_MISMATCH}；已退回 → {@link ReconDiffs#PAYOUT_PAID_AFTER_REFUND}；
   * 别的（已完成、付款中……）不记。返回记下的差异类型（没记为 null）和是不是新记的。
   */
  ReconOutcome reconcilePaid(long id, TopUpPayout.PayoutResponse q) {
    WithdrawalRepo.Row peek = repo.byId(id);
    if (peek == null) return new ReconOutcome(null, false, null);
    return tx.execute(x -> {
      // #177 方向 B：第一步锁客户行（全局"客户行 → 钱包 → 出金单"；本事务会写站内信 / 业绩 / 差异等带客户外键的行）
      customers.lockForUpdate(peek.customerId());
      WithdrawalRepo.Row row = repo.lockForUpdate(id);
      if (row == null) return new ReconOutcome(null, false, null);
      String txid = q.txid();
      if (REFUNDED.equals(row.status())) {
        return new ReconOutcome(ReconDiffs.PAYOUT_PAID_AFTER_REFUND, recordPaidAfterRefund(row, txid, q.amount(), "TopUP 对账：已付款"), row);
      }
      if (PAYOUT_UNKNOWN.equals(row.status()) || "FAILED".equals(row.status())) {
        String crm = PAYOUT_UNKNOWN.equals(row.status()) ? "付款状态不明" + (row.payoutState() == null ? "" : "（" + row.payoutState() + "）") : "失败";
        boolean fresh = reconDiffs.record(new ReconDiffs.NewDiff(diffDay(row), ReconDiffs.PARTY_TOPUP, ReconDiffs.PAYOUT_STATUS_MISMATCH, row.txNo(),
            row.customerId(), row.id(), row.amount(), q.amount(), q.amount() == null ? null : q.amount().toPlainString(),
            "crm：" + crm + "；TopUP：已付款（付款编号 " + q.withdrawalNo() + (txid == null || txid.isBlank() ? "" : "，交易 " + txid.strip()) + "）"));
        return new ReconOutcome(ReconDiffs.PAYOUT_STATUS_MISMATCH, fresh, row);
      }
      return new ReconOutcome(null, false, row);
    });
  }

  record ReconOutcome(String diffType, boolean fresh, WithdrawalRepo.Row row) {}

  private static Object[] appendArgs(List<Object> args, Object last) {
    Object[] out = new Object[args.size() + 1];
    for (int i = 0; i < args.size(); i++) out[i] = args.get(i);
    out[args.size()] = last;
    return out;
  }

  public WithdrawalRepo repo() {
    return repo;
  }

  public LocalDateTime nowUtc() {
    return ClockConfig.utc(clock);
  }
}
