package app.crm.funds.withdraw;

import app.crm.approval.api.ApprovalCenter;
import app.crm.common.audit.Audit;
import app.crm.common.docno.DocNo;
import app.crm.common.docno.DocNoAllocator;
import app.crm.common.error.BizException;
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
import app.crm.notify.api.MailVars;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import app.crm.payment.api.TopUpPayout;
import app.crm.risk.api.Restrictions;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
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
import org.springframework.transaction.support.TransactionSynchronization;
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
public class WithdrawalPayoutService implements WithdrawalPayoutOps, WithdrawalPayoutApply {
  private static final Logger log = LoggerFactory.getLogger(WithdrawalPayoutService.class);
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Paging.CursorCols CURSOR = new Paging.CursorCols("fund_tx", "f", "created_at", "id");

  private final WithdrawalRepo repo;
  private final FundTxService funds;
  private final WalletOps wallet;
  private final Wallets wallets;
  private final ApprovalCenter approvals;
  private final Customers customers;
  private final DocNoAllocator docNo;
  private final TopUpPayout topUp;
  private final TemplateMailer mailer;
  private final Restrictions restrictions;
  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final TransactionTemplate tx;

  public WithdrawalPayoutService(WithdrawalRepo repo, FundTxService funds, WalletOps wallet, Wallets wallets,
      ApprovalCenter approvals, Customers customers, DocNoAllocator docNo, TopUpPayout topUp, TemplateMailer mailer,
      Restrictions restrictions, JdbcTemplate jdbc, Clock clock, PlatformTransactionManager txm) {
    this.repo = repo;
    this.funds = funds;
    this.wallet = wallet;
    this.wallets = wallets;
    this.approvals = approvals;
    this.customers = customers;
    this.docNo = docNo;
    this.topUp = topUp;
    this.mailer = mailer;
    this.restrictions = restrictions;
    this.jdbc = jdbc;
    this.clock = clock;
    this.tx = new TransactionTemplate(txm);
  }

