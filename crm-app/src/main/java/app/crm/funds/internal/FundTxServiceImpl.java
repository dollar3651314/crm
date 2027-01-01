package app.crm.funds.internal;

import app.crm.common.money.Amounts;
import app.crm.common.audit.Audit;
import app.crm.common.audit.AuditQuery;
import app.crm.common.docno.DocNoAllocator;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxStatus;
import app.crm.funds.api.FundTxType;
import app.crm.funds.api.NewFundTx;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * B3-2 资金单：建单、按类型的迁移表、request_id 防重复、每次状态变化同一事务写审计（技术方案 5.1、5.2）。
 *
 * <p>撞唯一键的处理按 5.2：<b>先回滚，再开新事务查</b>。建单本身放在 REQUIRES_NEW 的 {@link TransactionTemplate} 里，
 * 被外层事务调用时撞键只回滚建单这一层、外层不会被标成只能回滚；catch 里再用新的 REQUIRES_NEW 事务查第一次那张，
 * 避免可重复读下看不到对方刚提交的行。
 */
@Service
public class FundTxServiceImpl implements FundTxService {
  /** 每个类型一张允许的迁移表；不在表里 = 直接抛错。入金只有"已到账"，不能迁移。 */
  private static final Map<FundTxType, Map<FundTxStatus, Set<FundTxStatus>>> ALLOWED = Map.of(
      FundTxType.DEPOSIT, Map.of(),
      // 第 5 批 B5-3：佣金入账（日结）建单即完成，和入金一样不能迁移；只在日结的事务里经 createInTx 建（建单 + WalletOps.credit 同一事务）
      FundTxType.COMMISSION_IN, Map.of(),
      // 第 6 批 B6-3：MT5 后台改余额（认领对账差异时记一张，R-13-05）：只记录、不动钱包，建单即完成、不能迁移；只在认领的事务里经 createInTx 建
      FundTxType.MT5_BALANCE, Map.of(),
      // 第 5 批 B5-4：提佣。待审核 → 通过（佣金钱包 settleFrozen + 主钱包 credit 同一事务）/ 驳回 / IB 撤回；挂起在 B5-8
      FundTxType.COMMISSION_WITHDRAW, Map.of(
          FundTxStatus.PENDING, EnumSet.of(FundTxStatus.DONE, FundTxStatus.REJECTED, FundTxStatus.WITHDRAWN, FundTxStatus.APPROVED_WAITING),
          // 第 7 批 B7-4：恢复确认后执行
          FundTxStatus.APPROVED_WAITING, EnumSet.of(FundTxStatus.DONE)),
      FundTxType.WALLET_TO_MT5, transfer(),
      FundTxType.TRANSFER_CHILD, transfer(),
      FundTxType.MT5_TO_WALLET, Map.of(
          FundTxStatus.PENDING, EnumSet.of(FundTxStatus.PROCESSING, FundTxStatus.FAILED, FundTxStatus.MANUAL), // MANUAL：第 7 批 B7-4
          FundTxStatus.PROCESSING, EnumSet.of(FundTxStatus.DONE, FundTxStatus.FAILED, FundTxStatus.UNKNOWN),
          FundTxStatus.UNKNOWN, EnumSet.of(FundTxStatus.DONE, FundTxStatus.MANUAL),
          FundTxStatus.MANUAL, EnumSet.of(FundTxStatus.DONE, FundTxStatus.FAILED)),
      FundTxType.TRANSFER_PARENT, Map.of(
          FundTxStatus.PROCESSING, EnumSet.of(FundTxStatus.DONE, FundTxStatus.PARTIAL,
              FundTxStatus.PARTIAL_DEBT_REPAID, FundTxStatus.FAILED)),
      // 第 4 批 B4-3：调账。待审批 → 通过动钱 / 驳回 / 发起人撤回；钱只经 WalletOps。
      // 第 7 批 B7-2：恢复数据期间审批通过 → 已通过·等执行（不动钱，确认后 B7-4 执行）
      FundTxType.ADJUSTMENT, Map.of(
          FundTxStatus.PENDING, EnumSet.of(FundTxStatus.DONE, FundTxStatus.REJECTED, FundTxStatus.WITHDRAWN, FundTxStatus.APPROVED_WAITING),
          // 第 7 批 B7-4：恢复确认后执行 → 完成，或普通减钱可用不足 → 执行失败·可用不足（R-43-07）
          FundTxStatus.APPROVED_WAITING, EnumSet.of(FundTxStatus.DONE, FundTxStatus.EXEC_FAILED)),
      // 第 4 批 B4-1：出金。PENDING 待审批 → PAYING 已发付款；付款结果只从 PAYING / PAYOUT_UNKNOWN 走到 DONE 或失败。
      // 付款状态不明可以回到 PAYING（查询确认仍在处理），失败只能人工处理（B4-5 才接自动退款）。
      FundTxType.WITHDRAW, Map.of(
          // 第 7 批 B7-2：恢复数据期间审批通过 → 待财务确认（不发）；恢复后启动时的转换走条件更新（FundsRestoreConversion），不经这里
          FundTxStatus.PENDING, EnumSet.of(FundTxStatus.PAYING, FundTxStatus.REJECTED, FundTxStatus.WITHDRAWN, FundTxStatus.FAILED,
              FundTxStatus.PENDING_FIN_CONFIRM),
          FundTxStatus.PAYING, EnumSet.of(FundTxStatus.PAYING, FundTxStatus.DONE, FundTxStatus.PAYOUT_UNKNOWN, FundTxStatus.WAIT_PAYMENT,
              FundTxStatus.FAILED, FundTxStatus.REFUNDED),
          FundTxStatus.WAIT_PAYMENT, EnumSet.of(FundTxStatus.WAIT_PAYMENT, FundTxStatus.PAYING, FundTxStatus.PAYOUT_UNKNOWN,
              FundTxStatus.REFUNDED, FundTxStatus.WITHDRAWN),
          FundTxStatus.PAYOUT_UNKNOWN, EnumSet.of(FundTxStatus.PAYOUT_UNKNOWN, FundTxStatus.DONE, FundTxStatus.PAYING,
              FundTxStatus.FAILED, FundTxStatus.REFUNDED),
          // 第 7 批 B7-3：恢复核对页的三种结论——已付 → 已完成、终态失败 / 审核拒绝 → 退回钱包、查不到 → 标再发（回待付款，确认后 B7-4 发）
          FundTxStatus.PENDING_FIN_CONFIRM, EnumSet.of(FundTxStatus.DONE, FundTxStatus.REFUNDED, FundTxStatus.WAIT_PAYMENT)));

