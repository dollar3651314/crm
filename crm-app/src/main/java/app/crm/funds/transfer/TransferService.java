package app.crm.funds.transfer;

import app.crm.common.money.Amounts;
import app.crm.common.param.SysParams;
import app.crm.restore.api.RestoreGate;
import app.crm.admin.api.AdminContext;
import app.crm.common.audit.Audit;
import app.crm.common.audit.AuditQuery;
import app.crm.common.docno.DocNo;
import app.crm.common.docno.DocNoAllocator;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.common.web.DataScope;
import app.crm.common.web.Paging;
import app.crm.customer.api.Customers;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxStatus;
import app.crm.funds.api.FundTxType;
import app.crm.funds.api.NewFundTx;
import app.crm.funds.api.WalletOps;
import app.crm.funds.internal.FundTxServiceImpl;
import app.crm.mtsync.api.GatewayResult;
import app.crm.mtsync.api.MtGatewayClient;
import app.crm.mtsync.api.MtSync;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * B3-5 钱包 ↔ MT5 划转（技术方案 5.4 第 1、2 点、5.6、4.2）。
 *
 * <p>钱只经 {@link WalletOps}：钱包 → MT5 提交时同一事务建 PENDING 单 + 冻结；MT5 完成再 settleFrozen，明确拒绝再
 * unfreeze、单号作废。MT5 → 钱包建单不动钱包，完成才 credit（先还欠款）。
 *
 * <p>发送前用 {@code fund_tx} 行锁把 PENDING 原子认领成 PROCESSING（只发一次）；网关返回 DONE / REFUSED / UNKNOWN
 * 三态分别结算、解冻作废、标状态不明。状态不明只按单号查、不重发；满 30 分钟转 MANUAL（定时任务）。
 */
@Service
public class TransferService {
  /** 后台划转列表的游标列（fund_tx.created_at 是 DATETIME(3)）。 */
  public static final Paging.CursorCols CURSOR = new Paging.CursorCols("fund_tx", "f", "created_at", "id");
  private static final String TYPE_IN = "('WALLET_TO_MT5','MT5_TO_WALLET','TRANSFER_PARENT','TRANSFER_CHILD')";
  private static final String W2M_M2W = "('WALLET_TO_MT5','MT5_TO_WALLET')";
  private static final String COLS = "f.id, f.tx_no, f.type, f.status, f.customer_id, f.login, f.to_login, f.leg, f.amount, f.wallet_kind,"
      + " f.request_id, f.submitter_kind, f.submitter_id, f.provider, f.provider_event_id, f.mt5_deal, f.paid_raw,"
      + " f.paid_amount, f.provider_fee, f.parent_tx_id, f.source, f.payout_no, f.payout_attempt, f.to_chain, f.to_address,"
      + " f.sent_at_utc, f.unknown_at_utc, f.server_day, f.reversed, f.reason, f.created_at, f.updated_at";

  private final JdbcTemplate jdbc;
  private final FundTxService funds;
  private final WalletOps wallets;
  private final MtSync mt;
  private final MtGatewayClient gateway;
  private final Customers customers;
  private final DocNoAllocator docNo;
  private final Audit audit;
  private final Clock clock;
  private final TransactionTemplate tx;
  /** 第 7 批 B7-2：恢复数据待确认时不发 MT5、不收新划转（R-43-01） */
  private final RestoreGate restore;
  private final SysParams params;
  private final app.crm.risk.api.Restrictions restrictions;

  /** 划转开关（R-06-03；第 7 批 Q5 A）：sys_param 里 '0' = 关，没有这一行按开；只在提交时查 */
  public static final String KEY_ENABLED = "TRANSFER_ENABLED";

  /** B6-10（说明书 32 的 E-43）：找到单号但金额不一致 → 提醒邮箱"资金单状态不明"那一类，高级立即发 */
  private final app.crm.alert.api.AlertRecipients alertRecipients;
  private final app.crm.notify.api.TemplateMailer mailer;

  private final app.crm.mtsync.api.MtAlerts alerts;

  public TransferService(JdbcTemplate jdbc, FundTxService funds, WalletOps wallets, MtSync mt, MtGatewayClient gateway,
      Customers customers, DocNoAllocator docNo, Audit audit, Clock clock, PlatformTransactionManager txm,
      app.crm.alert.api.AlertRecipients alertRecipients, app.crm.notify.api.TemplateMailer mailer, RestoreGate restore, SysParams params,
      @org.springframework.context.annotation.Lazy app.crm.risk.api.Restrictions restrictions, app.crm.mtsync.api.MtAlerts alerts) {
    this.restrictions = restrictions;
    this.alerts = alerts;
    this.alertRecipients = alertRecipients;
    this.mailer = mailer;
    this.restore = restore;
    this.params = params;
    this.jdbc = jdbc;
    this.funds = funds;
    this.wallets = wallets;
    this.mt = mt;
    this.gateway = gateway;
    this.customers = customers;
    this.docNo = docNo;
    this.audit = audit;
    this.clock = clock;
    this.tx = new TransactionTemplate(txm);
  }

  /** MT5 实时资金和最多可转（技术方案 5.6：min(余额, 可用保证金) − 在途）。 */
  public record MaxView(BigDecimal balance, BigDecimal marginFree, BigDecimal inFlight, BigDecimal max) {}

  /** 门户最多可转：账号必须属于本人，查询失败直接 502，不拿旧快照顶替。 */
  public MaxView max(long customerId, long login) {
    requireOwned(customerId, login);
    MtGatewayClient.LiveAccount a = gateway.liveAccount(login);
    BigDecimal inFlight = inFlight(customerId, login);
    BigDecimal max = a.balance().min(a.marginFree()).subtract(inFlight).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
    return new MaxView(a.balance().setScale(2, RoundingMode.HALF_UP), a.marginFree().setScale(2, RoundingMode.HALF_UP),
        inFlight.setScale(2, RoundingMode.HALF_UP), max);
  }

  /**
   * 划转、互转提交前的两道开关（B7-2）：恢复数据待确认 → 409 RESTORE_PENDING；划转开关关 → 409 TRANSFER_DISABLED（R-06-03）。
   * 放在提交的第一句：被拦下的不建单、不冻结、不调网关。
   * 第 7 批 B7-5（R-43-08）：客户有"恢复后差异"限制 → 409 RESTORE_DIFF（限制出金、划转、互转；孤儿差异全部处理完由系统撤）。
   */
  void requireSubmitOpen(long customerId) {
    restore.requireOpen("划转");
    if ("0".equals(params.get(KEY_ENABLED).orElse("1"))) {
      throw new BizException(409, "TRANSFER_DISABLED", "划转暂停，请稍后再试");
    }
    if (restrictions.active(customerId, app.crm.risk.api.Restrictions.RESTORE_DIFF)) {
      throw new BizException(409, "RESTORE_DIFF", "账户有恢复数据后的差异待处理，暂时不能划转，请联系客服");
    }
  }

  /** 钱包 → MT5：一个事务建单 + freeze；网关断开不建单。 */
  public FundTx walletToMt5(long customerId, long login, BigDecimal amount, String requestId) {
    requireSubmitOpen(customerId);
    requireOwned(customerId, login);
    requireAmount(amount);
    requireRequest(requestId);
    requireConnected();
    String txNo = docNo.next(DocNo.Type.W2M, ServerTime.serverDay(clock.instant()));
    NewFundTx cmd = NewFundTx.of(FundTxType.WALLET_TO_MT5).customer(customerId).login(login).amount(amount)
        .walletKind("MAIN").request("CUSTOMER", customerId, requestId).actor(Audit.Actor.system()).txNo(txNo);
    return createAndDispatch(cmd, true, customerId, requestId);
  }

