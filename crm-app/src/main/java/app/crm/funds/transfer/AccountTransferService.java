package app.crm.funds.transfer;

import app.crm.admin.api.AdminContext;
import app.crm.common.audit.Audit;
import app.crm.common.audit.AuditQuery;
import app.crm.common.docno.DocNo;
import app.crm.common.docno.DocNoAllocator;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.customer.api.Customers;
import app.crm.funds.api.AccountTransferOps;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxStatus;
import app.crm.funds.api.FundTxType;
import app.crm.funds.api.NewFundTx;
import app.crm.funds.api.WalletOps;
import app.crm.mtsync.api.GatewayResult;
import app.crm.mtsync.api.MtAlerts;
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
 * B3-6 账号互转（R-06-11、R-06-12、6.3、5.4 第 3 点）：父单 + 第一段 A → 钱包 + 第二段 钱包 → B。
 *
 * <p>提交只建父单和第一段子单，不动钱包；第一段完成后在同一个事务里 credit 再决定 freeze 并建第二段；
 * 第二段完成结算冻结、拒绝解冻、状态不明只查不重发。父单状态只由子单决定，互转不写业绩事件。
 */
@Service
public class AccountTransferService implements AccountTransferOps {
  private static final String COLS = "f.id, f.tx_no, f.type, f.status, f.customer_id, f.login, f.to_login, f.leg, f.amount,"
      + " f.wallet_kind, f.request_id, f.parent_tx_id, f.mt5_deal, f.sent_at_utc, f.unknown_at_utc, f.created_at, f.updated_at";

  private final JdbcTemplate jdbc;
  private final FundTxService funds;
  private final WalletOps wallets;
  private final MtSync mt;
  private final MtGatewayClient gateway;
  private final Customers customers;
  private final DocNoAllocator docNo;
  private final TransferService transfers;
  private final Clock clock;
  private final TransactionTemplate tx;
  private final Audit audit;
  private final MtAlerts alerts;

  public AccountTransferService(JdbcTemplate jdbc, FundTxService funds, WalletOps wallets, MtSync mt,
      MtGatewayClient gateway, Customers customers, DocNoAllocator docNo, TransferService transfers, Clock clock,
      PlatformTransactionManager txm, Audit audit, MtAlerts alerts) {
    this.jdbc = jdbc;
    this.funds = funds;
    this.wallets = wallets;
    this.mt = mt;
    this.gateway = gateway;
    this.customers = customers;
    this.docNo = docNo;
    this.transfers = transfers;
    this.clock = clock;
    this.tx = new TransactionTemplate(txm);
    this.audit = audit;
    this.alerts = alerts;
  }

  private record Created(FundTx parent, long firstId) {}

  @Override
  public View submit(long customerId, long fromLogin, long toLogin, BigDecimal amount, String requestId) {
    transfers.requireSubmitOpen(customerId); // B7-2：恢复数据待确认 / 划转开关关 → 409，不建单
    requireOwned(customerId, fromLogin);
    requireOwned(customerId, toLogin);
    if (fromLogin == toLogin) throw new BizException(400, "SAME_ACCOUNT", "转出和转入不能是同一个账号");
    TransferService.requireAmount(amount);
    TransferService.requireRequest(requestId);

    FundTx existing = funds.byRequest("CUSTOMER", customerId, requestId);
    if (existing != null) return same(existing, customerId, fromLogin, toLogin, amount);

    if (wallets.read(customerId, "MAIN").debt().signum() > 0) {
      throw new BizException(409, DEBT_OUTSTANDING, "请先处理欠款");
    }
    requireConnected();

    java.time.LocalDate day = ServerTime.serverDay(clock.instant());
    String parentNo = docNo.next(DocNo.Type.TRF, day);
    String firstNo = docNo.next(DocNo.Type.TRF, day);
    Created created;
    try {
      created = tx.execute(s -> {
        FundTx parent = funds.createInTx(NewFundTx.of(FundTxType.TRANSFER_PARENT).customer(customerId)
            .login(fromLogin).toLogin(toLogin).amount(amount).walletKind("MAIN")
            .request("CUSTOMER", customerId, requestId).actor(Audit.Actor.system()).txNo(parentNo));
        FundTx first = funds.createInTx(NewFundTx.of(FundTxType.TRANSFER_CHILD).customer(customerId)
            .login(fromLogin).toLogin(toLogin).leg(1).amount(amount).walletKind("MAIN").parent(parent.id())
            .actor(Audit.Actor.system()).txNo(firstNo));
        return new Created(parent, first.id());
      });
    } catch (DuplicateKeyException e) {
      FundTx first = funds.byRequest("CUSTOMER", customerId, requestId);
      if (first == null) throw e;
      return same(first, customerId, fromLogin, toLogin, amount);
    }
    return dispatchFirst(created.parent().id(), created.firstId(), customerId);
  }