  private static Map<FundTxStatus, Set<FundTxStatus>> transfer() {
    return Map.of(
        // 第 7 批 B7-4：恢复确认后待发的单查 MT5 失败 3 轮 / 同号不同额 → 待人工（不发，进财务待办）
        FundTxStatus.PENDING, EnumSet.of(FundTxStatus.PROCESSING, FundTxStatus.FAILED,
            FundTxStatus.FAILED_VOID, FundTxStatus.MANUAL),
        FundTxStatus.PROCESSING, EnumSet.of(FundTxStatus.DONE, FundTxStatus.FAILED,
            FundTxStatus.FAILED_VOID, FundTxStatus.UNKNOWN),
        FundTxStatus.UNKNOWN, EnumSet.of(FundTxStatus.DONE, FundTxStatus.MANUAL),
        FundTxStatus.MANUAL, EnumSet.of(FundTxStatus.DONE, FundTxStatus.FAILED),
        FundTxStatus.FAILED_VOID, EnumSet.of(FundTxStatus.DONE));
  }

  /** 一条 fund_tx 的全部列；加锁读也用它，保证锁到的那一行就是后面用的那一行。 */
  public static final String COLS = "id, tx_no, type, status, customer_id, login, to_login, leg, amount, wallet_kind, request_id,"
      + " submitter_kind, submitter_id, provider, provider_event_id, mt5_deal, paid_raw, paid_amount, provider_fee,"
      + " parent_tx_id, source, payout_no, payout_attempt, to_chain, to_address, sent_at_utc, unknown_at_utc, server_day, reversed,"
      + " reason, created_at, updated_at, adj_direction, adj_source, recon_diff_id, actual_amount, debt_amount, initiated_by, reviewed_by";