  /** MT5 → 钱包：先算最多可转，建单不动钱包；完成才 credit（先还欠款）。 */
  public FundTx mt5ToWallet(long customerId, long login, BigDecimal amount, String requestId) {
    requireSubmitOpen(customerId);
    requireOwned(customerId, login);
    requireAmount(amount);
    requireRequest(requestId);
    requireConnected();
    // 同一个请求编号重试时先返回原单：原单还占着在途额度，重新算 max 会把重试误判成超上限。
    FundTx existing = funds.byRequest("CUSTOMER", customerId, requestId);
    if (existing != null) {
      if (existing.type() != FundTxType.MT5_TO_WALLET || !Objects.equals(existing.login(), login)
          || existing.amount() == null || existing.amount().compareTo(amount) != 0) {
        throw new BizException(409, FundTxService.REQUEST_ID_USED, "请求编号已用过");
      }
      return dispatch(existing.id());
    }
    NewFundTx cmd = NewFundTx.of(FundTxType.MT5_TO_WALLET).customer(customerId).login(login).amount(amount)
        .walletKind("MAIN").request("CUSTOMER", customerId, requestId).actor(Audit.Actor.system())
        .txNo(docNo.next(DocNo.Type.M2W, ServerTime.serverDay(clock.instant())));
    MaxView m = max(customerId, login);
    if (amount.compareTo(m.max()) > 0) {
      throw new BizException(409, "MAX_EXCEEDED", "超过最多可转 " + m.max().toPlainString());
    }
    // 建单本身不动钱包；如果建单撞请求编号，create 的 catch 会返回第一次那张，不能再发一次。
    FundTx created;
    try {
      created = tx.execute(s -> funds.createInTx(cmd));
    } catch (DuplicateKeyException e) {
      return duplicate(cmd, e);
    }
    return dispatch(created.id());
  }

  private FundTx createAndDispatch(NewFundTx cmd, boolean freeze, long customerId, String requestId) {
    FundTx created;
    try {
      created = tx.execute(s -> {
        customers.lockForUpdate(customerId); // #177 方向 B：客户行 → 资金单 → 钱包
        FundTx f = funds.createInTx(cmd);
        wallets.freeze(customerId, "MAIN", cmd.amount(), f.id());
        return f;
      });
    } catch (DuplicateKeyException e) {
      return duplicate(cmd, e);
    }
    return dispatch(created.id());
  }

  /** 请求编号重复：内容一致就返回第一次那张；内容不一致 409。绝不再冻结一次。 */
  private FundTx duplicate(NewFundTx cmd, DuplicateKeyException original) {
    FundTx first = funds.byRequest("CUSTOMER", cmd.customerId(), cmd.requestId());
    if (first == null) throw original;
    if (first.type() != cmd.type() || !Objects.equals(first.login(), cmd.login())
        || first.amount() == null || first.amount().compareTo(cmd.amount()) != 0) {
      throw new BizException(409, FundTxService.REQUEST_ID_USED, "请求编号已用过");
    }
    return dispatch(first.id());
  }

  /** 原子认领：只有 PENDING 能改成 PROCESSING；已经发过的单不再调网关。 */
  boolean claim(long id) {
    return claim(id, false);
  }

  /**
   * 认领；{@code afterRestore} 为真时（B7-4 恢复确认后）锁后还要求这张单仍标着待核对，并在<b>同一事务</b>里清掉标记（#159 审查 🟡1）：
   * 清标记和改处理中、记发出时刻一起提交，之后崩了也是"处理中、有发出时刻"，由现有的超时转状态不明 → 按单号查 MT5 接住，不会停在没人管的待发。
   */
  private boolean claim(long id, boolean afterRestore) {
    // B7-2：恢复数据待确认，不认领、不发（单子留在待发，划转和互转两腿都只从这里发）
    if (restore.pending()) return false;
    boolean[] claimed = {false};
    tx.executeWithoutResult(s -> {
      List<Map<String, Object>> rows = jdbc.queryForList("SELECT status, restore_check FROM fund_tx f WHERE f.id=? FOR UPDATE OF f", id);
      if (rows.isEmpty()) throw new BizException(404, FundTxService.FUND_TX_NOT_FOUND, "资金单不存在");
      if (!FundTxStatus.PENDING.name().equals(rows.get(0).get("status"))) return;
      if (afterRestore && !"PENDING_CHECK".equals(rows.get(0).get("restore_check"))) return;
      funds.transition(id, FundTxStatus.PROCESSING, Audit.Actor.system(), afterRestore ? "恢复确认后发送到 MT5" : "发送到 MT5");
      LocalDateTime now = ClockConfig.utc(clock);
      if (afterRestore) {
        jdbc.update("UPDATE fund_tx SET sent_at_utc=?, restore_check='NONE', restore_query_fails=0, updated_at=? WHERE id=?", now, now, id);
      } else {
        jdbc.update("UPDATE fund_tx SET sent_at_utc=?, updated_at=? WHERE id=?", now, now, id);
      }
      claimed[0] = true;
    });
    return claimed[0];
  }

  /** 发送（调用前已经提交了冻结 / 建单）；网络调用不在事务里。 */
  FundTx dispatch(long id) {
    if (!claim(id)) return funds.byId(id);
    return send(id);
  }

  /** 已认领（处理中）的单发 MT5 并结算结果 */
  private FundTx send(long id) {
    FundTx f = funds.byId(id);
    GatewayResult r;
    try {
      BigDecimal signed = f.type() == FundTxType.WALLET_TO_MT5 ? f.amount() : f.amount().negate();
      r = gateway.tradeBalance(f.login(), signed, DocNo.mt5Comment(f.txNo()), f.type() == FundTxType.MT5_TO_WALLET);
    } catch (RuntimeException e) {
      r = new GatewayResult("UNKNOWN", "CLIENT_EXCEPTION", null, false, false);
    }
    return apply(id, r, MtGatewayClient.ticketOf(r));
  }

  /** 结算一次网关结果；先锁 fund_tx 行，再动钱包（锁顺序：客户行 → 资金单 → 钱包）。 */
  FundTx apply(long id, GatewayResult result, String dealTicket) {
    Long cid = customerOf(id);
    return tx.execute(s -> {
      // #177 方向 B：第一步锁客户行（结果通知写站内信；钱包先还欠款也写站内信）。客户号建单后不变，事务外读
      if (cid != null) customers.lockForUpdate(cid);
      FundTx f = lock(id);
      if (f == null) throw new BizException(404, FundTxService.FUND_TX_NOT_FOUND, "资金单不存在");
      // 规则 15 #3（crm-rule15-legacy#1 PR②）两段式：先把三条分支要加的锁、要写的都做完（改状态用锁住的这一份 transitionLocked），
      // 再读回资金单、发站内信。锁顺序检查把各分支按源码先后都算走到：以前"完成"分支读回 / 发通知排在"拒绝"分支解冻（锁钱包）之前
      WalletOps.State[] state = {null};
      boolean changed;
      if (result.done()) changed = done(f, dealTicket, state);
      else if (result.refused()) changed = refused(f, result.retcode());
      else changed = unknown(f);
      if (!changed) return f;
      FundTx after = funds.byId(id);
      if (result.done()) notifySuccess(after, state[0]);
      else if (result.refused()) notifyFailed(after, result.retcode());
      return after;
    });
  }

  /** 第一段：钱包 + 改完成；没改（状态不对）返回 false */
  private boolean done(FundTx f, String dealTicket, WalletOps.State[] state) {
    if (f.status() == FundTxStatus.DONE) return false;
    if (f.status() != FundTxStatus.PROCESSING && f.status() != FundTxStatus.UNKNOWN && f.status() != FundTxStatus.MANUAL) {
      return false;
    }
    // #342 审查 crm-review#69 🟡1：待人工单上有待复核的"同单号多笔选一笔"时，自动路径不记完成（由复核决定），否则选择一直待复核、审批回 NOT_DUP、其余几笔不转差异
    if (f.status() == FundTxStatus.MANUAL && TransferDupPickService.pendingLocked(jdbc, f.id())) return false;
    if (f.type() == FundTxType.WALLET_TO_MT5) {
      state[0] = wallets.settleFrozen(f.customerId(), "MAIN", f.amount(), f.id());
    } else if (f.type() == FundTxType.MT5_TO_WALLET) {
      state[0] = wallets.credit(f.customerId(), "MAIN", f.amount(), f.id());
    }
    funds.transitionLocked(f, FundTxStatus.DONE, Audit.Actor.system(), "MT5 完成");
    if (dealTicket != null) {
      jdbc.update("UPDATE fund_tx SET mt5_deal=?, updated_at=? WHERE id=?", dealTicket, ClockConfig.utc(clock), f.id());
    }
    return true;
  }

