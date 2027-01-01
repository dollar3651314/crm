package app.crm.funds.withdraw;

import app.crm.admin.api.AdminContext;
import app.crm.common.audit.Audit;
import app.crm.common.audit.AuditQuery;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.common.web.DataScope;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxStatus;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import app.crm.payment.api.PayoutCallbacks;
import app.crm.restore.api.RestoreGate;
import app.crm.sales.api.PerfEvents;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第 7 批 B7-3：资金管理 › 恢复核对（R-43-02、R-43-03；技术方案 8.7 续第 5 条、08-权限与审计-3；原型"恢复核对"标签）。
 *
 * <p><b>列什么</b>（restore_state 有一行才有这页）：
 * <ul>
 *   <li>待财务确认的出金（{@code PENDING_FIN_CONFIRM}）：恢复前状态、最后一次发出时刻、恢复命令时刻、门槛（两者晚的 + 24 小时）、
 *       恢复后收到的 TopUP 回调（只记录，R-43-02）、已下的结论；</li>
 *   <li>恢复后标了待核对（{@code restore_check = PENDING_CHECK}）的审批中出金 / 调账、划转 / 互转子单（含钱包 → MT5 已失败、钱还冻着的）；</li>
 *   <li>恢复期间审批通过、已通过·等执行（{@code APPROVED_WAITING}）的调账 / 提佣。</li>
 * </ul>
 * <p><b>出金三种结论</b>（每种都要 TopUP 记录号或截图文件名 + 核对时刻；审计记高危"核对结论"，经办人是员工）：
 * 已付 → 已完成（结算冻结、记交易哈希）；终态失败 / 审核拒绝 → 退回钱包（解冻，不再发）；查不到 → 标再发（核对时刻早于门槛拒绝；
 * 回待付款，挂起原因不动——原来挂起的仍是挂起；restore_check 留着，确认后 B7-4 发）。TopUP 还在审核中不给下结论。
 * 其他几类只能"标已核对"（记一行，不改单；建调账走调账页）。出金结论和已核对分开记（kind），按恢复轮次（restore_at_utc）各记一次：
 * 审批中先标已核对、恢复期间再审批通过的单还能下出金结论；再恢复一次可以重新核对。终态失败要退回钱包，先过 refund() 同样的两道拦截
 * （查回金额 / 地址对不上、对账发现 TopUP 已付差异未处理），命中 409 并在页上写原因。标了再发的单回待付款、restore_check 留着，
 * 现有自动重发（{@code resendRound}）不捡，等 B7-4 确认后按顺序发。
 *
 * <p><b>锁</b>：和出金别的人工出口（财务退回钱包）同一顺序——钱包行 → 出金单（{@code WithdrawalRepo#lockForUpdate}，LockOrder.SITES「出金单」），
 * 锁后再判状态，不是待财务确认就 409"状态已变化"；改状态走 {@code FundTxService.transition}（带原状态条件的 UPDATE）。
 * 任务书写的"事务第一句就是带状态条件的 UPDATE fund_tx"没照做：已付要结算、终态失败要解冻，WalletOps 自己再锁钱包行，
 * 先改出金单再锁钱包就和回调（钱包 → 出金单）反向、并发会死锁（问题索引"死锁案例第 8 次"）。两个财务同时下结论只有一个成功（并发用例）。
 */
@Service
public class RestoreCheckService {
  public static final String PAID = "PAID";
  public static final String FAILED = "FAILED";
  public static final String RESEND = "RESEND";
  public static final String CHECKED = "CHECKED";
  /** 核对记录的两类：出金结论（PAID / FAILED / RESEND）和已核对，分开记、分开数（#157 审查 🔴1） */
  static final String KIND_PAYOUT = "PAYOUT";
  static final String KIND_CHECKED = "CHECKED";
  static final Duration WAIT = Duration.ofHours(24);
  static final String TRANSFER_TYPES = "('WALLET_TO_MT5','MT5_TO_WALLET','TRANSFER_CHILD')";

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final RestoreGate restore;
  private final WithdrawalRepo repo;
  private final WithdrawalPayoutService payouts;
  private final FundTxService funds;
  private final WalletOps wallet;
  private final PerfEvents perf;
  private final PayoutCallbacks callbacks;
  private final Audit audit;

  private final app.crm.customer.api.Customers customers;

  public RestoreCheckService(JdbcTemplate jdbc, TransactionTemplate tx, Clock clock, RestoreGate restore, WithdrawalRepo repo,
      WithdrawalPayoutService payouts, FundTxService funds, WalletOps wallet, PerfEvents perf, PayoutCallbacks callbacks, Audit audit,
      app.crm.customer.api.Customers customers) {
    this.customers = customers;
    this.jdbc = jdbc;
    this.tx = tx;
    this.clock = clock;
    this.restore = restore;
    this.repo = repo;
    this.payouts = payouts;
    this.funds = funds;
    this.wallet = wallet;
    this.perf = perf;
    this.callbacks = callbacks;
    this.audit = audit;
  }

  /** 核对页一次取全（单子量 = 恢复那一刻的在途单，不分页） */
  public Map<String, Object> page(AdminContext ctx) {
    Map<String, Object> out = new LinkedHashMap<>();
    RestoreGate.State s = restore.state().orElse(null);
    out.put("present", s != null);
    if (s == null) return out;
    LocalDateTime now = ClockConfig.utc(clock);
    out.put("pending", s.pending());
    out.put("restoredAt", wall(s.restoredAtUtc()));
    out.put("restorePoint", wall(s.restorePointUtc()));
    out.put("serverNow", wall(now));
    LocalDateTime round = round(s);
    DataScope.Clause scope = ctx.scope("c.sales_id");

    List<Object> wArgs = new ArrayList<>(scope.args());
    wArgs.add(Timestamp.valueOf(round));
    List<Map<String, Object>> withdrawals = jdbc.query("SELECT f.id, f.tx_no, f.status, f.amount, f.to_chain, f.to_address, f.payout_no,"
        + " f.payout_state, f.payout_mismatch, f.customer_id, f.sent_at_utc, f.restore_prev_status, c.customer_no, c.name AS customer_name"
        + " FROM fund_tx f LEFT JOIN customer c ON c.id=f.customer_id"
        + " WHERE f.type='WITHDRAW' AND " + scope.sql()
        + " AND (f.status='PENDING_FIN_CONFIRM' OR EXISTS (SELECT 1 FROM restore_payout_check k WHERE k.fund_tx_id=f.id AND k.kind='PAYOUT' AND k.restore_at_utc=?))"
        + " ORDER BY f.id", (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong("id"));
          m.put("txNo", rs.getString("tx_no"));
          m.put("customerNo", rs.getString("customer_no"));
          m.put("customerName", rs.getString("customer_name"));
          m.put("amount", rs.getBigDecimal("amount").setScale(2).toPlainString());
          m.put("chain", rs.getString("to_chain"));
          m.put("addressMasked", WithdrawalPayoutService.mask(rs.getString("to_address")));
          m.put("status", rs.getString("status"));
          m.put("prevStatus", rs.getString("restore_prev_status"));
          m.put("payoutNo", rs.getString("payout_no"));
          m.put("payoutState", rs.getString("payout_state"));
          LocalDateTime sent = rs.getObject("sent_at_utc", LocalDateTime.class);
          LocalDateTime gate = gateAt(sent, s.restoredAtUtc());
          m.put("lastSentAt", wall(sent));
          m.put("gateAt", wall(gate));
          m.put("canResend", !now.isBefore(gate));
          // #157 审查 🔴2：终态失败（退回钱包）同 refund() 的两道拦截，命中就在页上写原因
          // #327 审查 crm-review#57 🟡4：另回原因码和对账差异号，前端按码翻译（英文界面不显示后端中文）；failedBlockedReason 照旧是中文原话
          WithdrawalPayoutService.RefundBlock block = payouts.topUpRefundBlockInfo(rs.getBoolean("payout_mismatch"), rs.getLong("customer_id"), rs.getString("tx_no"));
          m.put("failedBlockedReason", block == null ? null : block.reason());
          m.put("failedBlockedCode", block == null ? null : block.code().name());
          m.put("failedBlockedDiff", block == null ? null : block.diff());
          return m;
        }, wArgs.toArray());
    List<Long> ids = withdrawals.stream().map(m -> (Long) m.get("id")).toList();
    Map<Long, List<PayoutCallbacks.Callback>> cbs = callbacks.since(ids, s.restoredAtUtc());
    Map<Long, Map<String, Object>> checks = checks(ids, KIND_PAYOUT, round);
    for (Map<String, Object> m : withdrawals) {
      long id = (Long) m.get("id");
      List<Map<String, Object>> list = new ArrayList<>();
      for (PayoutCallbacks.Callback c : cbs.getOrDefault(id, List.of())) {
        Map<String, Object> cm = new LinkedHashMap<>();
        cm.put("at", wall(c.receivedAtUtc()));
        cm.put("status", c.status());
        cm.put("txid", c.txid());
        cm.put("reason", app.crm.common.text.WalletMask.mask(c.reason())); // LB-11（crm-scope-fix#3）
        cm.put("held", "RESTORE_HELD".equals(c.handleResult()));
        list.add(cm);
      }
      m.put("callbacks", list);
      m.put("reviewing", reviewing((String) m.get("payoutState"), cbs.getOrDefault(id, List.of())));
      m.put("suspendReasons", "PENDING_FIN_CONFIRM".equals(m.get("status")) || "WAIT_PAYMENT".equals(m.get("status")) ? payouts.activeReasons(id) : List.of());
      m.put("check", checks.get(id));
    }
    out.put("withdrawals", withdrawals);

    List<Map<String, Object>> others = others(scope, "(f.restore_check='PENDING_CHECK' AND ((f.type='WITHDRAW' AND f.status='PENDING')"
        + " OR f.type='ADJUSTMENT' OR f.type IN " + TRANSFER_TYPES + "))", round);
    List<Map<String, Object>> waiting = others(scope, "f.status='APPROVED_WAITING'", round);
    out.put("marked", others);
    out.put("waiting", waiting);
    out.put("counts", Map.of("withdrawals", counts(withdrawals), "marked", counts(others), "waiting", counts(waiting)));
    return out;
  }

  private List<Map<String, Object>> others(DataScope.Clause scope, String cond, LocalDateTime round) {
    List<Object> args = new ArrayList<>(scope.args());
    List<Map<String, Object>> rows = jdbc.query("SELECT f.id, f.tx_no, f.type, f.status, f.amount, f.created_at, f.unfrozen_at_utc,"
        + " c.customer_no, c.name AS customer_name FROM fund_tx f LEFT JOIN customer c ON c.id=f.customer_id"
        + " WHERE " + cond + " AND " + scope.sql() + " ORDER BY f.type, f.id", (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong("id"));
          m.put("txNo", rs.getString("tx_no"));
          m.put("type", rs.getString("type"));
          m.put("status", rs.getString("status"));
          m.put("frozenFailed", "FAILED".equals(rs.getString("status")) && rs.getObject("unfrozen_at_utc") == null);
          m.put("customerNo", rs.getString("customer_no"));
          m.put("customerName", rs.getString("customer_name"));
          m.put("amount", rs.getBigDecimal("amount").setScale(2).toPlainString());
          m.put("createdAt", wall(rs.getObject("created_at", LocalDateTime.class)));
          return m;
        }, args.toArray());
    Map<Long, Map<String, Object>> checks = checks(rows.stream().map(m -> (Long) m.get("id")).toList(), KIND_CHECKED, round);
    for (Map<String, Object> m : rows) m.put("check", checks.get((Long) m.get("id")));
    return rows;
  }

  /** 这一轮恢复里某一类的核对记录（kind = PAYOUT 出金结论 / CHECKED 已核对） */
  private Map<Long, Map<String, Object>> checks(List<Long> ids, String kind, LocalDateTime round) {
    Map<Long, Map<String, Object>> out = new LinkedHashMap<>();
    if (ids.isEmpty()) return out;
    List<Object> args = new ArrayList<>(ids);
    args.add(kind);
    args.add(Timestamp.valueOf(round));
    String in = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
    jdbc.query("SELECT fund_tx_id, verdict, topup_ref, tx_hash, note, prev_status, checked_at_utc, gate_at_utc, staff_name, created_at"
        + " FROM restore_payout_check WHERE fund_tx_id IN (" + in + ") AND kind=? AND restore_at_utc=?", rs -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("verdict", rs.getString("verdict"));
          m.put("topupRef", app.crm.common.text.WalletMask.mask(rs.getString("topup_ref"))); // LB-11（crm-scope-fix#3）
          m.put("txHash", rs.getString("tx_hash"));
          m.put("note", app.crm.common.text.WalletMask.mask(rs.getString("note"))); // LB-11（crm-scope-fix#3）
          m.put("prevStatus", rs.getString("prev_status"));
          m.put("checkedAt", wall(rs.getObject("checked_at_utc", LocalDateTime.class)));
          m.put("staffName", rs.getString("staff_name"));
          m.put("at", wall(rs.getObject("created_at", LocalDateTime.class)));
          out.put(rs.getLong("fund_tx_id"), m);
        }, args.toArray());
    return out;
  }

  private static Map<String, Object> counts(List<Map<String, Object>> rows) {
    long done = rows.stream().filter(m -> m.get("check") != null).count();
    return Map.of("total", rows.size(), "checked", done);
  }

  /** 核对轮次：这一次恢复命令的时刻（再恢复一次就是新的一轮，同一张单可以重新核对；#157 审查 🟡1） */
  private static LocalDateTime round(RestoreGate.State s) {
    if (s.restoredAtUtc() == null) throw new BizException(409, "RESTORE_NONE", "没有恢复数据记录，不用核对");
    return s.restoredAtUtc();
  }

  /**
   * 第 7 批 B7-4 用：还没核完、挡 {@code crm restore-confirm} 的单号（R-43-04；派工口径"全部核完"）：
   * 还在待财务确认的出金，和核对页"待核对""等执行"两张表里这一轮还没标已核对的单。不分数据范围；没有恢复记录 = 空。
   * B7-4 只调这一个方法，不直接查 restore_payout_check（这张表的键归 B7-3 管）。
   */
  public List<String> unfinished() {
    RestoreGate.State s = restore.state().orElse(null);
    if (s == null || s.restoredAtUtc() == null) return List.of();
    List<String> out = new ArrayList<>();
    for (String no : jdbc.queryForList("SELECT tx_no FROM fund_tx WHERE type='WITHDRAW' AND status='PENDING_FIN_CONFIRM' ORDER BY id", String.class)) {
      out.add(no + "（出金·待财务确认）");
    }
    for (String no : jdbc.queryForList("SELECT f.tx_no FROM fund_tx f WHERE ((f.restore_check='PENDING_CHECK' AND ((f.type='WITHDRAW' AND f.status='PENDING')"
        + " OR f.type='ADJUSTMENT' OR f.type IN " + TRANSFER_TYPES + ")) OR f.status='APPROVED_WAITING')"
        + " AND NOT EXISTS (SELECT 1 FROM restore_payout_check k WHERE k.fund_tx_id=f.id AND k.kind=? AND k.restore_at_utc=?) ORDER BY f.id", String.class,
        KIND_CHECKED, Timestamp.valueOf(s.restoredAtUtc()))) {
      out.add(no + "（还没标已核对）");
    }
    return out;
  }

  /** 门槛：库里最后一次发出、恢复命令两者晚的 + 24 小时（R-43-03；没发过的按恢复命令） */
  static LocalDateTime gateAt(LocalDateTime lastSent, LocalDateTime restoredAt) {
    LocalDateTime base = lastSent != null && lastSent.isAfter(restoredAt) ? lastSent : restoredAt;
    return base.plus(WAIT);
  }

  /** TopUP 还在审核中：恢复后最后一条回调是 reviewing；恢复后没收到回调时看恢复前记下的付款状态 */
  static boolean reviewing(String payoutState, List<PayoutCallbacks.Callback> cbs) {
    if (!cbs.isEmpty()) return "reviewing".equalsIgnoreCase(cbs.get(cbs.size() - 1).status());
    return "REVIEWING".equals(payoutState);
  }

  /**
   * 出金下结论（ZJ-06，★）。
   *
   * @param checkedAt 员工在 TopUP 里看的时刻，服务器时间（墙上时间，"yyyy-MM-ddTHH:mm[:ss]"）
   */
  public Map<String, Object> verdict(long id, String verdict, String topupRef, String checkedAt, String txHash, String note, AdminContext ctx) {
    String v = verdict == null ? "" : verdict.strip().toUpperCase(Locale.ROOT);
    if (!List.of(PAID, FAILED, RESEND).contains(v)) throw new BizException(400, "VERDICT_INVALID", "结论只能是已付 / 终态失败 / 查不到");
    String ref = topupRef == null ? "" : topupRef.strip();
    if (ref.isEmpty()) throw new BizException(400, "TOPUP_REF_REQUIRED", "请填写 TopUP 记录号或截图文件名");
    if (ref.length() > 200) throw new BizException(400, "TOPUP_REF_TOO_LONG", "TopUP 记录号或截图文件名最多 200 字");
    LocalDateTime now = ClockConfig.utc(clock);
    LocalDateTime checked = parseWall(checkedAt);
    if (checked.isAfter(now)) throw new BizException(400, "CHECKED_AT_FUTURE", "核对时刻不能晚于现在");
    String hash = txHash == null ? "" : txHash.strip();
    if (PAID.equals(v) && hash.isEmpty()) throw new BizException(400, "TX_HASH_REQUIRED", "已付要填交易哈希");
    if (hash.length() > 128) throw new BizException(400, "TX_HASH_TOO_LONG", "交易哈希太长");
    String memo = note == null ? null : note.strip();
    if (memo != null && memo.length() > 500) throw new BizException(400, "NOTE_TOO_LONG", "备注最多 500 字");
    RestoreGate.State s = restore.state().orElseThrow(() -> new BizException(409, "RESTORE_NONE", "没有恢复数据记录，不用核对"));
    WithdrawalRepo.Row row = visible(id, ctx);
    // 恢复前的状态：恢复转换时写一次、待财务确认期间不变（锁住后还要核对仍是待财务确认），事务外读（规则 15 #12：事务里不再普通读）
    String prev = prevStatus(id);
    tx.executeWithoutResult(st -> {
      // #177 方向 B：客户行 → 回调记录 → 对账差异 → 钱包 → 出金单（结论会写业绩、退回通知、回到待付款）
      // 规则 15 #12（crm-rule15-legacy#1 PR②）：回调、"TopUP 已付款"差异用加锁读，紧跟客户行（以前锁完钱包、出金单后普通读，读到的是快照）
      customers.lockForUpdate(row.customerId());
      List<PayoutCallbacks.Callback> cbs = callbacks.sinceLocked(id, s.restoredAtUtc());
      Long paidBlock = FAILED.equals(v) ? payouts.paidDiffBlockLocked(row.customerId(), row.txNo()) : null;
      repo.lockWallet(row.customerId(), Wallets.MAIN);
      WithdrawalRepo.Row locked = repo.lockForUpdate(id);
      if (locked == null || !"PENDING_FIN_CONFIRM".equals(locked.status())) {
        throw new BizException(409, "STATE_CHANGED", "出金单状态已变化（不是待财务确认），请刷新");
      }
      if (reviewing(locked.payoutState(), cbs)) {
        throw new BizException(409, "TOPUP_REVIEWING", "TopUP 还在审核中，等出结果再核对");
      }
      LocalDateTime gate = gateAt(locked.sentAt(), s.restoredAtUtc());
      if (RESEND.equals(v) && checked.isBefore(gate)) {
        throw new BizException(409, "CHECK_TOO_EARLY", "查不到要在门槛之后再核对：最后一次发出 / 恢复命令两者晚的 + 24 小时（" + wall(gate) + "）");
      }
      if (FAILED.equals(v)) { // #157 审查 🔴2：退回钱包前同 refund() 的两道拦截（锁后再判）
        BizException blocked = WithdrawalPayoutService.refundBlockError(locked.payoutMismatch(), paidBlock);
        if (blocked != null) throw blocked;
      }
      Audit.Actor actor = Audit.Actor.staff(ctx.staffId(), ctx.name());
      // 两段式（规则 15）：先改状态（用锁住的这一份 transitionLocked）、动钱包，记业绩（普通读当时的销售）放在三条分支之后
      app.crm.funds.api.FundTx held = WithdrawalPayoutService.lockedFund(locked);
      switch (v) {
        case PAID -> {
          funds.transitionLocked(held, FundTxStatus.DONE, actor, "恢复核对：TopUP 已付（" + ref + "）");
          jdbc.update("UPDATE fund_tx SET paid_raw=?, updated_at=? WHERE id=? AND type='WITHDRAW'", hash, now, id);
          wallet.settleFrozen(locked.customerId(), Wallets.MAIN, locked.amount(), id);
        }
        case FAILED -> {
          wallet.unfreeze(locked.customerId(), Wallets.MAIN, locked.amount(), id);
          funds.transitionLocked(held, FundTxStatus.REFUNDED, actor, "恢复核对：TopUP 终态失败 / 审核拒绝（" + ref + "）");
          jdbc.update("UPDATE fund_tx SET refunded_at_utc=?, refunded_by=?, manual_check_result=?, updated_at=? WHERE id=? AND type='WITHDRAW'",
              now, ctx.staffId(), trim("恢复核对：" + ref, 500), now, id);
        }
        default -> {
          funds.transitionLocked(held, FundTxStatus.WAIT_PAYMENT, actor, "恢复核对：TopUP 查不到，标再发（" + ref + "）");
          // B7-4：再发的标记一律落在 restore_check（恢复期间审批通过的单没经过启动转换、原来没打标）：自动重发不捡，等确认后的执行任务按顺序发
          jdbc.update("UPDATE fund_tx SET restore_check='PENDING_CHECK' WHERE id=? AND type='WITHDRAW' AND status='WAIT_PAYMENT'", id);
        }
      }
      if (PAID.equals(v)) perf.recordNow(PerfEvents.WITHDRAW, locked.txNo(), locked.customerId(), locked.amount().negate());
      insertCheck(id, KIND_PAYOUT, v, ref, PAID.equals(v) ? hash : null, memo, prev, checked, gate, round(s), ctx, now);
      Map<String, Object> before = new LinkedHashMap<>();
      before.put("status", "PENDING_FIN_CONFIRM");
      before.put("prevStatus", prev);
      Map<String, Object> after = new LinkedHashMap<>();
      after.put("verdict", v);
      after.put("status", PAID.equals(v) ? "DONE" : FAILED.equals(v) ? "REFUNDED" : "WAIT_PAYMENT");
      after.put("amount", locked.amount().setScale(2).toPlainString());
      after.put("topupRef", ref);
      after.put("checkedAt", wall(checked));
      after.put("gateAt", wall(gate));
      if (PAID.equals(v)) after.put("txHash", hash);
      audit.write(new Audit.Entry(actor, AuditQuery.FUNDS, "fund_tx", String.valueOf(id), "核对结论", before, after, null, ctx.ip(), memo, true));
      // 资金 1 / 通知 1 第一步：站内信、发件箱和结论同一事务（客户行第一步已锁，规则 15 #11），写失败整个结论回滚
      if (PAID.equals(v)) payouts.writeDone(locked, hash);
      if (FAILED.equals(v)) payouts.writeRefunded(locked, "TopUP 付款未成功（恢复数据后财务核对）", null);
    });
    return page(ctx);
  }

  /** 其他几类标"已核对"（ZJ-06）：只记一行，不改单；审计记高危"核对结论" */
  public Map<String, Object> markChecked(long id, String note, AdminContext ctx) {
    String memo = note == null ? "" : note.strip();
    if (memo.isEmpty()) throw new BizException(400, "NOTE_REQUIRED", "请写核对说明（看了什么、结果）");
    if (memo.length() > 500) throw new BizException(400, "NOTE_TOO_LONG", "备注最多 500 字");
    RestoreGate.State s = restore.state().orElseThrow(() -> new BizException(409, "RESTORE_NONE", "没有恢复数据记录，不用核对"));
    DataScope.Clause scope = ctx.scope("c.sales_id");
    List<Object> args = new ArrayList<>();
    args.add(id);
    args.addAll(scope.args());
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT f.id, f.type, f.status, f.restore_check, f.tx_no, f.amount FROM fund_tx f"
        + " LEFT JOIN customer c ON c.id=f.customer_id WHERE f.id=? AND " + scope.sql(), args.toArray());
    if (rows.isEmpty()) {
      overreach(id, ctx, "POST /api/admin/funds/restore-check/items/{id}/checked", "SELECT COUNT(*) FROM fund_tx WHERE id=?");
      throw new BizException(404, "FUND_TX_NOT_FOUND", "资金单不存在");
    }
    Map<String, Object> r = rows.get(0);
    String type = (String) r.get("type");
    String status = (String) r.get("status");
    boolean marked = "PENDING_CHECK".equals(r.get("restore_check"))
        && (("WITHDRAW".equals(type) && "PENDING".equals(status)) || "ADJUSTMENT".equals(type) || TRANSFER_TYPES.contains("'" + type + "'"));
    if (!marked && !"APPROVED_WAITING".equals(status)) throw new BizException(409, "NOT_TO_CHECK", "这张单不在恢复核对清单里");
    LocalDateTime now = ClockConfig.utc(clock);
    tx.executeWithoutResult(st -> {
      insertCheck(id, KIND_CHECKED, CHECKED, null, null, memo, status, null, null, round(s), ctx, now);
      Map<String, Object> after = new LinkedHashMap<>();
      after.put("verdict", CHECKED);
      after.put("status", status);
      after.put("type", type);
      audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), AuditQuery.FUNDS, "fund_tx", String.valueOf(id), "核对结论",
          null, after, null, ctx.ip(), memo, true));
    });
    return page(ctx);
  }

  private void insertCheck(long id, String kind, String verdict, String ref, String hash, String note, String prev, LocalDateTime checked,
      LocalDateTime gate, LocalDateTime round, AdminContext ctx, LocalDateTime now) {
    try {
      jdbc.update("INSERT INTO restore_payout_check (fund_tx_id, kind, verdict, topup_ref, tx_hash, note, prev_status, checked_at_utc, gate_at_utc,"
          + " restore_at_utc, staff_id, staff_name, created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)", id, kind, verdict, ref, hash, note, prev,
          checked == null ? null : Timestamp.valueOf(checked), gate == null ? null : Timestamp.valueOf(gate), Timestamp.valueOf(round),
          ctx.staffId(), ctx.name(), now);
    } catch (DuplicateKeyException e) {
      throw new BizException(409, "ALREADY_CHECKED", "这张单已经核对过");
    }
  }

  private String prevStatus(long id) {
    String p = jdbc.queryForObject("SELECT restore_prev_status FROM fund_tx WHERE id=?", String.class, id);
    return p == null ? "PENDING_FIN_CONFIRM" : p;
  }

  /** 数据范围：看不到的单按不存在（同出金详情） */
  private WithdrawalRepo.Row visible(long id, AdminContext ctx) {
    DataScope.Clause scope = ctx.scope("c.sales_id");
    List<Object> args = new ArrayList<>();
    args.add(id);
    args.addAll(scope.args());
    Long n = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx f JOIN customer c ON c.id=f.customer_id WHERE f.id=? AND f.type='WITHDRAW' AND "
        + scope.sql(), Long.class, args.toArray());
    WithdrawalRepo.Row row = n != null && n > 0 ? repo.byId(id) : null;
    if (row == null) {
      overreach(id, ctx, "POST /api/admin/funds/restore-check/withdrawals/{id}/verdict", "SELECT COUNT(*) FROM fund_tx WHERE id=? AND type='WITHDRAW'");
      throw new BizException(404, "WITHDRAWAL_NOT_FOUND", "出金单不存在");
    }
    return row;
  }

  /**
   * 范围外的单和不存在一样 404，但存在的记一条"越权访问"（crm-batch-b#3，#328 审查 🟢2；和出金详情、划转、对账差异同一口径，AC-31-02）。
   * {@code existsSql} 只按单号查有没有这张单（不带数据范围）。
   */
  private void overreach(long id, AdminContext ctx, String api, String existsSql) {
    Long exists = jdbc.queryForObject(existsSql, Long.class, id);
    if (exists != null && exists > 0) {
      audit.writeAlone(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "账号与权限", "fund_tx", String.valueOf(id), "越权访问",
          null, null, Map.of("api", api, "why", "不在数据范围"), ctx.ip(), null, false));
    }
  }

  static LocalDateTime parseWall(String s) {
    if (s == null || s.isBlank()) throw new BizException(400, "CHECKED_AT_REQUIRED", "请填写核对时刻（服务器时间）");
    try {
      LocalDateTime w = LocalDateTime.parse(s.strip().replace(' ', 'T'));
      return LocalDateTime.ofInstant(ServerTime.toUtc(w, ServerTime.Pass.FIRST), ZoneOffset.UTC);
    } catch (DateTimeParseException | IllegalArgumentException e) {
      throw new BizException(400, "CHECKED_AT_INVALID", "核对时刻格式不对（服务器时间，例如 2026-12-23 12:00）");
    }
  }

  private static String wall(LocalDateTime utc) {
    return utc == null ? null : ServerTime.toWall(utc.toInstant(ZoneOffset.UTC)).toString();
  }

  private static String trim(String s, int n) {
    return s.length() <= n ? s : s.substring(0, n);
  }
}