  private View same(FundTx existing, long customerId, long fromLogin, long toLogin, BigDecimal amount) {
    if (existing.type() != FundTxType.TRANSFER_PARENT || !Objects.equals(existing.login(), fromLogin)
        || !Objects.equals(existing.toLogin(), toLogin) || existing.amount() == null
        || existing.amount().compareTo(amount) != 0) {
      throw new BizException(409, FundTxService.REQUEST_ID_USED, "请求编号已用过");
    }
    return get(customerId, existing.id());
  }

  @Override
  public View get(long customerId, long parentId) {
    FundTx parent = funds.byId(parentId);
    if (parent == null || !Objects.equals(parent.customerId(), customerId) || parent.type() != FundTxType.TRANSFER_PARENT) {
      throw new BizException(404, FundTxService.FUND_TX_NOT_FOUND, "资金单不存在");
    }
    List<FundTx> children = jdbc.queryForList("SELECT id FROM fund_tx WHERE parent_tx_id=? ORDER BY id", Long.class, parentId)
        .stream().map(funds::byId).filter(Objects::nonNull).toList();
    FundTx first = children.isEmpty() ? null : children.get(0);
    FundTx second = children.size() < 2 ? null : children.get(1);
    return new View(parent, parent.login() == null ? 0 : parent.login(),
        parent.toLogin() == null ? 0 : parent.toLogin(), first, second);
  }

  private View dispatchFirst(long parentId, long childId, long customerId) {
    if (transfers.claim(childId)) return sendFirst(parentId, childId, customerId);
    return get(customerId, parentId);
  }

  /** 第一段已认领（处理中、有发出时刻）：事务外发到 MT5（从 A 扣），再按结果 {@link #applyFirst} */
  private View sendFirst(long parentId, long childId, long customerId) {
    FundTx child = funds.byId(childId);
    GatewayResult r;
    try {
      r = gateway.tradeBalance(child.login(), child.amount().negate(), DocNo.mt5Comment(child.txNo()), true);
    } catch (RuntimeException e) {
      r = new GatewayResult("UNKNOWN", "CLIENT_EXCEPTION", null, false, false);
    }
    return applyFirst(parentId, childId, customerId, r, MtGatewayClient.ticketOf(r), null);
  }

  /**
   * 第一段结果；DONE 时在同一事务里 credit / freeze / 建第二段。manual 不为空 = 财务人工处理（标完成 = 按 DONE、标失败 = 按明确拒绝走同一段代码，
   * crm-transfer-child-manual#1）：锁住后先核"父单处理中、子单待人工"，不是就 409 NOT_MANUAL（重复提交、两人同时处理的后一个都在这里被拒）。
   */
  private View applyFirst(long parentId, long childId, long customerId, GatewayResult result, String ticket, Manual manual) {
    String secondNo = result.done() ? docNo.next(DocNo.Type.TRF, ServerTime.serverDay(clock.instant())) : null;
    Long secondId = tx.execute(s -> {
      customers.lockForUpdate(customerId); // #177 方向 B：客户行 → 资金单 → 钱包（结果通知写站内信）
      FundTx parent = lock(parentId);
      FundTx child = lock(childId);
      if (manual != null) requireManual(parent, child, manual);
      if (parent == null || child == null || parent.status() != FundTxStatus.PROCESSING) return null;
      if (child.status() == FundTxStatus.DONE) return null;
      if (child.status() != FundTxStatus.PROCESSING && child.status() != FundTxStatus.UNKNOWN
          && child.status() != FundTxStatus.MANUAL) return null;
      if (result.done()) {
        markDone(child, ticket, manual);
        WalletOps.State state = wallets.credit(customerId, "MAIN", child.amount(), child.id());
        // credit 之前有欠款（repaid > 0）就不再 freeze；否则可用够才冻结
        if (state.repaid().signum() == 0 && state.available().compareTo(child.amount()) >= 0) {
          wallets.freeze(customerId, "MAIN", child.amount(), child.id());
          FundTx second = funds.createInTx(NewFundTx.of(FundTxType.TRANSFER_CHILD).customer(customerId)
              .login(parent.toLogin()).toLogin(parent.login()).leg(2).amount(child.amount()).walletKind("MAIN")
              .parent(parent.id()).actor(Audit.Actor.system()).txNo(secondNo));
          manualAudit(manual, child, parent, FundTxStatus.PROCESSING, false);
          return second.id();
        }
        FundTx second = funds.createInTx(NewFundTx.of(FundTxType.TRANSFER_CHILD).customer(customerId)
            .login(parent.toLogin()).toLogin(parent.login()).leg(2).amount(child.amount()).walletKind("MAIN")
            .parent(parent.id()).actor(Audit.Actor.system()).txNo(secondNo));
        // 规则 15 #3：母单、子单都已锁着（第二段是本事务刚插的），用 transitionLocked，不走 transition 里的普通读回
        funds.transitionLocked(second, FundTxStatus.FAILED, Audit.Actor.system(), "失败·未发：第一段完成时已归还欠款");
        funds.transitionLocked(parent, FundTxStatus.PARTIAL_DEBT_REPAID, Audit.Actor.system(), "第一段完成时已归还欠款");
        noticeDebtRepaid(customerId, parent, state.repaid());
        manualAudit(manual, child, parent, FundTxStatus.PARTIAL_DEBT_REPAID, false);
        return null;
      }
      if (result.refused()) {
        // 财务标失败（MT5 里确认没有这笔）和明确拒绝同一个结果：第一段没从 A 扣钱、钱包没动 → 子单失败、父单失败（R-06-07"MT5 → 钱包：钱包本来没加，不动"、R-06-12）
        funds.transitionLocked(child, FundTxStatus.FAILED, actor(manual), manual == null ? "MT5 明确拒绝" + retcode(result) : manual.why());
        funds.transitionLocked(parent, FundTxStatus.FAILED, actor(manual), manual == null ? "第一段明确拒绝" : "第一段财务标失败");
        noticeE16(customerId, parent, FundTxStatus.FAILED);
        manualAudit(manual, child, parent, FundTxStatus.FAILED, false);
        return null;
      }
      markUnknown(child);
      return null;
    });
    if (secondId != null) dispatchSecond(parentId, secondId, customerId);
    return get(customerId, parentId);
  }