  /** 第一段：解冻 + 改失败；没改返回 false */
  private boolean refused(FundTx f, String retcode) {
    if (f.status() != FundTxStatus.PROCESSING) return false;
    if (f.type() == FundTxType.WALLET_TO_MT5) {
      wallets.unfreeze(f.customerId(), "MAIN", f.amount(), f.id());
    }
    FundTxStatus to = f.type() == FundTxType.WALLET_TO_MT5 ? FundTxStatus.FAILED_VOID : FundTxStatus.FAILED;
    funds.transitionLocked(f, to, Audit.Actor.system(), "MT5 明确拒绝" + (retcode == null ? "" : "：" + retcode));
    return true;
  }

  private boolean unknown(FundTx f) {
    if (f.status() == FundTxStatus.UNKNOWN || f.status() == FundTxStatus.MANUAL) return false;
    if (f.status() != FundTxStatus.PROCESSING) return false;
    funds.transitionLocked(f, FundTxStatus.UNKNOWN, Audit.Actor.system(), "MT5 状态不明");
    jdbc.update("UPDATE fund_tx SET unknown_at_utc=COALESCE(unknown_at_utc, ?), updated_at=? WHERE id=?",
        ClockConfig.utc(clock), ClockConfig.utc(clock), f.id());
    return true;
  }

  /** 状态不明超过 30 秒改 UNKNOWN；由调度器每分钟跑。 */
  public int markStaleUnknown() {
    LocalDateTime cutoff = ClockConfig.utc(clock).minusSeconds(30);
    List<Long> ids = jdbc.queryForList("SELECT id FROM fund_tx WHERE type IN " + W2M_M2W
        + " AND status='PROCESSING' AND sent_at_utc < ?", Long.class, cutoff);
    int n = 0;
    for (Long id : ids) {
      Boolean changed = tx.execute(s -> {
        FundTx f = lock(id);
        if (f == null || f.status() != FundTxStatus.PROCESSING) return false;
        if (f.sentAtUtc() == null || !f.sentAtUtc().isBefore(cutoff)) return false;
        funds.transition(id, FundTxStatus.UNKNOWN, Audit.Actor.system(), "超过 30 秒没有结果");
        jdbc.update("UPDATE fund_tx SET unknown_at_utc=COALESCE(unknown_at_utc, ?), updated_at=? WHERE id=?",
            ClockConfig.utc(clock), ClockConfig.utc(clock), id);
        return true;
      });
      if (Boolean.TRUE.equals(changed)) n++;
    }
    return n;
  }

  /** 每轮每种状态最多查几张 */
  static final int RESOLVE_BATCH = 200;

  /** 这张单有没有待复核的"同单号多笔选一笔"（事务外普通读，只用来先筛；以 {@link TransferDupPickService#pendingLocked} 为准） */
  private boolean hasPendingPick(long id) {
    return !jdbc.queryForList("SELECT id FROM transfer_dup_pick WHERE pending_key=?", Long.class, id).isEmpty();
  }

  /**
   * 状态不明只按单号查，不重发；找到金额一致就改 DONE，满 30 分钟查不到转 MANUAL。
   * 由调度器每 5 分钟跑。
   * <p>crm-batch-b#1（遗留 资金 B5）：状态不明和待人工分开两个查询、各自最多 {@value #RESOLVE_BATCH} 张（两组各取各的名额，谁先查不影响结果）；
   * 以前合在一个 {@code ORDER BY id LIMIT 200} 里，没人处理的旧待人工单占满名额，新的状态不明单要排到很多轮以后
   */
  public int resolveUnknown() {
    List<Long> ids = new java.util.ArrayList<>();
    for (String st : List.of("UNKNOWN", "MANUAL")) {
      ids.addAll(jdbc.queryForList("SELECT id FROM fund_tx WHERE type IN " + W2M_M2W
          + " AND status = ? AND sent_at_utc IS NOT NULL ORDER BY id LIMIT " + RESOLVE_BATCH, Long.class, st));
    }
    int n = 0;
    for (Long id : ids) {
      FundTx f = funds.byId(id);
      if (f == null || f.sentAtUtc() == null) continue;
      // #342 审查 crm-review#69 🟡1：有待复核的"同单号多笔选一笔"就跳过（普通读先筛；记完成前 done 里锁住资金单后再判一次）
      if (f.status() == FundTxStatus.MANUAL && hasPendingPick(id)) continue;
      try {
        Instant from = f.sentAtUtc().toInstant(ZoneOffset.UTC).minusSeconds(600);
        Instant to = clock.instant();
        List<Map<String, Object>> deals = gateway.findBalanceDeals(f.login(), DocNo.mt5Comment(f.txNo()), from, to);
        // crm-fund-dup-detect#1：数全部同单号的余额类成交，不再找到第一笔对上的就记完成
        SameNoDeals scan = SameNoDeals.of(deals, d -> matches(f, d));
        if (scan.kind() == SameNoDeals.Kind.DUPLICATE) {
          if (duplicateToManual(id, scan)) n++;
          continue;
        }
        Map<String, Object> match = scan.match();
        boolean amountMismatch = scan.kind() == SameNoDeals.Kind.MISMATCH;
        final Object seen = scan.onlyAmount();
        if (match != null) {
          Object ticket = value(match, "ticket");
          apply(id, new GatewayResult("DONE", "0", null, false, false), ticket == null ? null : String.valueOf(ticket));
          n++;
          continue;
        }
        // R-06-06 / P11：找到同一个 CRM#单号但金额不一致，不自动改，直接转待人工（高级提醒见待补）
        if (amountMismatch && f.status() == FundTxStatus.UNKNOWN) {
          Boolean moved = tx.execute(s -> {
            FundTx now = lock(id);
            if (now == null || now.status() != FundTxStatus.UNKNOWN) return false;
            funds.transition(id, FundTxStatus.MANUAL, Audit.Actor.system(), "找到单号但金额不一致");
            alertAmountMismatch(now, seen);
            return true;
          });
          if (Boolean.TRUE.equals(moved)) n++;
          continue;
        }
        if (f.status() == FundTxStatus.UNKNOWN) {
          LocalDateTime start = f.unknownAtUtc() == null ? f.updatedAt() : f.unknownAtUtc();
          if (start != null && start.plusMinutes(30).isBefore(ClockConfig.utc(clock))) {
            Boolean moved = tx.execute(s -> {
              FundTx now = lock(id);
              if (now == null || now.status() != FundTxStatus.UNKNOWN) return false;
              funds.transition(id, FundTxStatus.MANUAL, Audit.Actor.system(), "状态不明满 30 分钟");
              return true;
            });
            if (Boolean.TRUE.equals(moved)) n++;
          }
        }
      } catch (RuntimeException e) {
        // 查询本身失败（502 / 超时 / 回包坏）：保持现状，下一轮再查（技术方案 5.4、AC-06-06）
      }
    }
    return n;
  }

  // ------------------------------------------------------------------ 第 7 批 B7-4：恢复确认后发待发的划转（两个方向）

  /** 恢复确认后查 MT5 连续失败几次转人工（R-43-05） */
  static final int RESTORE_QUERY_TRIES = 3;

  /** 恢复确认后要发的划转：待发、标了待核对（restore_check = PENDING_CHECK），按建单先后；只读 */
  public List<Long> restorePendingIds() {
    return jdbc.queryForList("SELECT id FROM fund_tx WHERE type IN " + W2M_M2W + " AND status='PENDING' AND restore_check='PENDING_CHECK' ORDER BY id",
        Long.class);
  }

  /** 恢复确认后发一张待发划转的结果 */
  public enum Resumed { DONE_FOUND, SENT, MANUAL, RETRY, SKIPPED }

