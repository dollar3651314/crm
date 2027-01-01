package app.crm.funds.transfer;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalCenter;
import app.crm.approval.api.Reviewer;
import app.crm.common.audit.Audit;
import app.crm.common.audit.AuditQuery;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.customer.api.Customers;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxStatus;
import app.crm.funds.api.FundTxType;
import app.crm.funds.api.WalletOps;
import app.crm.mtsync.api.MtGatewayClient;
import app.crm.recon.api.ReconDiffs;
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
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * MT5 同单号多笔选一笔记完成（资金第 4 条，Amos 01-01 定；crm-batch-b#1）。
 *
 * <p>主流程：划转单因为 MT5 上同一 {@code CRM#单号} 有两笔及以上余额成交转了待人工（{@link SameNoDeals#DUP_REASON}）→ 财务（ZJ-04）在划转详情里
 * 看 MT5 现在查到的那几笔、选金额对得上的一笔提交（{@link #pick}，建一张 {@link TransferDupPickApprovalHandler#TYPE} 审批单）→
 * 另一位有 ZJ-04 的同事在审批中心通过（{@link #approved}）：按选中的那笔记完成（钱包结算和"标完成"一样），其余几笔每笔记一条
 * {@link ReconDiffs#MT5_DUP_DEAL} 对账差异，<b>不自动退款</b>。驳回 / 撤回：单子照旧待人工，可以重新选。
 * 管理员（超管）自己提交、自己通过（审批中心的"管理员单人完成"，Amos 12-23），不另开直通路径。
 *
 * <p>防重：一张资金单同时只能有一个待复核的选择（{@code transfer_dup_pick.pending_key} 唯一，提交时先锁客户行、资金单行）；
 * 通过时锁住资金单再看还是不是待人工、原因还是不是多笔——别人先"标完成 / 标失败"了，通过回 409、什么都不动；待复核期间"标完成 / 标失败"回 409
 * （{@link TransferService#markDone} / {@link TransferService#markFailed} 里查 {@link #pendingLocked}）。
 * 锁顺序：客户行 → 资金单 → 同单号选笔 → 钱包 → 审批单（LockOrder 登记）。
 */
@Service
public class TransferDupPickService {
  static final String API_PICK = "POST /api/admin/funds/transfers/{id}/pick-deal";
  static final String API_DEALS = "GET /api/admin/funds/transfers/{id}/same-no-deals";
  static final String PENDING = "PENDING";
  static final String APPROVED = "APPROVED";
  static final String REJECTED = "REJECTED";
  static final String WITHDRAWN = "WITHDRAWN";
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final JdbcTemplate jdbc;
  private final TransferService transfers;
  private final FundTxService funds;
  private final WalletOps wallets;
  private final MtGatewayClient gateway;
  private final Customers customers;
  private final ApprovalCenter approvals;
  private final ReconDiffs diffs;
  private final Audit audit;
  private final Clock clock;
  private final TransactionTemplate tx;

  public TransferDupPickService(JdbcTemplate jdbc, TransferService transfers, FundTxService funds, WalletOps wallets, MtGatewayClient gateway,
      Customers customers, @org.springframework.context.annotation.Lazy ApprovalCenter approvals, ReconDiffs diffs, Audit audit, Clock clock,
      PlatformTransactionManager txm) {
    this.jdbc = jdbc;
    this.transfers = transfers;
    this.funds = funds;
    this.wallets = wallets;
    this.gateway = gateway;
    this.customers = customers;
    this.approvals = approvals;
    this.diffs = diffs;
    this.audit = audit;
    this.clock = clock;
    this.tx = new TransactionTemplate(txm);
  }

  // ------------------------------------------------------------------ 看、提交

  /** 划转详情里"选一笔"弹窗用：MT5 现在按单号查到的余额类成交，每笔标出金额对不对得上；有待复核的选择一并给出 */
  public Map<String, Object> deals(AdminContext ctx, long id) {
    transfers.checkVisible(ctx, id, API_DEALS);
    FundTx f = dupManual(funds.byId(id));
    SameNoDeals scan = scan(f);
    List<Map<String, Object>> rows = new ArrayList<>();
    for (Map<String, Object> d : scan.balance()) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("ticket", String.valueOf(SameNoDeals.value(d, "ticket")));
      m.put("profit", String.valueOf(SameNoDeals.value(d, "profit")));
      m.put("matches", TransferService.matches(f, d));
      rows.add(m);
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("id", id);
    out.put("txNo", f.txNo());
    out.put("amount", f.amount().setScale(2, RoundingMode.HALF_UP).toPlainString());
    out.put("duplicate", scan.kind() == SameNoDeals.Kind.DUPLICATE);
    out.put("deals", rows);
    List<String> pending = jdbc.queryForList("SELECT approval_no FROM transfer_dup_pick WHERE pending_key=?", String.class, id);
    out.put("pendingApprovalNo", pending.isEmpty() ? null : pending.get(0));
    return out;
  }

  /**
   * 财务选一笔提交复核（ZJ-04）。先判数据范围（范围外和不存在同一个 404），再判单子（不是待人工的多笔 409，不查 MT5），
   * 再在事务外按单号查 MT5：现在还得是多笔、选的那笔在里面、金额对得上；最后一个事务里锁客户行、资金单行，再看一遍状态，插待复核的选择、建审批单、写审计。
   */
  public Map<String, Object> pick(AdminContext ctx, long id, String ticket, String reason) {
    String why = TransferService.requireReason(reason);
    String t = ticket == null ? "" : ticket.strip();
    if (t.isEmpty() || t.length() > 32) throw new BizException(400, "TICKET_REQUIRED", "请选一笔 MT5 成交");
    transfers.checkVisible(ctx, id, API_PICK);
    FundTx f = dupManual(funds.byId(id));
    SameNoDeals scan = scan(f);
    if (scan.kind() != SameNoDeals.Kind.DUPLICATE) {
      throw new BizException(409, "NOT_DUP_NOW", "MT5 上现在按单号查到的不是多笔，请刷新后按实际情况处理");
    }
    Map<String, Object> chosen = null;
    List<Map<String, Object>> others = new ArrayList<>();
    for (Map<String, Object> d : scan.balance()) {
      String dt = String.valueOf(SameNoDeals.value(d, "ticket"));
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("ticket", dt);
      m.put("profit", String.valueOf(SameNoDeals.value(d, "profit")));
      if (chosen == null && dt.equals(t)) chosen = d;
      else others.add(m);
    }
    if (chosen == null) throw new BizException(409, "TICKET_NOT_FOUND", "选的这笔不在 MT5 按单号查到的成交里，请刷新");
    if (!TransferService.matches(f, chosen)) throw new BizException(409, "TICKET_AMOUNT", "选的这笔金额和单子对不上，只能选金额对得上的一笔");
    String othersJson = JSON.writeValueAsString(others);
    String aprNo = approvals.allocateNo();
    String summary = cut("同单号多笔选一笔记完成 " + f.txNo() + " · 选成交 " + t + " · 其余 " + others.size() + " 笔转对账差异", 200);
    Long cid = f.customerId();
    LocalDateTime now = ClockConfig.utc(clock);
    Audit.Actor actor = Audit.Actor.staff(ctx.staffId(), ctx.name());
    tx.executeWithoutResult(s -> {
      customers.lockForUpdate(cid);
      FundTx locked = transfers.lock(id);
      dupManual(locked);
      long pickId;
      try {
        jdbc.update("INSERT INTO transfer_dup_pick (fund_tx_id, ticket, others_json, reason, approval_no, status, pending_key, picked_by, picked_by_name, created_at)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", id, t, othersJson, why, aprNo, PENDING, id, ctx.staffId(), cut(ctx.name(), 64), now);
      } catch (DuplicateKeyException e) {
        throw pendingExists();
      }
      pickId = jdbc.queryForObject("SELECT id FROM transfer_dup_pick WHERE pending_key=?", Long.class, id);
      String payload = JSON.writeValueAsString(Map.of("customerId", cid, "fundTxId", id, "ticket", t));
      approvals.createWithNo(aprNo, TransferDupPickApprovalHandler.TYPE, String.valueOf(pickId), summary, payload, Approval.BY_STAFF, ctx.staffId(), ctx.name(),
          actor, ctx.ip());
      Map<String, Object> after = new LinkedHashMap<>();
      after.put("ticket", t);
      after.put("others", others);
      after.put("approvalNo", aprNo);
      audit.write(new Audit.Entry(actor, AuditQuery.FUNDS, "fund_tx", String.valueOf(id), "提交同单号多笔选一笔记完成", Map.of("status", locked.status().name()),
          after, Map.of("reason", why), ctx.ip(), why, true));
    });
    return Map.of("id", id, "status", FundTxStatus.MANUAL.name(), "approvalNo", aprNo);
  }

  // ------------------------------------------------------------------ 审批中心回调（TransferDupPickApprovalHandler）

  /** 审批中心锁业务单：客户行 → 资金单 → 选笔行 → 这位客户的主钱包（通过时结算要锁钱包，要排在审批单之前） */
  Subject lockSubject(long pickId, long customerId, long fundTxId) {
    customers.lockForUpdate(customerId);
    FundTx f = transfers.lock(fundTxId);
    if (f == null || f.customerId() != customerId) throw new IllegalStateException("选笔审批单的资金单、客户对不上");
    List<Pick> picks = jdbc.query("SELECT p.id, p.fund_tx_id, p.ticket, p.others_json, p.reason, p.status FROM transfer_dup_pick p WHERE p.id=? FOR UPDATE OF p",
        (rs, i) -> new Pick(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6)), pickId);
    if (picks.isEmpty() || picks.get(0).fundTxId() != fundTxId) throw new IllegalStateException("选笔审批单对应的选择不存在");
    List<Long> w = jdbc.query("SELECT w.id FROM wallet w WHERE w.customer_id=? AND w.kind='MAIN' FOR UPDATE OF w", (rs, i) -> rs.getLong(1), customerId);
    if (w.isEmpty()) throw new BizException(404, "WALLET_NOT_FOUND", "钱包不存在");
    return new Subject(f, picks.get(0));
  }

  /** 复核通过：还是待人工的多笔才按选中的那笔记完成（钱包和"标完成"一样结算），其余每笔记一条对账差异；选择改已通过 */
  void approved(Subject s, Reviewer by, String approvalNo) {
    FundTx f = s.fund();
    Pick p = s.pick();
    if (!PENDING.equals(p.status())) throw new BizException(409, "STATE_CHANGED", "这次选择已经不在待复核，请刷新");
    if (f.status() != FundTxStatus.MANUAL || f.reason() == null || !f.reason().startsWith(SameNoDeals.DUP_REASON)) {
      throw new BizException(409, "NOT_DUP", "这张划转单已经不是 MT5 同单号多笔的待人工单（可能已被标完成 / 标失败），请驳回这次选择");
    }
    WalletOps.State state = null;
    if (f.type() == FundTxType.WALLET_TO_MT5) state = wallets.settleFrozen(f.customerId(), "MAIN", f.amount(), f.id());
    else if (f.type() == FundTxType.MT5_TO_WALLET) state = wallets.credit(f.customerId(), "MAIN", f.amount(), f.id());
    Audit.Actor actor = Audit.Actor.staff(by.staffId(), by.name());
    String why = cut("MT5 同单号多笔，按成交 " + p.ticket() + " 记完成（审批单 " + approvalNo + "）", 500);
    funds.transitionLocked(f, FundTxStatus.DONE, actor, why);
    LocalDateTime now = ClockConfig.utc(clock);
    jdbc.update("UPDATE fund_tx SET mt5_deal=?, updated_at=? WHERE id=?", p.ticket(), now, f.id());
    int n = jdbc.update("UPDATE transfer_dup_pick SET status=?, pending_key=NULL, decided_by=?, decided_at=? WHERE id=? AND status=?",
        APPROVED, by.staffId(), now, p.id(), PENDING);
    if (n != 1) throw new BizException(409, "STATE_CHANGED", "这次选择已经不在待复核，请刷新");
    int sign = f.type() == FundTxType.WALLET_TO_MT5 ? 1 : -1;
    java.time.LocalDate day = ServerTime.serverDay(clock.instant());
    List<String> recorded = new ArrayList<>();
    for (JsonNode o : JSON.readTree(p.othersJson())) {
      String ticket = o.path("ticket").asString();
      String raw = o.path("profit").asString();
      BigDecimal amount = null;
      try {
        amount = new BigDecimal(raw).multiply(BigDecimal.valueOf(sign)).setScale(2, RoundingMode.HALF_UP);
      } catch (NumberFormatException e) {
        // MT5 金额原文解析不了：金额留空，原文照记
      }
      diffs.record(new ReconDiffs.NewDiff(day, ReconDiffs.PARTY_MT5, ReconDiffs.MT5_DUP_DEAL, ticket, f.customerId(), f.id(), null, amount, cut(raw, 64),
          cut("CRM#" + f.txNo() + " 在 MT5 有多笔同单号成交，已按成交 " + p.ticket() + " 记完成（审批单 " + approvalNo + "）；这一笔 " + ticket + " 金额 " + raw
              + " 没有对应的 crm 单，不自动退款，请人工核实处理（例如在 MT5 后台冲回）后标已处理", 500), f.login(), null, null));
      recorded.add(ticket);
    }
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("status", FundTxStatus.DONE.name());
    after.put("mt5Deal", p.ticket());
    after.put("approvalNo", approvalNo);
    after.put("diffDeals", recorded);
    audit.write(new Audit.Entry(actor, AuditQuery.FUNDS, "fund_tx", String.valueOf(f.id()), "同单号多笔选一笔记完成", Map.of("status", f.status().name()), after,
        Map.of("pickedReason", p.reason()), by.ip(), why, true));
    transfers.notifySuccess(f, state);
  }

  /** 驳回 / 撤回：选择结束，资金单不动（照旧待人工，可以重新选） */
  void closed(Subject s, String status, Long by) {
    jdbc.update("UPDATE transfer_dup_pick SET status=?, pending_key=NULL, decided_by=?, decided_at=? WHERE id=? AND status=?",
        status, by, ClockConfig.utc(clock), s.pick().id(), PENDING);
  }

  /** 这张资金单有没有待复核的选择（调用方已锁资金单行；加锁读，「同单号选笔」层） */
  static boolean pendingLocked(JdbcTemplate jdbc, long fundTxId) {
    return !jdbc.queryForList("SELECT p.id FROM transfer_dup_pick p WHERE p.pending_key=? FOR SHARE OF p", Long.class, fundTxId).isEmpty();
  }

  static BizException pendingExists() {
    return new BizException(409, "PICK_PENDING", "这张单已经有一个待复核的选择，请等复核结束（或撤回）后再处理");
  }

  // ------------------------------------------------------------------ 工具

  /** 钱包 ↔ MT5 的待人工单、原因是 MT5 同单号多笔；不是的 409（互转子单不在这里：遗留） */
  private static FundTx dupManual(FundTx f) {
    if (f == null) throw new BizException(404, FundTxService.FUND_TX_NOT_FOUND, "资金单不存在");
    if (f.type() != FundTxType.WALLET_TO_MT5 && f.type() != FundTxType.MT5_TO_WALLET) {
      throw new BizException(409, "NOT_SUPPORTED", "只有钱包 ↔ MT5 的划转单能选一笔记完成");
    }
    if (f.status() != FundTxStatus.MANUAL || f.reason() == null || !f.reason().startsWith(SameNoDeals.DUP_REASON)) {
      throw new BizException(409, "NOT_DUP", "只有因 MT5 同单号多笔转待人工的单能选一笔记完成");
    }
    return f;
  }

  /** 和"不明再查"同一个口径按单号查 MT5（发出前 10 分钟到现在）；查询失败照网关的错误抛出 */
  private SameNoDeals scan(FundTx f) {
    if (f.sentAtUtc() == null) throw new BizException(409, "NOT_SENT", "这张单没有发出过，MT5 上不会有成交");
    Instant from = f.sentAtUtc().toInstant(ZoneOffset.UTC).minusSeconds(600);
    List<Map<String, Object>> deals = gateway.findBalanceDeals(f.login(), app.crm.common.docno.DocNo.mt5Comment(f.txNo()), from, clock.instant());
    return SameNoDeals.of(deals, d -> TransferService.matches(f, d));
  }

  private static String cut(String s, int max) {
    if (s == null) return "";
    return s.codePointCount(0, s.length()) > max ? s.substring(0, s.offsetByCodePoints(0, max)) : s;
  }

  record Pick(long id, long fundTxId, String ticket, String othersJson, String reason, String status) {}

  record Subject(FundTx fund, Pick pick) {}
}