  private final JdbcTemplate jdbc;
  private final DocNoAllocator docNo;
  private final Audit audit;
  private final java.time.Clock clock;
  private final TransactionTemplate txNew;

  public FundTxServiceImpl(JdbcTemplate jdbc, DocNoAllocator docNo, Audit audit, java.time.Clock clock,
      PlatformTransactionManager txm) {
    this.jdbc = jdbc;
    this.docNo = docNo;
    this.audit = audit;
    this.clock = clock;
    // 建单单独一个事务：被外层事务调用时撞唯一键只回滚这一层，外层不会被标成只能回滚（5.2）
    this.txNew = new TransactionTemplate(txm);
    this.txNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  @Override
  public FundTx create(NewFundTx cmd) {
    validate(cmd, false);
    // 单号在事务外取：业务回滚也不回收号（技术方案 3.6，号可以有空洞、不能重复）。
    String no = docNo.next(cmd.type().docNoType(), ServerTime.serverDay(clock.instant()));
    try {
      return txNew.execute(s -> insert(cmd, no));
    } catch (DuplicateKeyException e) {
      return duplicate(cmd, e);
    }
  }

  @Override
  public FundTx createInTx(NewFundTx cmd) {
    validate(cmd, true);
    String no = cmd.txNo() == null ? docNo.next(cmd.type().docNoType(), ServerTime.serverDay(clock.instant())) : cmd.txNo();
    return insert(cmd, no);
  }

  /** 撞键后在新事务里查第一次那张；内容一致原样返回，不一致报"请求编号已用过"。 */
  private FundTx duplicate(NewFundTx cmd, DuplicateKeyException original) {
    FundTx first = null;
    if (cmd.requestId() != null) {
      first = txNew.execute(s -> byRequest(cmd.submitterKind(), cmd.submitterId(), cmd.requestId()));
    }
    if (first == null && cmd.provider() != null && cmd.providerEventId() != null) {
      first = txNew.execute(s -> byProviderEvent(cmd.provider(), cmd.providerEventId()));
    }
    if (first == null) throw original;
    if (!sameContent(first, cmd)) {
      throw new BizException(409, REQUEST_ID_USED, "请求编号已用过");
    }
    return first;
  }

  private FundTx insert(NewFundTx c, String no) {
    // 存库是 DATETIME(3)：先截到毫秒，下面按插入的值拼出来的那一份和库里一致
    LocalDateTime now = ClockConfig.utc(clock).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
    java.time.LocalDate day = ServerTime.serverDay(clock.instant());
    FundTxStatus status = switch (c.type()) {
      case DEPOSIT -> FundTxStatus.RECEIVED;
      case COMMISSION_IN, MT5_BALANCE -> FundTxStatus.DONE;
      case WITHDRAW, WALLET_TO_MT5, MT5_TO_WALLET, TRANSFER_CHILD, ADJUSTMENT, COMMISSION_WITHDRAW -> FundTxStatus.PENDING;
      default -> FundTxStatus.PROCESSING;
    };
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, login, to_login, leg, amount, wallet_kind, request_id,"
            + " submitter_kind, submitter_id, provider, provider_event_id, mt5_deal, paid_raw, paid_amount, provider_fee,"
            + " parent_tx_id, source, payout_no, payout_attempt, to_chain, to_address, server_day, reason, created_at, updated_at, makeup)"
            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
        no, c.type().name(), status.name(), c.customerId(), c.login(), c.toLogin(), c.leg(), c.amount(), c.walletKind(), c.requestId(),
        c.submitterKind(), c.submitterId(), c.provider(), c.providerEventId(), c.mt5Deal(), c.paidRaw(), c.paidAmount(),
        c.providerFee(), c.parentTxId(), c.source(), c.payoutNo(), c.payoutAttempt(), c.toChain(), c.toAddress(),
        day, c.reason(), now, now, c.makeup() ? 1 : 0);
    long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    auditCreate(id, c.actor(), c.reason(), status, no, c.type(), c.amount());
    // 规则 15 #3（crm-rule15-legacy#1 PR②）：不再普通读回本事务刚插的这一行（普通读定了快照，调用方之后还要锁钱包 / 划转单 / 挂起），
    // 按插入的值拼出来；没插的列是建表默认值（null / false）。金额列 DECIMAL(18,2)：validate 已限两位小数，统一成两位和库里读回的一样
    return new FundTx(id, no, c.type(), status, c.customerId(), c.login(), c.toLogin(), c.leg(), scale2(c.amount()), c.walletKind(), c.requestId(),
        c.submitterKind(), c.submitterId(), c.provider(), c.providerEventId(), c.mt5Deal(), c.paidRaw(), scale2(c.paidAmount()), scale2(c.providerFee()),
        c.parentTxId(), c.source(), c.payoutNo(), c.payoutAttempt(), c.toChain(), c.toAddress(), null, null, day, false, c.reason(), now, now,
        null, null, null, null, null, null, null);
  }