  /**
   * 恢复确认后发一张待发划转（R-43-05 ③、技术方案 8.7 续"会动 MT5 的单"、AC-43-10）：发前先按 {@code CRM#单号} 查 MT5，时间段 [建单 − 1 小时, 现在]。
   * <ul>
   *   <li>查到金额一致的 → 认领成处理中、按已完成结算（不再发，余额不再加）；</li>
   *   <li>查到同单号但金额不一致 → 不发，转待人工（MANUAL，进财务待办）；</li>
   *   <li>查不到 → 认领（同一事务清掉标记）、发；</li>
   *   <li>查询失败 → 不发、下一轮再查，连续 {@value #RESTORE_QUERY_TRIES} 轮失败转待人工。</li>
   * </ul>
   * 查询、发送都在事务外；认领、转人工都锁资金单行、锁后重看状态和标记。
   */
  public Resumed resumeAfterRestore(long id) {
    FundTx f = funds.byId(id);
    if (f == null || f.status() != FundTxStatus.PENDING || (f.type() != FundTxType.WALLET_TO_MT5 && f.type() != FundTxType.MT5_TO_WALLET)) return Resumed.SKIPPED;
    Look look = lookAfterRestore(f);
    switch (look.kind()) {
      case FOUND -> {
        // MT5 已经有这一笔（备份后发过）：认领成处理中再按已完成结算，不再发
        if (!claim(id, true)) return Resumed.SKIPPED; // 同一事务清标记（崩了由超时转状态不明 → 按单号查接住）
        apply(id, new GatewayResult("DONE", "0", null, false, false), look.ticket());
        return Resumed.DONE_FOUND;
      }
      case NOT_FOUND -> {
        if (!claim(id, true)) return Resumed.SKIPPED;
        FundTx after = send(id);
        return after != null && after.status() != FundTxStatus.PENDING ? Resumed.SENT : Resumed.SKIPPED;
      }
      case MANUAL -> {
        return Resumed.MANUAL;
      }
      case RETRY -> {
        return Resumed.RETRY;
      }
      default -> {
        return Resumed.SKIPPED;
      }
    }
  }

  /** 恢复确认后按单号查 MT5 的结论（crm-batch-b#6：划转、互转子单共用） */
  enum LookKind { FOUND, NOT_FOUND, MANUAL, RETRY, SKIPPED }

  /** {@code ticket}：FOUND 时 MT5 上那一笔的成交号（可能为空） */
  record Look(LookKind kind, String ticket) {}

  /**
   * 恢复确认后发一张待发单之前按 {@code CRM#单号} 查 MT5（划转两个方向、互转两段共用，crm-batch-b#6 从 {@link #resumeAfterRestore} 抽出来）：
   * 时间段 [建单 − 1 小时, 现在]；同单号多笔 / 同号不同额 / 连续 {@value #RESTORE_QUERY_TRIES} 轮查询失败在这里转待人工（{@link #toRestoreManual}）。
   * 只查、只转人工，不认领、不发；FOUND / NOT_FOUND 由调用方认领（{@link #claimAfterRestore}）后自己结算或发。
   */
  Look lookAfterRestore(FundTx f) {
    long id = f.id();
    List<Map<String, Object>> deals;
    try {
      Instant from = f.createdAt().toInstant(ZoneOffset.UTC).minusSeconds(3600);
      deals = gateway.findBalanceDeals(f.login(), DocNo.mt5Comment(f.txNo()), from, clock.instant());
    } catch (RuntimeException e) {
      int fails = tx.execute(s -> {
        jdbc.update("UPDATE fund_tx SET restore_query_fails = restore_query_fails + 1, updated_at=? WHERE id=? AND status='PENDING' AND restore_check='PENDING_CHECK'",
            ClockConfig.utc(clock), id);
        Integer n = jdbc.queryForObject("SELECT restore_query_fails FROM fund_tx WHERE id=?", Integer.class, id);
        return n == null ? 0 : n;
      });
      // #346 审查 crm-review#76 🟡2：连续查询失败转人工也发高级提醒，和转人工同一事务、只在转成功这一次发
      if (fails >= RESTORE_QUERY_TRIES
          && toRestoreManual(id, "恢复确认后按 CRM# 查 MT5 连续 " + fails + " 次失败，转人工", now -> alertQueryFailed(now, fails))) {
        return new Look(LookKind.MANUAL, null);
      }
      return new Look(LookKind.RETRY, null);
    }
    // crm-fund-dup-detect#1：MT5 已有同单号两笔及以上 → 不发、不记完成，转人工 + 高级提醒
    // 互转子单按第几段判金额方向（AccountTransferService.matches：第一段 −金额、第二段 +金额），划转按类型
    SameNoDeals scan = SameNoDeals.of(deals, d -> f.type() == FundTxType.TRANSFER_CHILD ? AccountTransferService.matches(f, d) : matches(f, d));
    if (scan.kind() == SameNoDeals.Kind.DUPLICATE) {
      // #346 审查 crm-review#76 🟡2：提醒和转人工同一事务（以前在提交之后另开事务发，发件箱写失败时单子已转人工、提醒却没了）
      return new Look(toRestoreManual(id, "恢复确认后在 MT5 找到" + scan.reason() + "，不发，转人工", now -> alertDuplicate(now, scan))
          ? LookKind.MANUAL : LookKind.SKIPPED, null);
    }
    Map<String, Object> match = scan.match();
    if (match != null) {
      Object ticket = value(match, "ticket");
      return new Look(LookKind.FOUND, ticket == null ? null : String.valueOf(ticket));
    }
    if (scan.kind() == SameNoDeals.Kind.MISMATCH) {
      // 第 7 批 B7-4 ⑬（crm-batch-b#5）：和"状态不明时查到金额不一致"一样发 E-43 高级提醒，和转待人工同一事务、只在转成功这一次发
      return new Look(toRestoreManual(id, "恢复确认后在 MT5 找到同单号但金额不一致，不发，转人工", now -> alertAmountMismatch(now, scan.onlyAmount()))
          ? LookKind.MANUAL : LookKind.SKIPPED, null);
    }
    return new Look(LookKind.NOT_FOUND, null);
  }

  /** 恢复确认后认领（互转子单用，crm-batch-b#6）：锁后仍是待发、仍标着待核对才认领，同一事务清标记、记发出时刻 */
  boolean claimAfterRestore(long id) {
    return claim(id, true);
  }

  /**
   * 转人工（#159 审查 🟡1）：待发 → <b>待人工</b>（MANUAL，没发过、没有发出时刻），清掉待核对标记，高危审计一条（经办人系统）。
   * 之后走现有人工出口：财务待办（FundManualTodoSource 按 MANUAL 出）、资金单"标完成 / 标失败"（ZJ-04）；按单号查的定时任务只查发出过的，不碰它。
   */
  private boolean toRestoreManual(long id, String why) {
    return toRestoreManual(id, why, null);
  }

  /** onMoved：转成功时在同一事务里最后做的事（发提醒，普通读提醒邮箱，放在加锁之后），参数是转完的单子；没转成（已不是待发）不调 */
  private boolean toRestoreManual(long id, String why, java.util.function.Consumer<FundTx> onMoved) {
    Boolean ok = tx.execute(s -> {
      List<Map<String, Object>> rows = jdbc.queryForList("SELECT status, restore_check FROM fund_tx f WHERE f.id=? FOR UPDATE OF f", id);
      if (rows.isEmpty() || !FundTxStatus.PENDING.name().equals(rows.get(0).get("status")) || !"PENDING_CHECK".equals(rows.get(0).get("restore_check"))) {
        return false;
      }
      funds.transition(id, FundTxStatus.MANUAL, Audit.Actor.system(), why);
      jdbc.update("UPDATE fund_tx SET restore_check='NONE', updated_at=? WHERE id=?", ClockConfig.utc(clock), id);
      audit.write(new Audit.Entry(Audit.Actor.system(), AuditQuery.FUNDS, "fund_tx", String.valueOf(id), "恢复确认后转人工", Map.of("status", "PENDING"),
          Map.of("status", "MANUAL"), null, null, why, true));
      if (onMoved != null) onMoved.accept(funds.byId(id));
      return true;
    });
    return Boolean.TRUE.equals(ok);
  }