  private View dispatchSecond(long parentId, long childId, long customerId) {
    if (transfers.claim(childId)) return sendSecond(parentId, childId, customerId);
    return get(customerId, parentId);
  }

  /** 第二段已认领：事务外发到 MT5（给 B 加），再按结果 {@link #applySecond} */
  private View sendSecond(long parentId, long childId, long customerId) {
    FundTx child = funds.byId(childId);
    GatewayResult r;
    try {
      r = gateway.tradeBalance(child.login(), child.amount(), DocNo.mt5Comment(child.txNo()), false);
    } catch (RuntimeException e) {
      r = new GatewayResult("UNKNOWN", "CLIENT_EXCEPTION", null, false, false);
    }
    return applySecond(parentId, childId, customerId, r, MtGatewayClient.ticketOf(r), null);
  }

  // ------------------------------------------------------------------ crm-batch-b#6（遗留 B7-4 ①）：恢复确认后发待发的互转子单

  /** 恢复确认后要发的互转子单：待发、标了待核对（restore_check = PENDING_CHECK），按建单先后；只读 */
  public List<Long> restorePendingIds() {
    return jdbc.queryForList("SELECT id FROM fund_tx WHERE type='TRANSFER_CHILD' AND status='PENDING' AND restore_check='PENDING_CHECK' ORDER BY id",
        Long.class);
  }

  /**
   * 恢复确认后发一张待发的互转子单（和划转的 {@link TransferService#resumeAfterRestore} 同一套：发前按 {@code CRM#单号} 查 MT5，
   * 时间段 [建单 − 1 小时, 现在]，{@link TransferService#lookAfterRestore}）：
   * <ul>
   *   <li>查到金额一致的 → 认领（同一事务清标记）、按已完成走 {@link #applyFirst} / {@link #applySecond}，不再发。第一段完成照常入账、冻结、
   *       建第二段<b>并发出</b>第二段；第二段完成结算冻结、父单完成；</li>
   *   <li>查不到 → 认领、照常发（和客户提交时同一段 {@link #sendFirst} / {@link #sendSecond}）；</li>
   *   <li>同单号多笔、同号不同额、连续 3 轮查询失败 → 转待人工（不发，清标记，高危审计；多笔另发高级提醒），
   *       之后走现有的"标完成 / 标失败"（{@link #markDone(AdminContext, long, String)}）和财务待办。同号多笔选一笔的流程
   *       （{@link TransferDupPickService}）现在只收钱包 ↔ MT5 单，互转子单不接（遗留 C）；</li>
   *   <li>查询失败不到 3 轮 → 不动，下一轮再查。</li>
   * </ul>
   * 两轮同时跑同一张：认领锁资金单行、锁后要求仍是待发且标着待核对，只有一个认领成功，另一个回 SKIPPED、不发。
   */
  public TransferService.Resumed resumeAfterRestore(long id) {
    FundTx c = funds.byId(id);
    if (c == null || c.type() != FundTxType.TRANSFER_CHILD || c.status() != FundTxStatus.PENDING || c.parentTxId() == null || c.leg() == null) {
      return TransferService.Resumed.SKIPPED;
    }
    boolean first = c.leg() == 1;
    TransferService.Look look = transfers.lookAfterRestore(c);
    return switch (look.kind()) {
      case FOUND -> {
        if (!transfers.claimAfterRestore(id)) yield TransferService.Resumed.SKIPPED;
        GatewayResult done = new GatewayResult("DONE", "0", null, false, false);
        if (first) applyFirst(c.parentTxId(), id, c.customerId(), done, look.ticket(), null);
        else applySecond(c.parentTxId(), id, c.customerId(), done, look.ticket(), null);
        yield TransferService.Resumed.DONE_FOUND;
      }
      case NOT_FOUND -> {
        if (!transfers.claimAfterRestore(id)) yield TransferService.Resumed.SKIPPED;
        if (first) sendFirst(c.parentTxId(), id, c.customerId());
        else sendSecond(c.parentTxId(), id, c.customerId());
        yield TransferService.Resumed.SENT;
      }
      case MANUAL -> TransferService.Resumed.MANUAL;
      case RETRY -> TransferService.Resumed.RETRY;
      case SKIPPED -> TransferService.Resumed.SKIPPED;
    };
  }

