package app.crm.funds.transfer;

import app.crm.common.audit.Audit;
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

  public AccountTransferService(JdbcTemplate jdbc, FundTxService funds, WalletOps wallets, MtSync mt,
      MtGatewayClient gateway, Customers customers, DocNoAllocator docNo, TransferService transfers, Clock clock,
      PlatformTransactionManager txm) {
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
    if (transfers.claim(childId)) {
      FundTx child = funds.byId(childId);
      GatewayResult r;
      try {
        r = gateway.tradeBalance(child.login(), child.amount().negate(), DocNo.mt5Comment(child.txNo()), true);
      } catch (RuntimeException e) {
        r = new GatewayResult("UNKNOWN", "CLIENT_EXCEPTION", null, false, false);
      }
      return applyFirst(parentId, childId, customerId, r, MtGatewayClient.ticketOf(r));
    }
    return get(customerId, parentId);
  }

  /** 第一段结果；DONE 时在同一事务里 credit / freeze / 建第二段。 */
  private View applyFirst(long parentId, long childId, long customerId, GatewayResult result, String ticket) {
    String secondNo = result.done() ? docNo.next(DocNo.Type.TRF, ServerTime.serverDay(clock.instant())) : null;
    Long secondId = tx.execute(s -> {
      customers.lockForUpdate(customerId); // #177 方向 B：客户行 → 资金单 → 钱包（结果通知写站内信）
      FundTx parent = lock(parentId);
      FundTx child = lock(childId);
      if (parent == null || child == null || parent.status() != FundTxStatus.PROCESSING) return null;
      if (child.status() == FundTxStatus.DONE) return null;
      if (child.status() != FundTxStatus.PROCESSING && child.status() != FundTxStatus.UNKNOWN
          && child.status() != FundTxStatus.MANUAL) return null;
      if (result.done()) {
        markDone(child, ticket);
        WalletOps.State state = wallets.credit(customerId, "MAIN", child.amount(), child.id());
        // credit 之前有欠款（repaid > 0）就不再 freeze；否则可用够才冻结
        if (state.repaid().signum() == 0 && state.available().compareTo(child.amount()) >= 0) {
          wallets.freeze(customerId, "MAIN", child.amount(), child.id());
          FundTx second = funds.createInTx(NewFundTx.of(FundTxType.TRANSFER_CHILD).customer(customerId)
              .login(parent.toLogin()).toLogin(parent.login()).leg(2).amount(child.amount()).walletKind("MAIN")
              .parent(parent.id()).actor(Audit.Actor.system()).txNo(secondNo));
          return second.id();
        }
        FundTx second = funds.createInTx(NewFundTx.of(FundTxType.TRANSFER_CHILD).customer(customerId)
            .login(parent.toLogin()).toLogin(parent.login()).leg(2).amount(child.amount()).walletKind("MAIN")
            .parent(parent.id()).actor(Audit.Actor.system()).txNo(secondNo));
        // 规则 15 #3：母单、子单都已锁着（第二段是本事务刚插的），用 transitionLocked，不走 transition 里的普通读回
        funds.transitionLocked(second, FundTxStatus.FAILED, Audit.Actor.system(), "失败·未发：第一段完成时已归还欠款");
        funds.transitionLocked(parent, FundTxStatus.PARTIAL_DEBT_REPAID, Audit.Actor.system(), "第一段完成时已归还欠款");
        noticeDebtRepaid(customerId, parent, state.repaid());
        return null;
      }
      if (result.refused()) {
        funds.transitionLocked(child, FundTxStatus.FAILED, Audit.Actor.system(), "MT5 明确拒绝" + retcode(result));
        funds.transitionLocked(parent, FundTxStatus.FAILED, Audit.Actor.system(), "第一段明确拒绝");
        noticeE16(customerId, parent, FundTxStatus.FAILED);
        return null;
      }
      markUnknown(child);
      return null;
    });
    if (secondId != null) dispatchSecond(parentId, secondId, customerId);
    return get(customerId, parentId);
  }

  private View dispatchSecond(long parentId, long childId, long customerId) {
    if (transfers.claim(childId)) {
      FundTx child = funds.byId(childId);
      GatewayResult r;
      try {
        r = gateway.tradeBalance(child.login(), child.amount(), DocNo.mt5Comment(child.txNo()), false);
      } catch (RuntimeException e) {
        r = new GatewayResult("UNKNOWN", "CLIENT_EXCEPTION", null, false, false);
      }
      return applySecond(parentId, childId, customerId, r, MtGatewayClient.ticketOf(r));
    }
    return get(customerId, parentId);
  }

  private View applySecond(long parentId, long childId, long customerId, GatewayResult result, String ticket) {
    tx.executeWithoutResult(s -> {
      customers.lockForUpdate(customerId); // #177 方向 B：客户行 → 资金单 → 钱包（结果通知写站内信）
      FundTx parent = lock(parentId);
      FundTx child = lock(childId);
      if (parent == null || child == null || parent.status() != FundTxStatus.PROCESSING) return;
      if (child.status() == FundTxStatus.DONE) return;
      if (child.status() != FundTxStatus.PROCESSING && child.status() != FundTxStatus.UNKNOWN
          && child.status() != FundTxStatus.MANUAL) return;
      if (result.done()) {
        markDone(child, ticket);
        wallets.settleFrozen(customerId, "MAIN", child.amount(), child.id());
        funds.transitionLocked(parent, FundTxStatus.DONE, Audit.Actor.system(), "两段都完成");
        noticeE16(customerId, parent, FundTxStatus.DONE);
      } else if (result.refused()) {
        wallets.unfreeze(customerId, "MAIN", child.amount(), child.id());
        funds.transitionLocked(child, FundTxStatus.FAILED, Audit.Actor.system(), "MT5 明确拒绝" + retcode(result));
        funds.transitionLocked(parent, FundTxStatus.PARTIAL, Audit.Actor.system(), "第二段明确拒绝");
        noticeE16(customerId, parent, FundTxStatus.PARTIAL);
      } else {
        markUnknown(child);
      }
    });
    return get(customerId, parentId);
  }

  /**
   * 调用方已锁这张子单（{@link #lock}）。规则 15 #3（crm-rule15-legacy#1 PR②）：用 transitionLocked 拿锁住的那一份改状态，
   * 不再走 transition（里面普通读回资金单，之后还要锁钱包 / 建第二段），也不再普通读回（返回值没人用）
   */
  private void markDone(FundTx child, String ticket) {
    funds.transitionLocked(child, FundTxStatus.DONE, Audit.Actor.system(), "MT5 完成");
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
    List<Long> ids = jdbc.queryForList("SELECT id FROM fund_tx WHERE type='TRANSFER_CHILD'"
        + " AND status IN ('PROCESSING','UNKNOWN','MANUAL') AND sent_at_utc IS NOT NULL ORDER BY id LIMIT 200", Long.class);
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
              new GatewayResult("DONE", "0", null, false, false), t);
          else applySecond(child.parentTxId(), child.id(), child.customerId(),
              new GatewayResult("DONE", "0", null, false, false), t);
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

  private static boolean matches(FundTx child, Map<String, Object> d) {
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