  static boolean matches(FundTx f, Map<String, Object> d) {
    Object action = value(d, "action");
    if (action != null && !"2".equals(String.valueOf(action))) return false;
    Object profit = value(d, "profit");
    if (profit == null) return false;
    try {
      BigDecimal p = new BigDecimal(String.valueOf(profit)).setScale(2, RoundingMode.HALF_UP);
      BigDecimal expected = f.type() == FundTxType.WALLET_TO_MT5 ? f.amount() : f.amount().negate();
      return p.compareTo(expected) == 0;
    } catch (NumberFormatException e) {
      return false;
    }
  }

  private static Object value(Map<String, Object> m, String key) {
    if (m.containsKey(key)) return m.get(key);
    for (var e : m.entrySet()) if (e.getKey().equalsIgnoreCase(key)) return e.getValue();
    return null;
  }

  /** 资金单的客户号（事务外普通读；资金单的客户号建单后不变），没有这张单返回 null */
  Long customerOf(long id) {
    List<Long> l = jdbc.queryForList("SELECT customer_id FROM fund_tx WHERE id=?", Long.class, id);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 锁任意 fund_tx 行；调账审批复用（LockOrder.SITES 已把本方法登记为「资金单」层）。锁到的那一行直接映射成 FundTx，锁后不再普通读。 */
  public FundTx lock(long id) {
    List<FundTx> rows = jdbc.query("SELECT " + FundTxServiceImpl.COLS + " FROM fund_tx f WHERE f.id=? FOR UPDATE OF f",
        FundTxServiceImpl::mapRow, id);
    return rows.isEmpty() ? null : rows.get(0);
  }

  /**
   * 第 6 批 B6-6：钱包 → MT5 标失败后日对账解冻的时刻（空 = 还冻着）。带锁读（同一行、已经由 {@link #lock} 锁住，只为不在锁后做普通读）。
   */
  public java.time.LocalDateTime unfrozenAtLocked(long id) {
    List<java.time.LocalDateTime> rows = jdbc.queryForList("SELECT f.unfrozen_at_utc FROM fund_tx f WHERE f.id=? FOR UPDATE OF f", java.time.LocalDateTime.class, id);
    return rows.isEmpty() ? null : rows.get(0);
  }

  private void requireOwned(long customerId, long login) {
    if (login <= 0) throw new BizException(400, "LOGIN_INVALID", "账号必须是正整数");
    boolean owned = mt.accountsOf(customerId).stream()
        .anyMatch(m -> m.get("login") instanceof Number n && n.longValue() == login);
    if (!owned) throw new BizException(404, "MT_ACCOUNT_NOT_FOUND", "交易账号不存在");
  }

  private void requireConnected() {
    if (!gateway.connected()) throw new BizException(409, "MT5_PAUSED", "MT5 划转暂停中，请稍后再试");
  }

  static void requireAmount(BigDecimal amount) {
    if (amount == null || amount.signum() <= 0 || amount.scale() > 2) {
      throw new BizException(400, FundTxService.AMOUNT_INVALID, "金额必须大于 0、最多两位小数");
    }
    Amounts.requireNotTooLarge(amount);
  }

  static void requireRequest(String requestId) {
    if (requestId == null || requestId.isBlank() || requestId.length() > 64) {
      throw new BizException(400, FundTxService.REQUEST_INVALID, "请求编号不能为空、最多 64 个字符");
    }
  }

  private BigDecimal inFlight(long customerId, long login) {
    BigDecimal v = jdbc.queryForObject("SELECT COALESCE(SUM(amount),0) FROM fund_tx WHERE customer_id=? AND login=?"
        + " AND type='MT5_TO_WALLET' AND status IN ('PENDING','PROCESSING','UNKNOWN','MANUAL')", BigDecimal.class, customerId, login);
    return v == null ? BigDecimal.ZERO : v;
  }

  /**
   * E-43（说明书 32、06 的 R-06-06 / AC-06-60"财务待办 + 高级提醒『金额不一致 100.00 / 90.00』"）：和转待人工同一事务，只在 UNKNOWN → MANUAL 这一次发
   * （条件转换只成功一次，下一轮查到同一笔不再发）。财务待办由 FundManualTodoSource 按 MANUAL 单子出。收件人是提醒邮箱"资金单状态不明"那一类（Amos 12-22 确认按默认：
   * 说明书只写"提醒邮箱：高级"，6 类里这一类最贴近，原型写的是"资金单状态不明（转人工）"）。互转的子单也走这里（{@link AccountTransferService}）。
   */
  /**
   * 按单号在 MT5 找到同单号两笔及以上（crm-fund-dup-detect#1，技术方案 4.2 第 4 条）：不记完成，转待人工、发高级提醒，冻结不变。
   * 状态不明 → 待人工（原因写两笔的成交号和金额）；已经是待人工（满 30 分钟转的、金额不一致转的）→ 只把原因改成多笔并补发提醒；
   * 原因已经是多笔的 → 不再提醒（每 5 分钟查一次，不重复发）。锁资金单行、锁后重看，两个并发的查只有一个发提醒。
   * 互转子单（{@link AccountTransferService#resolveRound}）也走这里。
   */
  boolean duplicateToManual(long id, SameNoDeals scan) {
    Boolean changed = tx.execute(s -> {
      FundTx now = lock(id);
      if (now == null) return false;
      String why = scan.reason();
      if (now.status() == FundTxStatus.UNKNOWN) {
        funds.transition(id, FundTxStatus.MANUAL, Audit.Actor.system(), why);
      } else if (now.status() == FundTxStatus.MANUAL) {
        if (now.reason() != null && now.reason().startsWith(SameNoDeals.DUP_REASON)) return false;
        jdbc.update("UPDATE fund_tx SET reason=?, updated_at=? WHERE id=? AND status='MANUAL'", why, ClockConfig.utc(clock), id);
        audit.write(new Audit.Entry(Audit.Actor.system(), AuditQuery.FUNDS, "fund_tx", String.valueOf(id), "资金单原因变更",
            now.reason() == null ? null : Map.of("reason", now.reason()), Map.of("reason", why), null, null, why, true));
      } else {
        return false;
      }
      alertDuplicate(now, scan);
      return true;
    });
    return Boolean.TRUE.equals(changed);
  }

  /**
   * 恢复确认后按单号查 MT5 连续失败、转待人工（#346 审查 crm-review#76 🟡2）：E-43 同一类高级提醒（"资金单状态不明"类收件人），
   * 和转人工同一事务、只在转成功这一次发。钱还冻着，MT5 上有没有执行过不知道，要人工核。
   */
  void alertQueryFailed(FundTx f, int fails) {
    String crm = money(f.amount());
    String kindZh = f.type() == FundTxType.WALLET_TO_MT5 ? "钱包 → MT5 划转" : "MT5 → 钱包划转";
    String kindEn = f.type() == FundTxType.WALLET_TO_MT5 ? "wallet → MT5 transfer" : "MT5 → wallet transfer";
    mailer.alertList(app.crm.notify.api.TemplateKey.FUND_ALERT, alertRecipients.emailsOf(app.crm.alert.api.AlertCategory.UNK), app.crm.notify.api.MailVars.of()
        .put("level", "高级", "High")
        .put("what", "恢复后查 MT5 连续 " + fails + " 次失败，转待人工（" + f.txNo() + "）",
            "MT5 lookup failed " + fails + " times after restore; waiting for a manual check (" + f.txNo() + ")")
        .put("detail", kindZh + " " + f.txNo() + "（账号 " + f.login() + "，" + crm + "）：恢复确认后按单号查 MT5 连续 " + fails
                + " 次失败，不知道 MT5 上执行过没有；没有发、已转待人工，冻结不变。请到 MT5 按单号核对后在资金单上标完成或标失败。",
            "The " + kindEn + " " + f.txNo() + " (account " + f.login() + ", " + crm + "): after the restore was confirmed, looking it up on MT5 failed "
                + fails + " times in a row, so it is unknown whether MT5 executed it. It was not sent and is waiting for a manual check; the frozen amount stays."
                + " Check MT5 by order number, then mark the order completed or failed."));
  }

  /**
   * 日对账（{@link TransferReconService}）在标失败、钱还冻着的单上查到同单号多笔（crm-transfer-child-manual#2）：不改判完成、不解冻，继续冻结，
   * 单独发一封同类高级提醒（事务外，单独一个事务写发件箱）。钱包 ↔ MT5 和互转第二段都走这里；单子还是"已失败"，不转待人工。
   */
  void alertDuplicateKept(FundTx f, SameNoDeals scan) {
    String crm = money(f.amount());
    String kindZh = f.type() == FundTxType.WALLET_TO_MT5 ? "钱包 → MT5 划转" : f.type() == FundTxType.MT5_TO_WALLET ? "MT5 → 钱包划转" : "互转第二段";
    String kindEn = f.type() == FundTxType.WALLET_TO_MT5 ? "wallet → MT5 transfer" : f.type() == FundTxType.MT5_TO_WALLET ? "MT5 → wallet transfer"
        : "account transfer (second leg)";
    int n = scan.balance().size();
    tx.executeWithoutResult(st -> mailer.alertList(app.crm.notify.api.TemplateKey.FUND_ALERT,
        alertRecipients.emailsOf(app.crm.alert.api.AlertCategory.UNK), app.crm.notify.api.MailVars.of()
        .put("level", "高级", "High")
        .put("what", "MT5 同一单号有 " + n + " 笔（" + f.txNo() + "）", "MT5 has " + n + " deals for one order (" + f.txNo() + ")")
        .put("detail", kindZh + " " + f.txNo() + "（账号 " + f.login() + "）已标失败、钱还冻着；日对账按单号在 MT5 查到 " + n + " 笔：" + scan.describe()
                + "（crm 单上 " + crm + "）。可能被执行了不止一次；没有改判完成，继续冻结。请到 MT5 核对，多出来的那笔人工处理。",
            "The " + kindEn + " " + f.txNo() + " (account " + f.login() + ") was marked failed and its amount is still frozen; the daily reconciliation found "
                + n + " deals for this order number on MT5: " + scan.describe() + " (crm order " + crm + "). It may have been executed more than once;"
                + " it was not rejudged as completed and stays frozen. Check MT5 and handle the extra deal manually.")));
  }

  /** E-43 同一类提醒（"资金异常"类收件人，高级）：同单号多笔，写明每笔成交号和金额 */
  void alertDuplicate(FundTx f, SameNoDeals scan) {
    String crm = money(f.amount());
    String kindZh = f.type() == FundTxType.WALLET_TO_MT5 ? "钱包 → MT5 划转" : f.type() == FundTxType.MT5_TO_WALLET ? "MT5 → 钱包划转" : "互转";
    String kindEn = f.type() == FundTxType.WALLET_TO_MT5 ? "wallet → MT5 transfer" : f.type() == FundTxType.MT5_TO_WALLET ? "MT5 → wallet transfer" : "account transfer";
    int n = scan.balance().size();
    mailer.alertList(app.crm.notify.api.TemplateKey.FUND_ALERT, alertRecipients.emailsOf(app.crm.alert.api.AlertCategory.UNK), app.crm.notify.api.MailVars.of()
        .put("level", "高级", "High")
        .put("what", "MT5 同一单号有 " + n + " 笔（" + f.txNo() + "）", "MT5 has " + n + " deals for one order (" + f.txNo() + ")")
        .put("detail", kindZh + " " + f.txNo() + "（账号 " + f.login() + "）：crm 单上 " + crm + "，MT5 按单号查到 " + n + " 笔：" + scan.describe()
                + "。可能被执行了不止一次；没有自动记完成，已转待人工，冻结不变。请到 MT5 核对，多出来的那笔人工处理。",
            "The " + kindEn + " " + f.txNo() + " (account " + f.login() + "): crm order " + crm + ", MT5 has " + n + " deals for this order number: "
                + scan.describe() + ". It may have been executed more than once; nothing was completed automatically, the order is waiting for a manual"
                + " check and the frozen amount stays. Check MT5 and handle the extra deal manually."));
  }

  void alertAmountMismatch(FundTx f, Object mt5Amount) {
    String crm = money(f.amount());
    String seen = mt5Amount == null ? "?" : mt5Amount.toString().strip();
    try {
      seen = money(new BigDecimal(seen).abs());
    } catch (NumberFormatException ignore) {
      // MT5 回的不是数字：原样写（转义由模板做）
    }
    String kindZh = f.type() == FundTxType.WALLET_TO_MT5 ? "钱包 → MT5 划转" : f.type() == FundTxType.MT5_TO_WALLET ? "MT5 → 钱包划转" : "互转";
    String kindEn = f.type() == FundTxType.WALLET_TO_MT5 ? "wallet → MT5 transfer" : f.type() == FundTxType.MT5_TO_WALLET ? "MT5 → wallet transfer" : "account transfer";
    mailer.alertList(app.crm.notify.api.TemplateKey.FUND_ALERT, alertRecipients.emailsOf(app.crm.alert.api.AlertCategory.UNK), app.crm.notify.api.MailVars.of()
        .put("level", "高级", "High")
        .put("what", "划转金额不一致 " + crm + " / " + seen + "（" + f.txNo() + "）", "Transfer amount mismatch " + crm + " / " + seen + " (" + f.txNo() + ")")
        .put("detail", kindZh + " " + f.txNo() + "（账号 " + f.login() + "）：crm 单上 " + crm + "，MT5 按单号查到 " + seen + "。没有自动改，已转待人工，冻结不变。",
            "The " + kindEn + " " + f.txNo() + " (account " + f.login() + "): crm order " + crm + ", MT5 deal found by order number " + seen
                + ". Nothing was changed automatically; the order is waiting for a manual check and the frozen amount stays."));
  }

  /** 划转完成的站内信（同单号多笔选一笔通过时 {@link TransferDupPickService#approved} 也用；调用方已锁客户行） */
  void notifySuccess(FundTx f, WalletOps.State state) {
    if (f.type() == FundTxType.WALLET_TO_MT5) {
      customers.addNotice(f.customerId(), "E-16", "划转完成", "Transfer completed",
          "已从钱包划转 " + money(f.amount()) + " 到交易账号 " + f.login() + "。",
          "Transferred " + money(f.amount()) + " from your wallet to trading account " + f.login() + ".");
    } else {
      String zh = "已从交易账号 " + f.login() + " 划回钱包 " + money(f.amount()) + "。";
      String en = "Transferred " + money(f.amount()) + " from trading account " + f.login() + " to your wallet.";
      if (state != null && state.repaid().signum() > 0) {
        zh = "已从交易账号 " + f.login() + " 划回 " + money(f.amount()) + "，其中 " + money(state.repaid()) + " 已归还欠款。";
        en = "Transferred " + money(f.amount()) + " from trading account " + f.login() + "; " + money(state.repaid()) + " repaid your debt.";
      }
      customers.addNotice(f.customerId(), "E-16", "划转完成", "Transfer completed", zh, en);
    }
  }

  private void notifyFailed(FundTx f, String retcode) {
    String zh;
    String en;
    if ("10019".equals(retcode) || (f.reason() != null && f.reason().contains("10019"))) {
      zh = "划转没有成功：可用资金不足，请先平仓后再试。";
      en = "Transfer failed: insufficient available funds. Please close positions and try again.";
    } else if (f.type() == FundTxType.WALLET_TO_MT5 && f.status() == FundTxStatus.FAILED) {
      zh = "划转没有成功：金额仍冻结，财务会尽快处理。";
      en = "Transfer failed: the amount is still frozen and our finance team will handle it.";
    } else if (f.type() == FundTxType.WALLET_TO_MT5) {
      zh = "划转没有成功，金额已退回钱包。";
      en = "Transfer failed; the amount has been returned to your wallet.";
    } else {
      zh = "划转没有成功。";
      en = "Transfer failed.";
    }
    customers.addNotice(f.customerId(), "E-16", "划转未成功", "Transfer failed", zh, en);
  }

  private static String money(BigDecimal v) {
    return v == null ? "0.00" : v.setScale(2, RoundingMode.HALF_UP).toPlainString();
  }

  /** 门户划转记录：只看自己的，最近的在前；不返回单号 / 自增 id。 */
  public List<Map<String, Object>> history(long customerId) {
    // crm-transfer-child-manual#1：互转第二段财务标失败、钱还冻着等日对账时父单是"处理中"，带 checking=true 给门户一句说明（只在为真时给）
    return jdbc.query("SELECT " + COLS + ", (f.type = 'TRANSFER_PARENT' AND f.status = 'PROCESSING' AND EXISTS (SELECT 1 FROM fund_tx c WHERE c.parent_tx_id = f.id"
        + " AND c.type = 'TRANSFER_CHILD' AND c.leg = 2 AND c.status = 'FAILED' AND c.unfrozen_at_utc IS NULL)) AS checking"
        + " FROM fund_tx f WHERE f.customer_id=? AND f.type IN ('WALLET_TO_MT5','MT5_TO_WALLET','TRANSFER_PARENT')"
        + " ORDER BY f.created_at DESC, f.id DESC LIMIT 50", (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("type", rs.getString("type"));
          m.put("status", rs.getString("status"));
          m.put("login", rs.getObject("login", Long.class));
          m.put("toLogin", rs.getObject("to_login", Long.class));
          m.put("amount", rs.getBigDecimal("amount"));
          m.put("createdAt", rs.getObject("created_at", LocalDateTime.class));
          m.put("updatedAt", rs.getObject("updated_at", LocalDateTime.class));
          if (rs.getBoolean("checking")) m.put("checking", true);
          return m;
        }, customerId);
  }

  // ------------------------------------------------------------------ 后台

  /** 后台划转记录（ZJ-01；按客户销售数据范围过滤）。 */
  public Paging.Page<Map<String, Object>> list(AdminContext ctx, Integer size, String after) {
    return list(ctx, size, after, null, null, null);
  }

  /** B6-9 LB-2：按建单时间 {@code f.created_at} 筛（span / from / to 都空不筛，见 {@link app.crm.common.web.DayRange#ofOptional}） */
  public Paging.Page<Map<String, Object>> list(AdminContext ctx, Integer size, String after, String span, String from, String to) {
    return list(ctx, size, after, span, from, to, null);
  }

  /**
   * 同上，再加按单号找（R-06-27"在资金管理打开这张单"跳过来按单号搜好；遗留资金 B6-11c ③）：no = 整个单号（不分大小写，可带 {@code CRM#}），
   * 列出这张单；是互转父单的连同两张子单，是子单的连同父单。按单号找时不按时间段筛（单子可能早于近 30 天）
   */
  public Paging.Page<Map<String, Object>> list(AdminContext ctx, Integer size, String after, String span, String from, String to, String no) {
    String k = no == null ? "" : no.strip();
    if (k.regionMatches(true, 0, "CRM#", 0, 4)) k = k.substring(4).strip();
    if (k.length() > 64) throw new BizException(400, "Q_TOO_LONG", "单号最长 64 个字符");
    k = k.toUpperCase(java.util.Locale.ROOT);
    app.crm.common.web.DayRange range = k.isEmpty() ? app.crm.common.web.DayRange.ofOptional(span, from, to, clock) : null;
    Paging p = Paging.of(size, after);
    DataScope.Clause scope = ctx.scope("c.sales_id");
    List<Object> base = new ArrayList<>(scope.args());
    String where = " WHERE f.type IN " + TYPE_IN + " AND " + scope.sql();
    if (!k.isEmpty()) {
      // 先按唯一单号找到这张单，取互转的父单号（子单取父、父单取自己），再列"父单本身 + 它的子单"（走主键和 idx_fund_tx_parent）
      List<Long> root = jdbc.queryForList("SELECT COALESCE(x.parent_tx_id, x.id) FROM fund_tx x WHERE x.tx_no = ?", Long.class, k);
      where += " AND (f.id = ? OR f.parent_tx_id = ?)";
      long r = root.isEmpty() ? 0L : root.get(0);
      base.addAll(List.of(r, r));
    }
    if (range != null) {
      where += range.sql("f.created_at");
      base.addAll(range.args());
    }
    Long total = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx f JOIN customer c ON c.id=f.customer_id" + where,
        Long.class, base.toArray());
    List<Object> args = new ArrayList<>(base);
    String pageWhere = where + p.keyset(CURSOR, false, args);
    args.add(p.fetch());
    List<Map<String, Object>> items = jdbc.query("SELECT " + COLS + ", c.customer_no, c.name AS customer_name"
        + " FROM fund_tx f JOIN customer c ON c.id=f.customer_id" + pageWhere + " ORDER BY f.created_at DESC, f.id DESC LIMIT ?",
        (rs, i) -> row(rs), args.toArray());
    String next = null;
    if (items.size() > p.size()) {
      items = new ArrayList<>(items.subList(0, p.size()));
      Map<String, Object> last = items.get(items.size() - 1);
      next = new Paging.Cursor((LocalDateTime) last.get("_createdAt"), ((Number) last.get("id")).longValue()).encode();
    }
    items.forEach(m -> m.remove("_createdAt"));
    return new Paging.Page<>(items, total == null ? 0 : total, p.size(), next, app.crm.common.web.DayRange.withRange(Map.of(), range));
  }