  /**
   * 第二段结果。manual 不为空 = 财务人工处理（crm-transfer-child-manual#1）：标完成按 DONE 走同一段（结算冻结、父单完成）；
   * 标失败<b>不走</b>明确拒绝那一支（那支当场解冻）：R-06-07 / N12 ⑤ 钱包 → MT5 标失败后钱仍冻结，子单失败、父单保持处理中，
   * 等日对账（{@link #reconcileSecond}）在 MT5 查不到再解冻、父单部分完成，查到就改判完成。
   */
  private View applySecond(long parentId, long childId, long customerId, GatewayResult result, String ticket, Manual manual) {
    tx.executeWithoutResult(s -> {
      customers.lockForUpdate(customerId); // #177 方向 B：客户行 → 资金单 → 钱包（结果通知写站内信）
      FundTx parent = lock(parentId);
      FundTx child = lock(childId);
      if (manual != null) requireManual(parent, child, manual);
      if (parent == null || child == null || parent.status() != FundTxStatus.PROCESSING) return;
      if (child.status() == FundTxStatus.DONE) return;
      if (child.status() != FundTxStatus.PROCESSING && child.status() != FundTxStatus.UNKNOWN
          && child.status() != FundTxStatus.MANUAL) return;
      // 人工处理的审计和高级提醒放在所有分支之后（规则 15：高级提醒会普通读提醒邮箱，源码先后上不能排在任何一支的加锁读前面）
      FundTxStatus parentAfter;
      if (result.done()) {
        markDone(child, ticket, manual);
        wallets.settleFrozen(customerId, "MAIN", child.amount(), child.id());
        funds.transitionLocked(parent, FundTxStatus.DONE, actor(manual), "两段都完成");
        noticeE16(customerId, parent, FundTxStatus.DONE);
        parentAfter = FundTxStatus.DONE;
      } else if (manual == null && result.refused()) {
        wallets.unfreeze(customerId, "MAIN", child.amount(), child.id());
        funds.transitionLocked(child, FundTxStatus.FAILED, Audit.Actor.system(), "MT5 明确拒绝" + retcode(result));
        funds.transitionLocked(parent, FundTxStatus.PARTIAL, Audit.Actor.system(), "第二段明确拒绝");
        noticeE16(customerId, parent, FundTxStatus.PARTIAL);
        parentAfter = FundTxStatus.PARTIAL;
      } else if (manual != null) {
        // 财务标失败：不解冻、父单保持处理中，等日对账（R-06-07 / N12 ⑤）
        funds.transitionLocked(child, FundTxStatus.FAILED, actor(manual), manual.why());
        customers.addNotice(customerId, "E-16", "账号互转", "Account transfer",
            "账号 " + parent.login() + " 转出的 " + money(parent.amount()) + " 还在核对，没有转入账号 " + parent.toLogin() + "：金额仍冻结，财务会尽快处理。",
            "The " + money(parent.amount()) + " transferred from account " + parent.login() + " is still being checked and has not reached account "
                + parent.toLogin() + ": the amount is still frozen and our finance team will handle it.");
        parentAfter = FundTxStatus.PROCESSING;
      } else {
        markUnknown(child);
        parentAfter = FundTxStatus.PROCESSING;
      }
      manualAudit(manual, child, parent, parentAfter, manual != null && !manual.done());
    });
    return get(customerId, parentId);
  }

  /**
   * 调用方已锁这张子单（{@link #lock}）。规则 15 #3（crm-rule15-legacy#1 PR②）：用 transitionLocked 拿锁住的那一份改状态，
   * 不再走 transition（里面普通读回资金单，之后还要锁钱包 / 建第二段），也不再普通读回（返回值没人用）
   */
  private void markDone(FundTx child, String ticket, Manual manual) {
    funds.transitionLocked(child, FundTxStatus.DONE, actor(manual), manual == null ? "MT5 完成" : manual.why());
    if (ticket != null) {
      jdbc.update("UPDATE fund_tx SET mt5_deal=?, updated_at=? WHERE id=?", ticket, ClockConfig.utc(clock), child.id());
    }
  }