  private static java.math.BigDecimal scale2(java.math.BigDecimal v) {
    return v == null ? null : v.setScale(2, java.math.RoundingMode.HALF_UP);
  }

  @Override
  @Transactional
  public FundTx transition(long id, FundTxStatus to, Audit.Actor actor, String reason) {
    FundTx before = byId(id);
    transitionLocked(before, to, actor, reason);
    return byId(id);
  }

  @Override
  @Transactional
  public void transitionLocked(FundTx before, FundTxStatus to, Audit.Actor actor, String reason) {
    transitionLocked(before, to, actor, reason, true);
  }

  @Override
  @Transactional
  public void transitionLockedKeepReason(FundTx before, FundTxStatus to, Audit.Actor actor, String reason) {
    transitionLocked(before, to, actor, reason, false);
  }

  private void transitionLocked(FundTx before, FundTxStatus to, Audit.Actor actor, String reason, boolean writeReason) {
    if (before == null) throw new BizException(404, FUND_TX_NOT_FOUND, "资金单不存在");
    Set<FundTxStatus> allowed = ALLOWED.getOrDefault(before.type(), Map.of()).get(before.status());
    if (to == null || allowed == null || !allowed.contains(to)) {
      throw new BizException(409, TRANSITION_INVALID,
          "资金单不能从 " + before.status() + " 变成 " + (to == null ? "空" : to));
    }
    // 条件更新代替行锁：只有状态还是加锁行里的那个才改，两个并发迁移只有一个成功。
    LocalDateTime now = ClockConfig.utc(clock);
    // crm-async-dispatch#3（#276 复审 🟡4）：从别的状态进付款中时记下时刻（V75 paying_since_utc），出金补发只认它算"付款中多久了"，不认谁都会改的 updated_at；
    // 付款中 → 付款中（查询仍在处理）不重记
    LocalDateTime payingSince = to == FundTxStatus.PAYING && before.status() != FundTxStatus.PAYING ? now : null;
    int n = jdbc.update("UPDATE fund_tx SET status=?, reason=COALESCE(?, reason), paying_since_utc=COALESCE(?, paying_since_utc), updated_at=? WHERE id=? AND status=?",
        to.name(), writeReason ? reason : null, payingSince, now, before.id(), before.status().name());
    if (n == 0) throw new BizException(409, STATE_CHANGED, "资金单状态已变化，请刷新");
    auditTransition(before.id(), actor, reason, before.status(), to, before.txNo(), before.type(), before.amount());
  }