  /** 后台一张划转单；不在数据范围按不存在 404，记越权访问（不泄露存在性）。 */
  public Map<String, Object> detail(AdminContext ctx, long id) {
    checkVisible(ctx, id, "GET /api/admin/funds/transfers/{id}");
    List<Map<String, Object>> rows = jdbc.query("SELECT " + COLS + ", c.customer_no, c.name AS customer_name"
        + " FROM fund_tx f JOIN customer c ON c.id=f.customer_id WHERE f.id=?", (rs, i) -> row(rs), id);
    if (rows.isEmpty()) throw new BizException(404, FundTxService.FUND_TX_NOT_FOUND, "资金单不存在");
    Map<String, Object> m = rows.get(0);
    m.remove("_createdAt");
    if ("TRANSFER_PARENT".equals(m.get("type"))) {
      m.put("children", jdbc.query("SELECT " + COLS + ", c.customer_no, c.name AS customer_name"
          + " FROM fund_tx f JOIN customer c ON c.id=f.customer_id WHERE f.parent_tx_id=? ORDER BY f.id",
          (rs, i) -> row(rs), id));
      @SuppressWarnings("unchecked")
      List<Map<String, Object>> children = (List<Map<String, Object>>) m.get("children");
      children.forEach(c -> c.remove("_createdAt"));
    }
    return m;
  }