  private void markUnknown(FundTx child) {
    if (child.status() == FundTxStatus.UNKNOWN || child.status() == FundTxStatus.MANUAL) return;
    funds.transitionLocked(child, FundTxStatus.UNKNOWN, Audit.Actor.system(), "MT5 状态不明");
    LocalDateTime now = ClockConfig.utc(clock);
    jdbc.update("UPDATE fund_tx SET unknown_at_utc=COALESCE(unknown_at_utc, ?), updated_at=? WHERE id=?", now, now, child.id());
  }

  @Override
  public int resolveRound() {
    int n = 0;
    // #337 审查 🟡2（crm-batch-b#1，同 TransferService.resolveUnknown）：处理中 / 状态不明、待人工分两个查询，各自最多 200 张；
    // 以前合在一个 ORDER BY id LIMIT 200 里，积压的旧待人工子单会占满名额，新的状态不明子单轮不到
    List<Long> ids = new java.util.ArrayList<>(jdbc.queryForList("SELECT id FROM fund_tx WHERE type='TRANSFER_CHILD'"
        + " AND status IN ('PROCESSING','UNKNOWN') AND sent_at_utc IS NOT NULL ORDER BY id LIMIT " + TransferService.RESOLVE_BATCH, Long.class));
    ids.addAll(jdbc.queryForList("SELECT id FROM fund_tx WHERE type='TRANSFER_CHILD'"
        + " AND status = 'MANUAL' AND sent_at_utc IS NOT NULL ORDER BY id LIMIT " + TransferService.RESOLVE_BATCH, Long.class));
    for (Long id : ids) {
      FundTx child = funds.byId(id);
      if (child == null || child.sentAtUtc() == null) continue;
      if (child.status() == FundTxStatus.PROCESSING) {
        if (child.sentAtUtc().isAfter(ClockConfig.utc(clock).minusSeconds(30))) continue;
        child = stale(id);
        if (child == null) continue;
        n++;
      }
      try {
        Instant from = child.sentAtUtc().toInstant(ZoneOffset.UTC).minusSeconds(600);
        List<Map<String, Object>> deals = gateway.findBalanceDeals(child.login(), DocNo.mt5Comment(child.txNo()), from, clock.instant());
        // crm-fund-dup-detect#1：数全部同单号的余额类成交；两笔及以上不推进父单，转人工 + 高级提醒
        final FundTx c = child;
        SameNoDeals scan = SameNoDeals.of(deals, d -> matches(c, d));
        if (scan.kind() == SameNoDeals.Kind.DUPLICATE) {
          if (transfers.duplicateToManual(id, scan)) n++;
          continue;
        }
        Map<String, Object> match = scan.match();
        boolean mismatch = scan.kind() == SameNoDeals.Kind.MISMATCH;
        Object mt5Amount = scan.onlyAmount();
        if (match != null) {
          Object ticket = value(match, "ticket");
          String t = ticket == null ? null : String.valueOf(ticket);
          if (child.leg() != null && child.leg() == 1) applyFirst(child.parentTxId(), child.id(), child.customerId(),
              new GatewayResult("DONE", "0", null, false, false), t, null);
          else applySecond(child.parentTxId(), child.id(), child.customerId(),
              new GatewayResult("DONE", "0", null, false, false), t, null);
          n++;
          continue;
        }
        if (mismatch && child.status() == FundTxStatus.UNKNOWN) {
          if (toManual(id, "找到单号但金额不一致", mt5Amount == null ? "?" : mt5Amount)) n++;
          continue;
        }
        if (child.status() == FundTxStatus.UNKNOWN) {
          LocalDateTime start = child.unknownAtUtc() == null ? child.updatedAt() : child.unknownAtUtc();
          if (start != null && start.plusMinutes(30).isBefore(ClockConfig.utc(clock)) && toManual(id, "状态不明满 30 分钟")) n++;
        }
      } catch (RuntimeException e) {
        // 查询失败保持现状，下一轮再查
      }
    }
    return n;
  }

  // ------------------------------------------------------------------ crm-transfer-child-manual#1：互转子单的人工处理

  /** 财务人工处理一张互转子单：谁、原因、标完成还是标失败 */
  record Manual(AdminContext ctx, String why, boolean done) {}

  /** 审计 after 里的"管理员单人完成"标记（项目地图第 92 条，Amos 12-23"管理员一个人就可以做所有事情"） */
  static final String ADMIN_ALONE = "管理员单人完成（超管自己人工处理互转子单）";
  /** 高级提醒的种类（mt_alert.category，最多 16 个字符） */
  static final String ALERT_CATEGORY = "ADMIN_ALONE";

  /** 财务标完成（ZJ-04，★）：只能待人工；第一段按完成入账、冻结、建第二段并发出，第二段结算冻结、父单完成 */
  public Map<String, Object> markDone(AdminContext ctx, long id, String reason) {
    return manual(ctx, id, reason, true);
  }