  @Override
  public View submit(long customerId, String chain, String address, BigDecimal amount, String requestId) {
    String c = chain(chain);
    String addr = address == null ? "" : address.strip();
    validateAddress(c, addr);
    if (amount == null || amount.signum() <= 0 || amount.scale() > 2) {
      throw new BizException(400, "AMOUNT_INVALID", "金额必须大于 0、最多两位小数");
    }
    String rid = requestId == null ? "" : requestId.strip();
    if (rid.isEmpty() || rid.length() > 64) throw new BizException(400, "REQUEST_ID_INVALID", "请求编号必填（最多 64 个字符）");

    WithdrawalRepo.Row first = repo.byRequest(customerId, rid);
    if (first != null) {
      if (!first.chain().equals(c) || !first.address().equals(addr) || first.amount().compareTo(amount) != 0) {
        throw new BizException(409, FundTxService.REQUEST_ID_USED, "请求编号已用过");
      }
      return view(first);
    }
    // R-17-02 / AC-05-06：被限制出金时不建单、不冻结；同一请求编号已经建过单的照上面原样返回。
    if (!restrictions.canWithdraw(customerId)) {
      throw new BizException(409, "WITHDRAW_RESTRICTED", "暂不能出金，请联系客服");
    }
    Customers.Customer customer = customers.get(customerId);
    wallets.createBoth(customerId); // 老客户 / 注册流程已建，幂等；钱包不存在时冻结会 404

    // 单号、审批单号都在事务外取（技术方案 3.6；事务里取号会一个请求占两个连接）
    String txNo = docNo.next(DocNo.Type.WDR, ServerTime.serverDay(clock.instant()));
    String aprNo = approvals.allocateNo();
    String payload = payload(customer, c, addr, amount);
    String summary = customer.name() + " · " + amount.setScale(2).toPlainString() + " USDT · " + c;
    NewFundTx cmd = NewFundTx.of(FundTxType.WITHDRAW).customer(customerId).amount(amount).walletKind(Wallets.MAIN)
        .request("CUSTOMER", customerId, rid).actor(new Audit.Actor(Audit.ActorType.CUSTOMER, customerId, customer.name()))
        .source("PORTAL").to(c, addr).txNo(txNo);

    try {
      FundTx fund = tx.execute(s -> {
        FundTx f = funds.createInTx(cmd);
        wallet.freeze(customerId, Wallets.MAIN, amount, f.id());
        approvals.createWithNo(aprNo, WithdrawalApprovalHandler.TYPE, String.valueOf(f.id()), summary, payload,
            "CUSTOMER", customerId, customer.name(),
            new Audit.Actor(Audit.ActorType.CUSTOMER, customerId, customer.name()), "127.0.0.1");
        return f;
      });
      notifySubmitted(customerId, amount, customer, addr, c);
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
   * 每 5 分钟查询一轮（回调和查询走同一个函数）。只查 TopUP 已经给了付款编号、还在付款中 / 状态不明的单。
   * 返回这一轮真正推进了状态的笔数，给契约 C-3 和定时任务日志用。
   */
  @Override
  public int queryRound() {
    int changed = 0;
    for (Long id : repo.payoutCandidates(200)) {
      WithdrawalRepo.Row row = repo.byId(id);
      if (row == null || row.payoutNo() == null) continue;
      TopUpPayout.PayoutResponse r = topUp.queryWithdrawal(row.payoutNo());
      if (!r.ok()) continue;
      if (applyPayout(id, r.status(), r.txid(), r.reason())) changed++;
    }
    return changed;
  }

  /** 回调和查询的共同入口。返回 true = 这次推进了状态（用于查询计数）；幂等，重复调用不重复动钱。 */
  public boolean applyPayout(long id, String topUpStatus, String txid, String reason) {
    // 客户号在开事务之前读：事务里必须在拿到钱包行、出金单两把锁之前不做普通读，
    // 否则可重复读的快照会定在旧状态，后面 funds.transition 的条件更新会改 0 行（契约 C-4 偶发 409）。
    WithdrawalRepo.Row before = repo.byId(id);
    if (before == null) return false;
    return Boolean.TRUE.equals(tx.execute(s -> applyPayoutInTx(id, before.customerId(), topUpStatus, txid, reason)));
  }

  /** 按付款编号找回调和查询（回调只给 TopUP 的 withdrawal_no）。找不到返回 false，不抛给回调入口。 */
  public boolean applyPayoutByPayoutNo(String payoutNo, String topUpStatus, String txid, String reason) {
    WithdrawalRepo.Row row = repo.byPayoutNo(payoutNo);
    return row != null && applyPayout(row.id(), topUpStatus, txid, reason);
  }

  private boolean applyPayoutInTx(long id, long customerId, String topUpStatus, String txid, String reason) {
    // 锁顺序：钱包行 → 出金单 →（审批单由审批中心自己锁；这里不动审批单）。锁之前没有普通读。
    repo.lockWallet(customerId, Wallets.MAIN);
    WithdrawalRepo.Row row = repo.lockForUpdate(id);
    if (row == null) return false;
    if (DONE.equals(row.status())) return false;

    String s = topUpStatus == null ? "" : topUpStatus.strip().toLowerCase(Locale.ROOT);
    if ("completed".equals(s)) {
      // 先改状态再结算：并发 / 重复回调下只有一个事务能走到这里；结算失败整个事务回滚，状态也不会留下。
      funds.transition(id, FundTxStatus.DONE, Audit.Actor.system(), "TopUP 付款完成" + (reason == null ? "" : "：" + reason));
      if (txid != null && !txid.isBlank()) {
        jdbc.update("UPDATE fund_tx SET paid_raw=?, updated_at=? WHERE id=? AND type='WITHDRAW'",
            txid.strip(), ClockConfig.utc(clock), id);
      }
      wallet.settleFrozen(row.customerId(), Wallets.MAIN, row.amount(), id);
      notifyDone(row, txid);
      return true;
    }

    // B4-1：非完成状态一律不退款。rejected 可能是“审核拒绝”，但查询还可能显示仍在处理；先记状态不明，等下一轮查询。
    // failed / cancelled 的自动退款属于 B4-5，本块只记状态，不动冻结。
    if ("rejected".equals(s) || "failed".equals(s) || "cancelled".equals(s) || "canceled".equals(s)) {
      if (PAYING.equals(row.status())) {
        funds.transition(id, FundTxStatus.PAYOUT_UNKNOWN, Audit.Actor.system(), "TopUP 回调：" + s);
        return true;
      }
      return false;
    }
    // pending / approved / broadcast / reviewing / processing：还在处理，保持 / 回到付款中
    if (PAYOUT_UNKNOWN.equals(row.status())) {
      funds.transition(id, FundTxStatus.PAYING, Audit.Actor.system(), "TopUP 查询：仍在处理");
      return true;
    }
    return false;
  }

  /** 审批通过：原子认领成付款中；事务提交后同一线程发 TopUP（不能在事务里发 HTTP）。
   * 审批中心已经按「钱包行 → 出金单 → 审批单」锁好，这里不再加锁（同一事务里重锁更高层会被 LockOrder 报）。 */
  void approved(long id, long reviewerId, String reviewerName) {
    WithdrawalRepo.Row row = repo.byId(id);
    if (row == null) throw new BizException(404, "WITHDRAWAL_NOT_FOUND", "出金单不存在");
    if (!"PENDING".equals(row.status())) throw new BizException(409, "WITHDRAWAL_STATE", "这张出金单不在待审批状态");
    funds.transition(id, FundTxStatus.PAYING, Audit.Actor.staff(reviewerId, reviewerName), "出金审批通过，发 TopUP");
    afterCommit(() -> sendPayout(id));
  }

  void rejected(long id, long reviewerId, String reviewerName, String reason) {
    WithdrawalRepo.Row row = repo.byId(id);
    if (row == null || !"PENDING".equals(row.status())) return;
    // WalletOps.unfreeze 自己锁同一行钱包；审批中心在 lockSubject 里已经锁过它（RELOCK 登记的同一行重锁）
    wallet.unfreeze(row.customerId(), Wallets.MAIN, row.amount(), id);
    funds.transition(id, FundTxStatus.REJECTED, Audit.Actor.staff(reviewerId, reviewerName), "出金审批驳回：" + reason);
    notifyRejected(row, reason);
  }

  void withdrawn(long id) {
    WithdrawalRepo.Row row = repo.byId(id);
    if (row == null || !"PENDING".equals(row.status())) return;
    wallet.unfreeze(row.customerId(), Wallets.MAIN, row.amount(), id);
    funds.transition(id, FundTxStatus.WITHDRAWN, Audit.Actor.system(), "客户撤回出金");
  }

  /** 事务提交后在同一线程发；没有事务时直接发（测试 / 手工调用）。 */
  private static void afterCommit(Runnable r) {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override
        public void afterCommit() {
          r.run();
        }
      });
    } else {
      r.run();
    }
  }

  /**
   * 发 TopUP：merchant_ref 永远是出金单号（Q5 A），Idempotency-Key 是单号-第 n 次；已经拿到付款编号就不再发。
   * 200 以外、超时、连不上一律付款状态不明，不动钱（白名单和待付款细分在 B4-5）。
   */
  private void sendPayout(long id) {
    WithdrawalRepo.Row row = repo.byId(id);
    if (row == null || !PAYING.equals(row.status()) || row.payoutNo() != null) return;
    int attempt = row.payoutAttempt() == null ? 1 : row.payoutAttempt() + 1;
    TopUpPayout.PayoutResponse r;
    try {
      r = topUp.payout(row.chain(), row.address(), row.amount(), String.valueOf(row.customerId()), row.txNo(),
          row.txNo() + "-" + attempt);
    } catch (RuntimeException e) {
      log.warn("出金 {} 发 TopUP 抛异常，记付款状态不明", row.txNo(), e);
      markUnknown(id, attempt, "发送异常：" + e.getMessage());
      return;
    }
    if (r.ok() && r.withdrawalNo() != null) {
      tx.executeWithoutResult(s -> jdbc.update("UPDATE fund_tx SET payout_no=?, payout_attempt=?, sent_at_utc=?, updated_at=?"
          + " WHERE id=? AND type='WITHDRAW' AND status='PAYING' AND payout_no IS NULL",
          r.withdrawalNo(), attempt, ClockConfig.utc(clock), ClockConfig.utc(clock), id));
      return;
    }
    // duplicate_merchant_ref 带回了原付款编号：认它，之后由查询补状态（Q5 A 重发一直用原单号）
    if (r.withdrawalNo() != null) {
      tx.executeWithoutResult(s -> jdbc.update("UPDATE fund_tx SET payout_no=?, payout_attempt=?, sent_at_utc=?, updated_at=?"
          + " WHERE id=? AND type='WITHDRAW' AND status='PAYING' AND payout_no IS NULL",
          r.withdrawalNo(), attempt, ClockConfig.utc(clock), ClockConfig.utc(clock), id));
      return;
    }
    markUnknown(id, attempt, "TopUP HTTP " + r.httpStatus() + (r.errorCode() == null ? "" : " " + r.errorCode()));
  }

  private void markUnknown(long id, int attempt, String reason) {
    try {
      tx.executeWithoutResult(s -> {
        jdbc.update("UPDATE fund_tx SET payout_attempt=?, sent_at_utc=?, unknown_at_utc=?, status='PAYOUT_UNKNOWN', updated_at=?"
            + " WHERE id=? AND type='WITHDRAW' AND status='PAYING'", attempt, ClockConfig.utc(clock), ClockConfig.utc(clock),
            ClockConfig.utc(clock), id);
        jdbc.update("UPDATE fund_tx SET reason=? WHERE id=? AND type='WITHDRAW'", trim(reason, 500), id);
      });
    } catch (RuntimeException e) {
      log.error("出金 {} 记付款状态不明失败", id, e);
    }
  }

  private void notifyDone(WithdrawalRepo.Row row, String txid) {
    try {
      Customers.Customer c = customers.get(row.customerId());
      customers.addNotice(row.customerId(), "E-14", "出金已完成", "Withdrawal completed",
          "你申请的 " + money(row.amount()) + " USDT 已付款完成，收款地址 " + mask(row.address()) + "。交易哈希："
              + (txid == null ? "—" : txid),
          "Your withdrawal of " + money(row.amount()) + " USDT has been paid to " + mask(row.address())
              + ". Transaction hash: " + (txid == null ? "—" : txid));
      mailer.send(TemplateKey.CUST_WITHDRAW_COMPLETED, c.email(),
          MailVars.of().put("amount", money(row.amount())).put("chain", row.chain()).put("addressMasked", mask(row.address())));
    } catch (RuntimeException e) {
      log.warn("出金完成通知失败 customer={}", row.customerId(), e);
    }
  }

  private void notifySubmitted(long customerId, BigDecimal amount, Customers.Customer customer, String address, String chain) {
    try {
      customers.addNotice(customerId, "E-14", "出金申请已提交", "Withdrawal submitted",
          "你提交了 " + money(amount) + " USDT 的出金申请（收款地址 " + mask(address) + "），等待审核。",
          "Your withdrawal of " + money(amount) + " USDT to " + mask(address) + " was submitted and is waiting for review.");
      mailer.send(TemplateKey.CUST_WITHDRAW_SUBMITTED, customer.email(), MailVars.of().put("amount", money(amount)));
    } catch (RuntimeException e) {
      log.warn("出金提交通知失败 customer={}", customerId, e);
    }
  }

  private static String mask(String address) {
    if (address == null || address.length() <= 12) return address == null ? "—" : address;
    return address.substring(0, 6) + "…" + address.substring(address.length() - 4);
  }

  private void notifyRejected(WithdrawalRepo.Row row, String reason) {
    try {
      String why = reason == null ? "请联系客服" : reason;
      customers.addNotice(row.customerId(), "E-14", "出金未通过", "Withdrawal rejected",
          "你的出金申请未通过：" + why + "。冻结金额已退回钱包。",
          "Your withdrawal was rejected: " + (reason == null ? "please contact support" : reason) + ". The frozen amount has been returned to your wallet.");
      Customers.Customer c = customers.get(row.customerId());
      mailer.send(TemplateKey.CUST_WITHDRAW_REJECTED, c.email(), MailVars.of()
          .put("amount", money(row.amount())).put("reason", why, reason == null ? "please contact support" : reason));
    } catch (RuntimeException e) {
      log.warn("出金驳回通知失败 customer={}", row.customerId(), e);
    }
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
      case "TRC20" -> address.matches("T[1-9A-HJ-NP-Za-km-z]{33}");
      case "ERC20", "BSC" -> address.matches("0x[0-9a-fA-F]{40}");
      default -> false;
    };
    if (!ok) throw new BizException(400, "ADDRESS_INVALID", "收款地址格式不对");
  }

  private String payload(Customers.Customer customer, String chain, String address, BigDecimal amount) {
    Map<String, Object> m = new LinkedHashMap<>();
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
    return m;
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
    Paging p = Paging.of(size, after);
    DataScope.Clause scope = ctx.dataScope().clause("c.sales_id", ctx.staffId(), null);
    StringBuilder where = new StringBuilder(scope.sql());
    List<Object> args = new ArrayList<>(scope.args());
    if (status != null && !status.isBlank()) {
      where.append(" AND f.status=?"); args.add(status.strip().toUpperCase(Locale.ROOT));
    }
    if (chain != null && !chain.isBlank()) {
      where.append(" AND f.to_chain=?"); args.add(chain.strip().toUpperCase(Locale.ROOT));
    }
    Long total = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx f JOIN customer c ON c.id=f.customer_id"
        + " WHERE f.type='WITHDRAW' AND " + where, Long.class, args.toArray());
    List<Object> pageArgs = new ArrayList<>(args);
    String keyset = p.keyset(CURSOR, false, pageArgs);
    pageArgs.add(p.fetch());
    List<Map<String, Object>> items = jdbc.query("SELECT f.*, c.customer_no, c.name AS customer_name FROM fund_tx f"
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
          m.put("address", rs.getString("to_address"));
          m.put("payoutNo", rs.getString("payout_no"));
          m.put("txHash", rs.getString("paid_raw"));
          m.put("requestId", rs.getString("request_id"));
          m.put("createdAt", rs.getObject("created_at", LocalDateTime.class));
          m.put("sentAt", rs.getObject("sent_at_utc", LocalDateTime.class));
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
    return new Paging.Page<>(items, total == null ? 0 : total, p.size(), next, Map.of());
  }

  /** 后台出金详情：出金单 + 审批单（风险标记在 payload 里）+ 五项风险提示。 */
  public Map<String, Object> adminDetail(long id, AdminContext ctx) {
    DataScope.Clause check = ctx.dataScope().clause("c.sales_id", ctx.staffId(), null);
    Long visible = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx f JOIN customer c ON c.id=f.customer_id"
        + " WHERE f.id=? AND f.type='WITHDRAW' AND " + check.sql(), Long.class, appendArgs(check.args(), id));
    if (visible == null || visible == 0) throw new BizException(404, "WITHDRAWAL_NOT_FOUND", "出金单不存在");
    WithdrawalRepo.Row row = repo.byId(id);
    if (row == null) throw new BizException(404, "WITHDRAWAL_NOT_FOUND", "出金单不存在");
    Map<String, Object> out = adminRow(row);
    List<Map<String, Object>> approvals = jdbc.queryForList("SELECT id, approval_no, status, summary, payload_json, deadline_at_utc"
        + " FROM approval WHERE type='WITHDRAW' AND ref_id=? ORDER BY id DESC LIMIT 1", String.valueOf(id));
    if (!approvals.isEmpty()) {
      Map<String, Object> a = new LinkedHashMap<>(approvals.get(0));
      out.put("approval", a);
      try {
        String payload = (String) a.get("payload_json");
        if (payload != null) out.put("riskFlags", JSON.readTree(payload).path("riskFlags"));
      } catch (RuntimeException ignore) {
        out.put("riskFlags", List.of());
      }
    }
    out.put("customer", customers.get(row.customerId()));
    out.put("riskHints", List.of("首次出金", "新地址", "大额", "有欠款", "地址与历史不同"));
    return out;
  }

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