  /** 财务标完成（★）：只能 MANUAL；钱按类型结算 / 入账，和高危审计同一事务。 */
  public Map<String, Object> markDone(AdminContext ctx, long id, String reason) {
    String why = requireReason(reason);
    checkVisible(ctx, id, "POST /api/admin/funds/transfers/{id}/mark-done");
    Long cid = customerOf(id);
    FundTx done = tx.execute(s -> {
      // #177 方向 B：第一步锁客户行（结果通知写站内信；钱包先还欠款也写站内信）。客户号建单后不变，事务外读
      if (cid != null) customers.lockForUpdate(cid);
      FundTx f = lock(id);
      if (f == null) throw new BizException(404, FundTxService.FUND_TX_NOT_FOUND, "资金单不存在");
      requireManualTransferSupported(f);
      if (f.status() != FundTxStatus.MANUAL) throw new BizException(409, "NOT_MANUAL", "只有待人工的单能标完成");
      // 资金第 4 条：同单号多笔选一笔待复核时不能再标完成（复核通过会按选中的那笔记完成）
      if (TransferDupPickService.pendingLocked(jdbc, id)) throw TransferDupPickService.pendingExists();
      WalletOps.State state = null;
      if (f.type() == FundTxType.WALLET_TO_MT5) state = wallets.settleFrozen(f.customerId(), "MAIN", f.amount(), f.id());
      else if (f.type() == FundTxType.MT5_TO_WALLET) state = wallets.credit(f.customerId(), "MAIN", f.amount(), f.id());
      FundTx after = funds.transition(id, FundTxStatus.DONE, Audit.Actor.staff(ctx.staffId(), ctx.name()), why);
      audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), AuditQuery.FUNDS, "fund_tx",
          String.valueOf(id), "资金单标完成", before(f), adminAlone(ctx, after(after)), Map.of("reason", why), ctx.ip(), why, true));
      notifySuccess(after, state);
      adminAloneAlert(ctx, after, true, why); // 规则 15：高级提醒普通读提醒邮箱，放在所有加锁读之后
      return after;
    });
    return Map.of("id", id, "status", done.status().name());
  }

  /** 财务标失败（★）：只能 MANUAL；钱包 → MT5 的钱仍冻结（N12 ⑤），不自动解冻。 */
  public Map<String, Object> markFailed(AdminContext ctx, long id, String reason) {
    String why = requireReason(reason);
    checkVisible(ctx, id, "POST /api/admin/funds/transfers/{id}/mark-failed");
    Long cid = customerOf(id);
    FundTx failed = tx.execute(s -> {
      // #177 方向 B：第一步锁客户行（结果通知写站内信；钱包先还欠款也写站内信）。客户号建单后不变，事务外读
      if (cid != null) customers.lockForUpdate(cid);
      FundTx f = lock(id);
      if (f == null) throw new BizException(404, FundTxService.FUND_TX_NOT_FOUND, "资金单不存在");
      requireManualTransferSupported(f);
      if (f.status() != FundTxStatus.MANUAL) throw new BizException(409, "NOT_MANUAL", "只有待人工的单能标失败");
      if (TransferDupPickService.pendingLocked(jdbc, id)) throw TransferDupPickService.pendingExists();
      FundTx after = funds.transition(id, FundTxStatus.FAILED, Audit.Actor.staff(ctx.staffId(), ctx.name()), why);
      audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), AuditQuery.FUNDS, "fund_tx",
          String.valueOf(id), "资金单标失败", before(f), adminAlone(ctx, after(after)), Map.of("reason", why, "stillFrozen", f.type() == FundTxType.WALLET_TO_MT5),
          ctx.ip(), why, true));
      notifyFailed(after, null);
      adminAloneAlert(ctx, after, false, why); // 规则 15：放在所有加锁读之后
      return after;
    });
    return Map.of("id", id, "status", failed.status().name());
  }

  /** 审计"管理员单人完成"标记（资金第 13 条，crm-batch-b#2，和互转子单 {@code AccountTransferService.ADMIN_ALONE} 同一做法） */
  static final String ADMIN_ALONE = "管理员单人完成（超管自己人工处理划转单）";

  private static Map<String, Object> adminAlone(AdminContext ctx, Map<String, Object> after) {
    if (ctx.superAdmin()) after.put("adminAlone", ADMIN_ALONE);
    return after;
  }

  /** 超管自己标完成 / 标失败钱包 ↔ MT5 划转单 → 一条高级提醒供事后核对（资金第 13 条，项目地图第 92 条，同互转子单） */
  private void adminAloneAlert(AdminContext ctx, FundTx f, boolean done, String why) {
    if (!ctx.superAdmin()) return;
    String what = done ? "标完成" : "标失败";
    String whatEn = done ? "marked done" : "marked failed";
    String kind = f.type() == FundTxType.WALLET_TO_MT5 ? "钱包 → MT5" : "MT5 → 钱包";
    String kindEn = f.type() == FundTxType.WALLET_TO_MT5 ? "wallet to MT5" : "MT5 to wallet";
    alerts.raiseMonitor(new app.crm.mtsync.api.MtAlerts.Alert(app.crm.mtsync.api.MtAlerts.Level.HIGH, "ADMIN_ALONE", "ADMIN_ALONE:" + f.txNo(),
        "管理员单人完成：划转单" + what + " " + f.txNo(), "Done by an admin alone: transfer " + whatEn + " " + f.txNo(),
        "划转单 " + f.txNo() + "（" + kind + "，金额 " + money(f.amount()) + "）由管理员（员工号 " + ctx.staffId() + "）自己" + what + "，原因：" + why
            + "。按负责人的决定，管理员可以一人完成；这条提醒供事后核对，审计日志里这一条标了\"管理员单人完成\"。",
        "Transfer " + f.txNo() + " (" + kindEn + ", amount " + money(f.amount()) + ") was " + whatEn + " by an admin alone (staff ID " + ctx.staffId()
            + "). Reason: " + why + ". Admins may do this alone; this alert is for later review. The audit log marks it \"done by an admin alone\"."),
        java.util.Set.of(), true, null);
  }

  /**
   * 这里只处理钱包 ↔ MT5 单：互转子单走 {@link AccountTransferService#markDone} / {@link AccountTransferService#markFailed}
   * （crm-transfer-child-manual#1，后台接口按 {@link #isTransferChild} 分过去），父单不能人工改（6.3）。误调到这里 409、什么都不动。
   */
  private static void requireManualTransferSupported(FundTx f) {
    if (f.type() != FundTxType.WALLET_TO_MT5 && f.type() != FundTxType.MT5_TO_WALLET) {
      throw new BizException(409, "NOT_SUPPORTED", f.type() == FundTxType.TRANSFER_CHILD ? "互转子单请按互转子单处理" : "父单状态由两张子单决定，不能人工改");
    }
  }

  /** 后台标完成 / 标失败分流用：这张单是不是互转子单（普通读，类型建单后不变；不存在为 false，交给原路径回 404） */
  public boolean isTransferChild(long id) {
    List<String> t = jdbc.queryForList("SELECT type FROM fund_tx WHERE id=?", String.class, id);
    return !t.isEmpty() && FundTxType.TRANSFER_CHILD.name().equals(t.get(0));
  }

  void checkVisible(AdminContext ctx, long id, String api) {
    DataScope.Clause scope = ctx.scope("c.sales_id");
    List<Object> args = new ArrayList<>(scope.args());
    args.add(id);
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx f JOIN customer c ON c.id=f.customer_id WHERE "
        + scope.sql() + " AND f.id=?", Integer.class, args.toArray());
    if (n != null && n > 0) return;
    Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE id=?", Integer.class, id);
    if (exists != null && exists > 0) {
      audit.writeAlone(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "账号与权限", "fund_tx",
          String.valueOf(id), "越权访问", null, null, Map.of("api", api, "why", "不在数据范围"), ctx.ip(), null, false));
    }
    throw new BizException(404, FundTxService.FUND_TX_NOT_FOUND, "资金单不存在");
  }

  static String requireReason(String reason) {
    if (reason == null || reason.isBlank()) throw new BizException(400, "REASON_REQUIRED", "请填写原因");
    if (reason.length() > 500) throw new BizException(400, "REASON_TOO_LONG", "原因最多 500 字");
    return reason.strip();
  }

  private static Map<String, Object> before(FundTx f) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("status", f.status().name());
    m.put("amount", f.amount());
    return m;
  }

  private static Map<String, Object> after(FundTx f) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("status", f.status().name());
    m.put("amount", f.amount());
    return m;
  }

  private Map<String, Object> row(java.sql.ResultSet rs) throws java.sql.SQLException {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("id", rs.getLong("id"));
    m.put("txNo", rs.getString("tx_no"));
    m.put("type", rs.getString("type"));
    m.put("status", rs.getString("status"));
    m.put("customerId", rs.getLong("customer_id"));
    m.put("customerNo", rs.getString("customer_no"));
    m.put("customerName", rs.getString("customer_name"));
    m.put("login", rs.getObject("login", Long.class));
    m.put("toLogin", rs.getObject("to_login", Long.class));
    m.put("leg", rs.getObject("leg", Integer.class));
    m.put("parentTxId", rs.getObject("parent_tx_id", Long.class));
    m.put("amount", rs.getBigDecimal("amount"));
    m.put("walletKind", rs.getString("wallet_kind"));
    m.put("mt5Deal", rs.getString("mt5_deal"));
    m.put("reason", app.crm.common.text.WalletMask.mask(rs.getString("reason"))); // 人工处理原因里的钱包地址前 6 后 4（LB-11，crm-scope-fix#1）
    m.put("sentAtUtc", rs.getObject("sent_at_utc", LocalDateTime.class));
    m.put("unknownAtUtc", rs.getObject("unknown_at_utc", LocalDateTime.class));
    LocalDateTime created = rs.getObject("created_at", LocalDateTime.class);
    m.put("createdAt", created);
    m.put("_createdAt", created);
    m.put("updatedAt", rs.getObject("updated_at", LocalDateTime.class));
    return m;
  }
}