  /** 财务标失败（ZJ-04，★）：只能待人工；第一段父单失败、钱没动；第二段钱仍冻结、父单处理中，等日对账（R-06-07 / N12 ⑤） */
  public Map<String, Object> markFailed(AdminContext ctx, long id, String reason) {
    return manual(ctx, id, reason, false);
  }

  private Map<String, Object> manual(AdminContext ctx, long id, String reason, boolean done) {
    String why = TransferService.requireReason(reason);
    transfers.checkVisible(ctx, id, "POST /api/admin/funds/transfers/{id}/" + (done ? "mark-done" : "mark-failed"));
    // 事务外：类型、段号、父单、客户建单后都不变（规则 15：事务里先加锁）
    FundTx c = funds.byId(id);
    if (c == null) throw new BizException(404, FundTxService.FUND_TX_NOT_FOUND, "资金单不存在");
    if (c.type() != FundTxType.TRANSFER_CHILD || c.parentTxId() == null || c.leg() == null) {
      throw new BizException(409, "NOT_TRANSFER_CHILD", "不是互转子单");
    }
    Manual m = new Manual(ctx, why, done);
    GatewayResult r = new GatewayResult(done ? "DONE" : "REFUSED", "MANUAL", null, false, false);
    if (c.leg() == 1) applyFirst(c.parentTxId(), id, c.customerId(), r, null, m);
    else applySecond(c.parentTxId(), id, c.customerId(), r, null, m);
    FundTx after = funds.byId(id);
    return Map.of("id", id, "status", after.status().name());
  }

  /** 锁住之后核：父单处理中、子单待人工；不是就 409（重复提交、两人同时处理的后一个），什么都不动 */
  private static void requireManual(FundTx parent, FundTx child, Manual manual) {
    if (parent == null || child == null) throw new BizException(404, FundTxService.FUND_TX_NOT_FOUND, "资金单不存在");
    if (child.status() != FundTxStatus.MANUAL || parent.status() != FundTxStatus.PROCESSING) {
      throw new BizException(409, "NOT_MANUAL", manual.done() ? "只有待人工的单能标完成" : "只有待人工的单能标失败");
    }
  }

  private static Audit.Actor actor(Manual manual) {
    return manual == null ? Audit.Actor.system() : Audit.Actor.staff(manual.ctx().staffId(), manual.ctx().name());
  }

  /**
   * 人工处理的高危审计（和改状态、动钱同一事务）；超管做的加"管理员单人完成"并发一条高级提醒（同一事务，回滚一起回滚）。
   * parentAfter = 这一步之后父单的状态；stillFrozen = 第二段标失败、钱还冻着等日对账。
   */
  private void manualAudit(Manual manual, FundTx child, FundTx parent, FundTxStatus parentAfter, boolean stillFrozen) {
    if (manual == null) return;
    AdminContext ctx = manual.ctx();
    String action = manual.done() ? "资金单标完成" : "资金单标失败";
    Map<String, Object> before = new LinkedHashMap<>();
    before.put("status", child.status().name());
    before.put("amount", child.amount());
    before.put("parentStatus", parent.status().name());
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("status", (manual.done() ? FundTxStatus.DONE : FundTxStatus.FAILED).name());
    after.put("amount", child.amount());
    after.put("parentStatus", parentAfter.name());
    if (ctx.superAdmin()) after.put("adminAlone", ADMIN_ALONE);
    Map<String, Object> extra = new LinkedHashMap<>();
    extra.put("reason", manual.why());
    extra.put("leg", child.leg());
    extra.put("parentTxNo", parent.txNo());
    extra.put("stillFrozen", stillFrozen);
    audit.write(new Audit.Entry(actor(manual), AuditQuery.FUNDS, "fund_tx", String.valueOf(child.id()), action, before, after, extra,
        ctx.ip(), manual.why(), true));
    if (!ctx.superAdmin()) return;
    String what = manual.done() ? "标完成" : "标失败";
    String whatEn = manual.done() ? "marked done" : "marked failed";
    alerts.raiseMonitor(new MtAlerts.Alert(MtAlerts.Level.HIGH, ALERT_CATEGORY, ALERT_CATEGORY + ":" + child.txNo(),
        "管理员单人完成：互转子单" + what + " " + child.txNo(), "Done by an admin alone: account transfer leg " + whatEn + " " + child.txNo(),
        "互转子单 " + child.txNo() + "（第 " + child.leg() + " 段，金额 " + money(child.amount()) + "，父单 " + parent.txNo() + "）由管理员（员工号 " + ctx.staffId()
            + "）自己" + what + "，原因：" + manual.why() + "。按负责人的决定，管理员可以一人完成；这条提醒供事后核对，审计日志里这一条标了\"管理员单人完成\"。",
        "Account transfer leg " + child.txNo() + " (leg " + child.leg() + ", amount " + money(child.amount()) + ", parent " + parent.txNo() + ") was " + whatEn
            + " by an admin alone (staff ID " + ctx.staffId() + "). Reason: " + manual.why()
            + ". Admins may do this alone; this alert is for later review. The audit log marks it \"done by an admin alone\"."),
        java.util.Set.of(), true, null);
  }