  @Override
  public void rejudgeWithdrawalDone(long id, Audit.Actor actor, String reason) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalTransactionStateException("出金改判必须在调用方事务里调用（先锁出金单）");
    }
    if (reason == null || reason.isBlank()) throw new BizException(400, "REASON_REQUIRED", "请填写改判原因");
    // 原因只进审计，不覆盖单子上的退回原因
    int n = jdbc.update("UPDATE fund_tx SET status=?, updated_at=? WHERE id=? AND type=? AND status=?",
        FundTxStatus.DONE.name(), ClockConfig.utc(clock), id, FundTxType.WITHDRAW.name(), FundTxStatus.REFUNDED.name());
    if (n == 0) throw new BizException(409, STATE_CHANGED, "出金单不是已退回钱包，不能改判");
    FundTx after = byId(id);
    auditTransition(id, actor, reason, FundTxStatus.REFUNDED, FundTxStatus.DONE, after.txNo(), after.type(), after.amount());
  }

  @Override
  public void rejudgeTransferDone(long id, Audit.Actor actor, String reason) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalTransactionStateException("划转改判必须在调用方事务里调用（先锁资金单）");
    }
    if (reason == null || reason.isBlank()) throw new BizException(400, "REASON_REQUIRED", "请填写改判原因");
    int n = jdbc.update("UPDATE fund_tx SET status=?, updated_at=? WHERE id=? AND type IN (?, ?) AND status=?",
        FundTxStatus.DONE.name(), ClockConfig.utc(clock), id, FundTxType.WALLET_TO_MT5.name(), FundTxType.MT5_TO_WALLET.name(), FundTxStatus.FAILED.name());
    if (n == 0) throw new BizException(409, STATE_CHANGED, "划转单不是已失败，不能改判");
    FundTx after = byId(id);
    auditTransition(id, actor, reason, FundTxStatus.FAILED, FundTxStatus.DONE, after.txNo(), after.type(), after.amount());
  }

  @Override
  public void rejudgeChildDone(long id, Audit.Actor actor, String reason) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalTransactionStateException("互转子单改判必须在调用方事务里调用（先锁子单）");
    }
    if (reason == null || reason.isBlank()) throw new BizException(400, "REASON_REQUIRED", "请填写改判原因");
    int n = jdbc.update("UPDATE fund_tx SET status=?, updated_at=? WHERE id=? AND type=? AND leg=2 AND status=? AND unfrozen_at_utc IS NULL",
        FundTxStatus.DONE.name(), ClockConfig.utc(clock), id, FundTxType.TRANSFER_CHILD.name(), FundTxStatus.FAILED.name());
    if (n == 0) throw new BizException(409, STATE_CHANGED, "互转子单不是第 2 段已失败、还冻着，不能改判");
    FundTx after = byId(id);
    auditTransition(id, actor, reason, FundTxStatus.FAILED, FundTxStatus.DONE, after.txNo(), after.type(), after.amount());
  }

  @Override
  public boolean markReversed(long id, Audit.Actor actor, String reason) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalTransactionStateException("入金单标已冲正必须在调用方事务里调用");
    }
    // rule15-fix #3：先加锁读这张入金单再改（以前先改再普通读回，那句普通读定下的快照排在之后锁钱包、审批单、挂起原因之前）。
    // 登记在 LockOrder.SITES「资金单」（客户行 → 资金单 → 钱包）
    FundTx after = lockDepositForReversal(id);
    if (after == null) throw new BizException(404, FUND_TX_NOT_FOUND, "资金单不存在");
    if (after.type() != FundTxType.DEPOSIT) throw new BizException(409, TRANSITION_INVALID, "只有入金单能标已冲正");
    int n = jdbc.update("UPDATE fund_tx SET reversed = 1, updated_at = ? WHERE id = ? AND type = ? AND reversed = 0",
        ClockConfig.utc(clock), id, FundTxType.DEPOSIT.name());
    if (n == 0) return false;
    Map<String, Object> before = new LinkedHashMap<>();
    before.put("reversed", false);
    Map<String, Object> now = after(after.status(), after.txNo(), after.type(), after.amount());
    now.put("reversed", true);
    audit.write(new Audit.Entry(actor == null ? Audit.Actor.system() : actor, AuditQuery.FUNDS, "fund_tx",
        String.valueOf(id), "入金冲正", before, now, null, null, reason, false));
    return true;
  }

  private void auditCreate(long id, Audit.Actor actor, String reason, FundTxStatus status, String txNo, FundTxType type,
      BigDecimal amount) {
    Map<String, Object> after = after(status, txNo, type, amount);
    audit.write(new Audit.Entry(actor == null ? Audit.Actor.system() : actor, AuditQuery.FUNDS, "fund_tx",
        String.valueOf(id), "创建资金单", null, after, null, null, reason, false));
  }

  private void auditTransition(long id, Audit.Actor actor, String reason, FundTxStatus from, FundTxStatus to, String txNo,
      FundTxType type, BigDecimal amount) {
    Map<String, Object> before = new LinkedHashMap<>();
    before.put("status", from.name());
    Map<String, Object> after = after(to, txNo, type, amount);
    audit.write(new Audit.Entry(actor == null ? Audit.Actor.system() : actor, AuditQuery.FUNDS, "fund_tx",
        String.valueOf(id), "资金单状态变更", before, after, null, null, reason, false));
  }

  private static Map<String, Object> after(FundTxStatus status, String txNo, FundTxType type, BigDecimal amount) {
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("txNo", txNo);
    after.put("type", type.name());
    after.put("status", status.name());
    if (amount != null) after.put("amount", amount.toPlainString());
    return after;
  }

  /** 冲正前锁入金单（{@link #markReversed} 专用；LockOrder.SITES「资金单」）。调用方已锁客户行 */
  private FundTx lockDepositForReversal(long id) {
    List<FundTx> rows = jdbc.query("SELECT " + COLS + " FROM fund_tx f WHERE f.id=? FOR UPDATE OF f", FundTxServiceImpl::mapRow, id);
    return rows.isEmpty() ? null : rows.get(0);
  }

  @Override
  public FundTx byId(long id) {
    List<FundTx> rows = jdbc.query("SELECT " + COLS + " FROM fund_tx WHERE id=?", FundTxServiceImpl::mapRow, id);
    return rows.isEmpty() ? null : rows.get(0);
  }

  @Override
  public FundTx byRequest(String submitterKind, long submitterId, String requestId) {
    if (submitterKind == null || requestId == null) return null;
    List<FundTx> rows = jdbc.query("SELECT " + COLS + " FROM fund_tx WHERE submitter_kind=? AND submitter_id=? AND request_id=?",
        FundTxServiceImpl::mapRow, submitterKind, submitterId, requestId);
    return rows.isEmpty() ? null : rows.get(0);
  }

  @Override
  public FundTx byProviderEvent(String provider, String eventId) {
    if (provider == null || eventId == null) return null;
    List<FundTx> rows = jdbc.query("SELECT " + COLS + " FROM fund_tx WHERE provider=? AND provider_event_id=?",
        FundTxServiceImpl::mapRow, provider, eventId);
    return rows.isEmpty() ? null : rows.get(0);
  }

  public static FundTx mapRow(ResultSet rs, int rowNum) throws SQLException {
    java.sql.Date day = rs.getDate("server_day");
    return new FundTx(
        rs.getLong("id"),
        rs.getString("tx_no"),
        FundTxType.valueOf(rs.getString("type")),
        FundTxStatus.valueOf(rs.getString("status")),
        rs.getObject("customer_id", Long.class),
        rs.getObject("login", Long.class),
        rs.getObject("to_login", Long.class),
        rs.getObject("leg", Integer.class),
        rs.getBigDecimal("amount"),
        rs.getString("wallet_kind"),
        rs.getString("request_id"),
        rs.getString("submitter_kind"),
        rs.getObject("submitter_id", Long.class),
        rs.getString("provider"),
        rs.getString("provider_event_id"),
        rs.getString("mt5_deal"),
        rs.getString("paid_raw"),
        rs.getBigDecimal("paid_amount"),
        rs.getBigDecimal("provider_fee"),
        rs.getObject("parent_tx_id", Long.class),
        rs.getString("source"),
        rs.getString("payout_no"),
        rs.getObject("payout_attempt", Integer.class),
        rs.getString("to_chain"),
        rs.getString("to_address"),
        rs.getObject("sent_at_utc", LocalDateTime.class),
        rs.getObject("unknown_at_utc", LocalDateTime.class),
        day == null ? null : day.toLocalDate(),
        rs.getBoolean("reversed"),
        rs.getString("reason"),
        rs.getObject("created_at", LocalDateTime.class),
        rs.getObject("updated_at", LocalDateTime.class),
        rs.getString("adj_direction"),
        rs.getString("adj_source"),
        rs.getObject("recon_diff_id", Long.class),
        rs.getBigDecimal("actual_amount"),
        rs.getBigDecimal("debt_amount"),
        rs.getObject("initiated_by", Long.class),
        rs.getObject("reviewed_by", Long.class));
  }

  private static void validate(NewFundTx c, boolean inTx) {
    if (!c.type().implemented() && !(inTx && (c.type() == FundTxType.WITHDRAW || c.type() == FundTxType.ADJUSTMENT || c.type() == FundTxType.COMMISSION_IN
        || c.type() == FundTxType.MT5_BALANCE
        || c.type() == FundTxType.COMMISSION_WITHDRAW))) {
      throw new BizException(400, TYPE_NOT_SUPPORTED, "本批未实现这种资金单：" + c.type());
    }
    if (c.customerId() == null) throw new BizException(400, "CUSTOMER_REQUIRED", "资金单必须有客户");
    if (c.amount() == null || c.amount().signum() <= 0 || c.amount().scale() > 2) {
      throw new BizException(400, AMOUNT_INVALID, "金额必须大于 0、最多两位小数");
    }
    Amounts.requireNotTooLarge(c.amount());
    if (c.walletKind() != null && !"MAIN".equals(c.walletKind()) && !"COMMISSION".equals(c.walletKind())) {
      throw new BizException(400, "WALLET_KIND_INVALID", "钱包类型只能是 MAIN / COMMISSION");
    }
    if ((c.requestId() == null) != (c.submitterId() == null)) {
      throw new BizException(400, REQUEST_INVALID, "请求编号和提交人必须一起给");
    }
    if (c.requestId() != null) {
      if (!"CUSTOMER".equals(c.submitterKind()) && !"STAFF".equals(c.submitterKind())) {
        throw new BizException(400, REQUEST_INVALID, "提交人类型只能是 CUSTOMER / STAFF");
      }
      if (c.requestId().isBlank() || c.requestId().length() > 64) {
        throw new BizException(400, REQUEST_INVALID, "请求编号不能为空、最多 64 个字符");
      }
    }
    if (c.login() != null && c.login() <= 0) throw new BizException(400, "LOGIN_INVALID", "账号必须是正整数");
  }

  private static boolean sameContent(FundTx first, NewFundTx c) {
    return first.type() == c.type()
        && Objects.equals(first.customerId(), c.customerId())
        && Objects.equals(first.login(), c.login())
        && Objects.equals(first.toLogin(), c.toLogin())
        && Objects.equals(first.leg(), c.leg())
        && cmp(first.amount(), c.amount())
        && Objects.equals(first.walletKind(), c.walletKind())
        && Objects.equals(first.toChain(), c.toChain())
        && Objects.equals(first.toAddress(), c.toAddress())
        && Objects.equals(first.parentTxId(), c.parentTxId());
  }

  private static boolean cmp(BigDecimal a, BigDecimal b) {
    return a == null ? b == null : b != null && a.compareTo(b) == 0;
  }
}