  /**
   * 日对账判一张"第二段已标失败、钱还冻着"的子单（{@link app.crm.funds.api.FundsHealth#CHILD2_FAILED_FROZEN}，由 {@code TransferReconService} 调，
   * 事务外已查过 MT5）：ticket 为空 = MT5 查不到 → 解冻（记解冻时刻）、父单部分完成、E-16；有 = 查到 → 结算冻结、子单改判完成、父单完成、E-16。
   * 锁顺序同 {@link #applySecond}：客户行 → 父单 → 子单 → 钱包。别人已处理过（父单不在处理中、子单不是已失败或已解冻）返回 null。
   *
   * @return TRUE 改判完成；FALSE 已解冻；null 没动
   */
  Boolean reconcileSecond(long childId, long customerId, long parentId, String ticket) {
    return tx.execute(s -> {
      customers.lockForUpdate(customerId);
      FundTx parent = lock(parentId);
      FundTx child = lock(childId);
      if (parent == null || child == null || parent.status() != FundTxStatus.PROCESSING || child.status() != FundTxStatus.FAILED) return null;
      if (child.leg() == null || child.leg() != 2 || transfers.unfrozenAtLocked(childId) != null) return null;
      LocalDateTime now = ClockConfig.utc(clock);
      Audit.Actor system = Audit.Actor.system();
      if (ticket == null) {
        wallets.unfreeze(customerId, "MAIN", child.amount(), child.id());
        jdbc.update("UPDATE fund_tx SET unfrozen_at_utc = ?, updated_at = ? WHERE id = ? AND unfrozen_at_utc IS NULL", now, now, childId);
        funds.transitionLocked(parent, FundTxStatus.PARTIAL, system, "第二段财务标失败，日对账 MT5 查不到，解冻");
        Map<String, Object> before = Map.of("status", child.status().name(), "frozen", money(child.amount()));
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("status", child.status().name());
        after.put("unfrozen", money(child.amount()));
        after.put("parentStatus", FundTxStatus.PARTIAL.name());
        audit.write(new Audit.Entry(system, AuditQuery.FUNDS, "fund_tx", String.valueOf(childId), "划转标失败日对账后解冻", before, after,
            Map.of("txNo", child.txNo(), "parentTxNo", parent.txNo()), null, null, false));
        noticeE16(customerId, parent, FundTxStatus.PARTIAL);
        return Boolean.FALSE;
      }
      wallets.settleFrozen(customerId, "MAIN", child.amount(), child.id());
      funds.rejudgeChildDone(childId, system, "日对账在 MT5 查到这笔（成交 " + ticket + "），改判完成");
      jdbc.update("UPDATE fund_tx SET mt5_deal = ?, updated_at = ? WHERE id = ?", ticket, now, childId);
      funds.transitionLocked(parent, FundTxStatus.DONE, system, "第二段日对账在 MT5 查到，两段都完成");
      noticeE16(customerId, parent, FundTxStatus.DONE);
      return Boolean.TRUE;
    });
  }

  /** 处理中超 30 秒改状态不明；由 TransferJobs 的 markStale 一并调用。 */
  public int markStaleUnknown() {
    LocalDateTime cutoff = ClockConfig.utc(clock).minusSeconds(30);
    List<Long> ids = jdbc.queryForList("SELECT id FROM fund_tx WHERE type='TRANSFER_CHILD'"
        + " AND status='PROCESSING' AND sent_at_utc < ?", Long.class, cutoff);
    int n = 0;
    for (Long id : ids) if (stale(id) != null) n++;
    return n;
  }

  private FundTx stale(long id) {
    return tx.execute(s -> {
      FundTx child = lock(id);
      if (child == null || child.status() != FundTxStatus.PROCESSING || child.sentAtUtc() == null
          || !child.sentAtUtc().isBefore(ClockConfig.utc(clock).minusSeconds(30))) return null;
      markUnknown(child);
      return funds.byId(id);
    });
  }

  private boolean toManual(long id, String reason) {
    return toManual(id, reason, null);
  }

  /** 转待人工；mismatchSeen 不为空 = 找到单号但金额不一致（E-43），同一事务发高级提醒（{@link TransferService#alertAmountMismatch}） */
  private boolean toManual(long id, String reason, Object mismatchSeen) {
    Boolean changed = tx.execute(s -> {
      FundTx child = lock(id);
      if (child == null || child.status() != FundTxStatus.UNKNOWN) return false;
      funds.transition(id, FundTxStatus.MANUAL, Audit.Actor.system(), reason);
      if (mismatchSeen != null) transfers.alertAmountMismatch(child, mismatchSeen);
      return true;
    });
    return Boolean.TRUE.equals(changed);
  }

  static boolean matches(FundTx child, Map<String, Object> d) {
    Object action = value(d, "action"); // 只认余额操作（2）；resolveRound 先筛过，日对账（TransferReconService）直接调这里
    if (action != null && !"2".equals(String.valueOf(action))) return false;
    Object profit = value(d, "profit");
    if (profit == null) return false;
    try {
      BigDecimal p = new BigDecimal(String.valueOf(profit)).setScale(2, RoundingMode.HALF_UP);
      BigDecimal expected = child.leg() != null && child.leg() == 1 ? child.amount().negate() : child.amount();
      return p.compareTo(expected) == 0;
    } catch (NumberFormatException e) {
      return false;
    }
  }

  private static Object value(Map<String, Object> m, String key) {
    if (m.containsKey(key)) return m.get(key);
    for (Map.Entry<String, Object> e : m.entrySet()) if (e.getKey().equalsIgnoreCase(key)) return e.getValue();
    return null;
  }

  /** 规则 15 #3（crm-rule15-legacy#1 PR②）：加锁读直接带回整行（以前锁 id 后普通读回，锁母单后读回、再锁子单就是"普通读之后加锁"） */
  private FundTx lock(long id) {
    List<FundTx> rows = jdbc.query("SELECT " + app.crm.funds.internal.FundTxServiceImpl.COLS + " FROM fund_tx f WHERE f.id=? FOR UPDATE OF f",
        app.crm.funds.internal.FundTxServiceImpl::mapRow, id);
    return rows.isEmpty() ? null : rows.get(0);
  }

  private void requireOwned(long customerId, long login) {
    if (login <= 0) throw new BizException(404, NOT_OWN_ACCOUNT, "只能在自己的账号之间互转");
    boolean owned = mt.accountsOf(customerId).stream()
        .anyMatch(m -> m.get("login") instanceof Number n && n.longValue() == login);
    if (!owned) throw new BizException(404, NOT_OWN_ACCOUNT, "只能在自己的账号之间互转");
  }

  private void requireConnected() {
    if (!gateway.connected()) throw new BizException(409, "MT5_PAUSED", "MT5 划转暂停中，请稍后再试");
  }

  private static String retcode(GatewayResult r) {
    return r.retcode() == null ? "" : "：" + r.retcode();
  }

  private void noticeE16(long customerId, FundTx parent, FundTxStatus status) {
    String zh;
    String en;
    if (status == FundTxStatus.DONE) {
      zh = "账号 " + parent.login() + " 转出的 " + money(parent.amount()) + " 已转入账号 " + parent.toLogin() + "。";
      en = "Transferred " + money(parent.amount()) + " from account " + parent.login() + " to account " + parent.toLogin() + ".";
    } else if (status == FundTxStatus.PARTIAL) {
      zh = "账号 " + parent.login() + " 转出的 " + money(parent.amount()) + " 已到钱包，但没有转入账号 " + parent.toLogin() + "。";
      en = "Transferred " + money(parent.amount()) + " from account " + parent.login() + " to your wallet, but not to account " + parent.toLogin() + ".";
    } else {
      zh = "账号 " + parent.login() + " 转出 " + money(parent.amount()) + " 没有成功，钱没有动。";
      en = "Transfer of " + money(parent.amount()) + " from account " + parent.login() + " failed; no money moved.";
    }
    customers.addNotice(customerId, "E-16", "账号互转", "Account transfer", zh, en);
  }

  private void noticeDebtRepaid(long customerId, FundTx parent, BigDecimal repaid) {
    String zh = "账号 " + parent.login() + " 转出的 " + money(parent.amount()) + " 已到钱包，其中 " + money(repaid)
        + " 用来归还欠款，没有转入账号 " + parent.toLogin() + "。";
    String en = "Transferred " + money(parent.amount()) + " from account " + parent.login() + " to your wallet; " + money(repaid)
        + " repaid your debt and nothing was transferred to account " + parent.toLogin() + ".";
    customers.addNotice(customerId, "E-42", "账号互转", "Account transfer", zh, en);
  }

  private static String money(BigDecimal v) {
    return v == null ? "0.00" : v.setScale(2, RoundingMode.HALF_UP).toPlainString();
  }

  /** 后台详情用：父单下两张子单的简要关系（只读，不参与状态推进）。 */
  List<Map<String, Object>> children(long parentId) {
    List<Map<String, Object>> out = new ArrayList<>();
    for (Long id : jdbc.queryForList("SELECT id FROM fund_tx WHERE parent_tx_id=? ORDER BY id", Long.class, parentId)) {
      FundTx f = funds.byId(id);
      if (f == null) continue;
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("id", f.id());
      m.put("txNo", f.txNo());
      m.put("status", f.status().name());
      m.put("login", f.login());
      m.put("leg", f.leg());
      m.put("amount", f.amount());
      m.put("sentAtUtc", f.sentAtUtc());
      m.put("mt5Deal", f.mt5Deal());
      out.add(m);
    }
    return out;
  }
}
