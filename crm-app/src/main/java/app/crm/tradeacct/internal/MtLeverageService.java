package app.crm.tradeacct.internal;

import app.crm.restore.api.RestoreGate;
import app.crm.approval.api.ApprovalCenter;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.dispatch.AfterCommitDispatcher;
import app.crm.common.docno.DocNo;
import app.crm.common.docno.DocNoAllocator;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.common.web.Paging;
import app.crm.customer.api.Customers;
import app.crm.mtsync.api.GatewayResult;
import app.crm.mtsync.api.MtGatewayClient;
import app.crm.mtsync.api.MtSync;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 改杠杆（B2-4，说明书 15；技术方案 05-2）。客户提交 → 审批（SP-03）→ 通过后发 {@code user/update}。
 *
 * <p>状态：PENDING →（审批通过）APPROVED → SENDING → DONE / REFUSED / UNKNOWN；审批驳回 REJECTED，撤回 WITHDRAWN。
 * 一个账号同时只能有一张待审 / 处理中 / 不明 / 待人工的单（R-15-04）：锁客户行、数在途单、插入在<b>同一个事务</b>里，
 * 单号（LEV、审批单 APR）都在事务外先取好（第 33 条：事务里不借第二个连接），锁顺序 客户行 → 审批单（第 34 条）。
 * 发送超时（或白名单外的非 0 码）先查一次：已是新值算完成，不是新值重发一次（R-15-06）；之后仍不明的只查询、不重发，人工核对走 SP-09。
 *
 * <p>状态：档位内直接 APPROVED（R-15-01），档位外 PENDING 等审批；单子失败 / 被驳回 / 撤回 / 人工标失败时，把本方待对账记录作废（🟡7）。
 * 恢复扫描（{@link MtLeverageJob} 每分钟调 {@link #scanStale}）：已通过 60 秒还没发出去的重发；发出 30 秒没结果转不明；
 * 不明的每 5 分钟查一次 {@code user/get}，发出 30 分钟还不明转待人工（MANUAL，R-15-07）。
 *
 * <p>发送在审批通过的事务<b>提交之后</b>交给发送线程（{@link AfterCommitDispatcher}，crm-async-dispatch#1），网络调用不占审批事务、也不占请求的连接；
 * 发送线程没发成（进程重启、队列满）的由上面的扫描 60 秒后重发，{@link #send} 的条件更新认领保证只发一次；
 * 发送前先把自己的变更记成 CRM（{@link MtSync#noteLocalChange}），B2-2 同步不会把自己的改杠杆当成外部篡改。
 */
@Service
public class MtLeverageService {
  private static final Logger log = LoggerFactory.getLogger(MtLeverageService.class);
  private final AfterCommitDispatcher dispatcher;
  public static final String TYPE = "MT_LEV";
  static final int LEV_MIN = 1;
  /** 杠杆上限跟 mt5-sim / MT5 一致：1～1000（🔴B：去掉 2000 档） */
  static final int LEV_MAX = 1000;
  /** SENDING 超过这么久转 UNKNOWN（🔴G） */
  static final int SEND_STALE_SECONDS = 30;
  /** APPROVED 超过这么久还没发出去，扫描重发（提交后发送那一步没跑成） */
  static final int RESEND_SECONDS = 60;
  /** UNKNOWN 自动按账号查的间隔 */
  static final int UNKNOWN_CHECK_MINUTES = 5;
  /** 发出后多久还不明就转待人工（R-15-07） */
  static final int MANUAL_AFTER_MINUTES = 30;

  private final JdbcTemplate jdbc;
  private final ApprovalCenter approvals;
  private final Customers customers;
  private final MtGatewayClient gateway;
  private final MtSync sync;
  private final DocNoAllocator docNo;
  private final Audit audit;
  private final java.time.Clock clock;
  private final TransactionTemplate tx;
  /**
   * send / finish 用：它们在审批或客户提交的事务<b>提交后回调</b>里跑，默认传播会加入刚提交完的那个事务，认领、结论要等回调跑完才落库——
   * MT5 已经改好、这边还没落库的几秒里同步会把本方修改当成外部改动（#269 审查 🟡1；问题索引《资金》"提交后回调用默认传播"第 2 次）。
   * 一律另开事务（REQUIRES_NEW），审计也写在这个事务里（不在回调里直接写进刚提交完的连接）；人工重试、扫描这些不在回调里的调用效果一样。
   * 测试里由 arch/AfterCommitTxGuard 核对
   */
  private final TransactionTemplate txNew;
  private final TradeNotices notices;

  /** 第 7 批 B7-2：恢复数据待确认时的闸门 */
  private final RestoreGate restore;

  public MtLeverageService(JdbcTemplate jdbc, @org.springframework.context.annotation.Lazy ApprovalCenter approvals, Customers customers, MtGatewayClient gateway, MtSync sync, DocNoAllocator docNo,
      Audit audit, java.time.Clock clock, PlatformTransactionManager txm, TradeNotices notices, RestoreGate restore, AfterCommitDispatcher dispatcher) {
    this.dispatcher = dispatcher;
    this.restore = restore;
    this.notices = notices;
    this.jdbc = jdbc;
    this.approvals = approvals;
    this.customers = customers;
    this.gateway = gateway;
    this.sync = sync;
    this.docNo = docNo;
    this.audit = audit;
    this.clock = clock;
    this.tx = new TransactionTemplate(txm);
    this.txNew = new TransactionTemplate(txm);
    this.txNew.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /**
   * 客户提交改杠杆。顺序：校验 → 事务外取 LEV 单号（档位外再取一个审批单号）→ 一个事务里：锁客户行、数这个账号的在途单、插入单据、
   * 档位外建审批单 / 档位内登记"提交后发送"。两个请求同时提交同一个账号，在客户行上排队，后一个数得到前一个刚插的单，回 409（🟡5）。
   */
  public Map<String, Object> apply(long customerId, long login, int to, String reason, String ip) {
    restore.requireOpen("改杠杆"); // B7-2：409，不建单
    if (to < LEV_MIN || to > LEV_MAX) throw new BizException(400, "LEVERAGE_INVALID", "杠杆要在 1 到 1000 之间");
    Customers.Customer c = customers.get(customerId);
    if (Customers.DISABLED.equals(c.status())) throw new BizException(403, "CUSTOMER_DISABLED", "账号已停用，请联系客服");
    Map<String, Object> acc = sync.accountsOf(customerId).stream().filter(a -> ((Number) a.get("login")).longValue() == login).findFirst()
        .orElseThrow(() -> new BizException(404, "ACCOUNT_NOT_FOUND", "没有这个交易账号"));
    int from = ((Number) acc.get("leverage")).intValue();
    if (from == to) throw new BizException(400, "LEVERAGE_SAME", "杠杆没有变化");
    String why = reason == null ? "" : reason.strip();
    if (why.length() > 500) throw new BizException(400, "REASON_TOO_LONG", "理由最多 500 个字");
    // 先不加锁看一眼：已经有在途单就不取单号（真正的判断在下面的事务里）
    if (pendingOf(login) > 0) throw pending();
    boolean direct = withinTier(login, to);
    String who = actorName(c);

    // 第 33 条：两个单号都在事务外取（DocNoAllocator.next 是 REQUIRES_NEW）
    String no = docNo.next(DocNo.Type.LEV, ServerTime.serverDay(clock.instant()));
    String approvalNo = direct ? null : approvals.allocateNo();
    Map<String, Object> result = new LinkedHashMap<>();
    tx.executeWithoutResult(st -> {
      // 🟡5：锁、数、插在同一个事务里
      List<String> lockedSt = jdbc.query("SELECT c.status FROM customer c WHERE c.id=? FOR UPDATE OF c", (rs, i) -> rs.getString(1), customerId);
      if (!lockedSt.isEmpty()) app.crm.customer.api.CustomerLocks.registerHeld(customerId, lockedSt.get(0));
      if (pendingOf(login) > 0) throw pending();
      jdbc.update("INSERT INTO mt_leverage_order (order_no, customer_id, login, from_leverage, to_leverage, status, reason, created_at, approved_at)"
          + " VALUES (?,?,?,?,?,?,?,?,?)", no, customerId, login, from, to, direct ? "APPROVED" : "PENDING", why.isEmpty() ? null : why, ClockConfig.utc(clock),
          direct ? ClockConfig.utc(clock) : null);
      long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
      if (direct) {
        sendAfterCommit(id);
      } else {
        // orderId：审批处理器按它改单，不再普通读改杠杆单（规则 15，crm-rule15-legacy#1）
        String payload = "{\"login\":" + login + ",\"from\":" + from + ",\"to\":" + to + ",\"orderId\":" + id + "}";
        // 🔴I：发起人名字和审计一样兜底（客户没填姓名用客户号），不再直接用 c.name()
        long approvalId = approvals.createWithNo(approvalNo, TYPE, no, "改杠杆 " + login + "：" + from + " → " + to + "（" + no + "）", payload,
            "CUSTOMER", customerId, who, new Actor(Audit.ActorType.CUSTOMER, customerId, who), ip);
        result.put("approvalId", approvalId);
      }
      result.put("orderId", id);
      result.put("orderNo", no);
      result.put("from", from);
      result.put("to", to);
      result.put("direct", direct);
    });
    audit.write(new Entry(new Actor(Audit.ActorType.CUSTOMER, customerId, who), "风控", "mt_leverage_order", String.valueOf(result.get("orderId")),
        "申请改杠杆", Map.of("leverage", from), Map.of("leverage", to), Map.of("orderNo", no), ip, null, false));
    return result;
  }

  /** 这个账号还没结束的改杠杆单（待审、已通过待发、发送中、不明、待人工） */
  private long pendingOf(long login) {
    Long n = jdbc.queryForObject("SELECT COUNT(*) FROM mt_leverage_order WHERE login=? AND status IN ('PENDING','APPROVED','SENDING','UNKNOWN','MANUAL')",
        Long.class, login);
    return n == null ? 0 : n;
  }

  private static BizException pending() {
    return new BizException(409, "LEVERAGE_PENDING", "这个账号有一张还没结束的改杠杆单");
  }

  /** 这张单（单号）的本方待对账记录作废（驳回、撤回时审批处理器调；🟡7） */
  public void voidLocalChanges(String orderNo) {
    sync.voidLocalChanges(orderNo);
  }

  /** 档位内直改：账号类型存在且 to 在档位里（🔴B/🟡6） */
  private boolean withinTier(long login, int to) {
    List<String> codes = jdbc.query("SELECT account_type_code FROM mt_account WHERE login=?", (rs, i) -> rs.getString(1), login);
    if (codes.isEmpty() || codes.get(0) == null) return false;
    List<String> tiers = jdbc.query("SELECT leverage_tiers FROM mt_account_type WHERE code=?", (rs, i) -> rs.getString(1), codes.get(0));
    if (tiers.isEmpty()) return false;
    for (String p : tiers.get(0).split(",")) if (p.strip().equals(String.valueOf(to))) return true;
    return false;
  }

  /** 审计人员名兜底（🔴I）：客户名空白时用客户号，保证 actor_name 非空 */
  private static String actorName(Customers.Customer c) {
    return c.auditName();
  }

  /** 审批通过后发送（afterCommit 调；也可以人工重试）。事务只包住“认领 + 记本方变更”，网络调用在外面 */
  public String send(long orderId) {
    // B7-2：恢复数据待确认，不认领、不发 user/update；单子留在"已通过"，确认后扫描（scanStale）自动再发
    if (restore.pending()) return "APPROVED";
    Map<String, Object> o = txNew.execute(st -> {
      int claimed = jdbc.update("UPDATE mt_leverage_order SET status='SENDING', sent_at=? WHERE id=? AND status='APPROVED'", ClockConfig.utc(clock), orderId);
      List<Map<String, Object>> rows = jdbc.query("SELECT o.order_no, o.login, o.from_leverage, o.to_leverage, o.customer_id, o.status FROM mt_leverage_order o WHERE o.id=?",
          (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("no", rs.getString(1));
            m.put("login", rs.getLong(2));
            m.put("from", rs.getInt(3));
            m.put("to", rs.getInt(4));
            m.put("customer", rs.getLong(5));
            m.put("status", rs.getString(6));
            return m;
          }, orderId);
      if (rows.isEmpty()) throw new BizException(404, "ORDER_NOT_FOUND", "没有这张改杠杆单");
      Map<String, Object> m = rows.get(0);
      if (claimed == 0) return m; // 已经发过 / 状态变了，不重复发
      sync.noteLocalChange("LEVERAGE", (Long) m.get("login"), "leverage", String.valueOf(m.get("from")), String.valueOf(m.get("to")), (String) m.get("no"));
      m.put("status", "SENDING");
      return m;
    });
    if (!"SENDING".equals(o.get("status"))) return String.valueOf(o.get("status"));
    String first = update(o);
    if (!first.startsWith("UNKNOWN")) return conclude(orderId, first);
    // R-15-06：超时（或白名单外的非 0 码，R-15-05）→ 先按账号查 MT5 当前杠杆：已是新值 = 完成（update 只调 1 次）；
    // 查到的不是新值 → 重发一次（改杠杆重复设置结果一样，和开户、划转不同）；查不到（网关断、查询失败）→ 不明，交给扫描只查不重发。
    // 发出后服务崩溃（停在 SENDING）不走这里：扫描转不明后只查不重发（AC-15-54 b）。
    Integer now = currentLeverage((Long) o.get("login"));
    int to = (Integer) o.get("to");
    if (now == null) return conclude(orderId, first);
    if (now == to) return conclude(orderId, "DONE");
    String second = update(o);
    return conclude(orderId, second.startsWith("UNKNOWN") ? "UNKNOWN|RESENT_" + second.substring(second.indexOf('|') + 1) : second);
  }

  /** 改杠杆单的客户号（事务外普通读；建单后不变）；没有这张单 404 */
  private long ownerOf(long orderId) {
    List<Long> l = jdbc.queryForList("SELECT customer_id FROM mt_leverage_order WHERE id=?", Long.class, orderId);
    if (l.isEmpty()) throw new BizException(404, "ORDER_NOT_FOUND", "没有这张改杠杆单");
    return l.get(0);
  }

  /** 发一次 user/update，返回 DONE / REFUSED|原因 / UNKNOWN|原因 */
  private String update(Map<String, Object> o) {
    GatewayResult r;
    try {
      r = gateway.call("user/update", Map.of("login", o.get("login"), "leverage", o.get("to")));
    } catch (BizException e) {
      return "UNKNOWN|GATEWAY_" + e.code();
    }
    if (r.done()) return "DONE";
    if (r.refused()) return "REFUSED|MT5_REFUSED/" + r.retcode();
    return "UNKNOWN|MT5_UNKNOWN/" + r.retcode();
  }

  private String conclude(long orderId, String outcome) {
    int bar = outcome.indexOf('|');
    String status = bar < 0 ? outcome : outcome.substring(0, bar);
    finish(orderId, status, bar < 0 ? null : outcome.substring(bar + 1));
    return status;
  }

  /** 按账号查 MT5 当前杠杆（R-15-06）；网关断、查询失败、回应里没有杠杆都回 null */
  private Integer currentLeverage(long login) {
    try {
      GatewayResult r = gateway.call("user/get", Map.of("login", login));
      if (!r.done() || r.answer() == null) return null;
      int lev = r.answer().path("Leverage").asInt(r.answer().path("leverage").asInt(0));
      return lev > 0 ? lev : null;
    } catch (BizException e) {
      return null;
    }
  }

  private void finish(long orderId, String status, String err) {
    String error = err == null || err.length() <= 64 ? err : err.substring(0, 64);
    long owner = ownerOf(orderId);
    txNew.executeWithoutResult(st -> {
      customers.lockForUpdate(owner); // #177 方向 B：客户行最先（结论要写站内信）
      jdbc.update("UPDATE mt_leverage_order SET status=?, retcode=?, error_code=?, finished_at=? WHERE id=?",
          status, null, error, "UNKNOWN".equals(status) ? null : ClockConfig.utc(clock), orderId);
      afterResult(orderId, status, false);
      audit.write(new Entry(Actor.system(), "风控", "mt_leverage_order", String.valueOf(orderId), "改杠杆结果",
          Map.of(), Map.of("status", status), Map.of("error", error == null ? "" : error), null, null, "UNKNOWN".equals(status)));
    });
  }

  /**
   * 有了结论之后、和改单状态同一个事务：DONE 更新账号快照杠杆（🟡10，门户不再显示旧值）；REFUSED 把本方待对账记录作废（🟡7）。
   */
  private void afterResult(long orderId, String status, boolean manual) {
    Map<String, Object> row = jdbc.query("SELECT login, to_leverage, order_no FROM mt_leverage_order WHERE id=?", rs -> rs.next()
        ? Map.of("login", rs.getLong(1), "lev", rs.getInt(2), "no", rs.getString(3)) : null, orderId);
    if (row == null) return;
    if ("DONE".equals(status)) jdbc.update("UPDATE mt_account SET leverage=? WHERE login=?", row.get("lev"), row.get("login"));
    if ("REFUSED".equals(status)) sync.voidLocalChanges((String) row.get("no"));
    // E-10 / 15.6：完成、失败给客户站内信（不明不发，等有结论）
    if ("DONE".equals(status)) notices.leverageDone(orderId);
    if ("REFUSED".equals(status)) notices.leverageFailed(orderId, manual);
  }

  /** 审批驳回（处理器调，和审批同一个事务）：客户站内信带客服写的原因（E-10、AC-15-04 b） */
  void rejected(long orderId, String reason) {
    notices.leverageRejected(orderId, reason);
  }

  /**
   * 客户撤回自己待审的改杠杆单（15.3、15.7、S-Q21、AC-15-53）：只有"待审"而且审批单还没人领取时能撤；客服已领取 → 409 NOT_WITHDRAWABLE（"客服已在处理"）。
   * 门户不给单号，按登录号找这个账号那张待审的单（同一账号同时只有一张没结束的单，R-15-04）。别人的账号、没有待审的单一律 404。
   * 审批单经 {@link ApprovalCenter#withdrawByCustomer} 撤回（锁顺序：改杠杆单 → 审批单，和审批一样由处理器先锁业务单）；改杠杆单改 WITHDRAWN 在处理器的 onWithdrawn 里。
   */
  public void withdraw(long customerId, long login, String ip) {
    Customers.Customer c = customers.get(customerId);
    List<String> nos = jdbc.query("SELECT order_no FROM mt_leverage_order WHERE customer_id=? AND login=? AND status='PENDING' ORDER BY id DESC LIMIT 1",
        (rs, i) -> rs.getString(1), customerId, login);
    if (nos.isEmpty()) throw new BizException(404, "ORDER_NOT_FOUND", "这个账号没有待审的改杠杆单");
    String who = actorName(c);
    // 事务外定位审批单（LockOrder 规则 15：事务里第一句就是处理器锁业务单）
    app.crm.approval.api.ApprovalCenter.Located located = approvals.locateByCustomer(TYPE, nos.get(0), customerId);
    tx.executeWithoutResult(st -> {
      // 客户撤回的事务第一把锁：客户行（按主键，全局锁顺序里客户行在这三种单的业务单之前）。审批单已在事务外定位，事务里不再有加锁前的普通读（规则 15）；
      // 也让处理器里带 CTE 的加锁读不会成为事务第一句（规则 13）
      customers.lockForUpdate(customerId);
      approvals.withdrawByCustomer(located, new Actor(Audit.ActorType.CUSTOMER, customerId, who), ip);
    });
  }

  /** 人工核对（SP-09）：查 {@code user/get} 的杠杆与目标一致就算成功；不一致 / 查不到仍是原状态（不明 / 待人工） */
  public Map<String, Object> check(long orderId) {
    Map<String, Object> o = jdbc.query("SELECT login, to_leverage, status FROM mt_leverage_order WHERE id=?", rs -> {
      if (!rs.next()) return null;
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("login", rs.getLong(1));
      m.put("to", rs.getInt(2));
      m.put("status", rs.getString(3));
      return m;
    }, orderId);
    if (o == null) throw new BizException(404, "ORDER_NOT_FOUND", "没有这张改杠杆单");
    if (!"UNKNOWN".equals(o.get("status")) && !"MANUAL".equals(o.get("status"))) return Map.of("status", o.get("status"), "changed", false);
    jdbc.update("UPDATE mt_leverage_order SET checked_at=? WHERE id=?", ClockConfig.utc(clock), orderId);
    GatewayResult r;
    try {
      r = gateway.call("user/get", Map.of("login", o.get("login")));
    } catch (BizException e) {
      throw new BizException(502, "CHECK_FAILED", "查询失败，稍后再试：" + e.code());
    }
    if (r.done()) {
      int lev = r.answer() == null ? 0 : r.answer().path("Leverage").asInt(r.answer().path("leverage").asInt(0));
      if (lev == (Integer) o.get("to")) {
        finish(orderId, "DONE", null);
        return Map.of("status", "DONE", "leverage", lev, "changed", true);
      }
      jdbc.update("UPDATE mt_leverage_order SET retcode=? WHERE id=?", String.valueOf(lev), orderId);
    }
    return Map.of("status", o.get("status"), "changed", false);
  }

  /** 人工标结果（SP-09）：只从 不明 / 待人工 改 DONE / REFUSED；和自动结论一样，DONE 更新快照、REFUSED 作废本方待对账记录 */
  public void manual(long orderId, String status) {
    String s = status == null ? "" : status.toUpperCase();
    if (!"DONE".equals(s) && !"REFUSED".equals(s)) throw new BizException(400, "BAD_STATUS", "只能标完成或失败");
    long owner = ownerOf(orderId);
    tx.executeWithoutResult(st -> {
      customers.lockForUpdate(owner); // #177 方向 B：客户行最先（结论要写站内信）
      int n = jdbc.update("UPDATE mt_leverage_order SET status=?, finished_at=? WHERE id=? AND status IN ('UNKNOWN','MANUAL')", s, ClockConfig.utc(clock), orderId);
      if (n != 1) throw new BizException(409, "ORDER_STATE", "只有状态不明 / 待人工的单能人工标结果");
      afterResult(orderId, s, true);
    });
  }

  /**
   * 定时扫描（🔴G，{@link MtLeverageJob} 每分钟调）。返回这一轮动过的单数。
   * <ol>
   *   <li>APPROVED 超过 60 秒还没发：重发（{@link #send} 用条件更新认领，和"提交后发送"同时跑也只发一次）；</li>
   *   <li>SENDING 超过 30 秒：转 UNKNOWN（R-15-07：服务卡住的只查不重发）；</li>
   *   <li>UNKNOWN 每 5 分钟按账号查一次 {@code user/get}，已是目标杠杆 = 完成；发出 30 分钟还不明 → 待人工（MANUAL）。</li>
   * </ol>
   */
  public int scanStale() {
    int n = 0;
    LocalDateTime now = ClockConfig.utc(clock);
    List<Long> approved = jdbc.query("SELECT id FROM mt_leverage_order WHERE status='APPROVED' AND approved_at < ? ORDER BY id LIMIT 50",
        (rs, i) -> rs.getLong(1), now.minusSeconds(RESEND_SECONDS));
    for (Long id : approved) {
      try {
        if (!"APPROVED".equals(send(id))) n++;
      } catch (RuntimeException e) {
        log.warn("改杠杆单 {} 重发失败：{}，下一轮再试", id, e.getMessage());
      }
    }
    List<Long> ids = jdbc.query("SELECT id FROM mt_leverage_order WHERE status='SENDING' AND sent_at < ?",
        (rs, i) -> rs.getLong(1), now.minusSeconds(SEND_STALE_SECONDS));
    for (Long id : ids) {
      n += jdbc.update("UPDATE mt_leverage_order SET status='UNKNOWN', error_code='SENDING_TIMEOUT' WHERE id=? AND status='SENDING'", id);
    }
    List<Long> unknown = jdbc.query("SELECT id FROM mt_leverage_order WHERE status='UNKNOWN' AND (checked_at IS NULL OR checked_at < ?) ORDER BY id LIMIT 50",
        (rs, i) -> rs.getLong(1), now.minusMinutes(UNKNOWN_CHECK_MINUTES));
    for (Long id : unknown) {
      try {
        if (Boolean.TRUE.equals(check(id).get("changed"))) {
          n++;
          continue;
        }
      } catch (RuntimeException e) {
        log.warn("改杠杆单 {} 查询失败：{}，下一轮再查", id, e.getMessage());
      }
      n += jdbc.update("UPDATE mt_leverage_order SET status='MANUAL' WHERE id=? AND status='UNKNOWN' AND COALESCE(sent_at, approved_at, created_at) < ?",
          id, now.minusMinutes(MANUAL_AFTER_MINUTES));
    }
    return n;
  }

  /** 后台改杠杆单列表的游标列（按建单时间倒序，同一时刻按编号） */
  public static final Paging.CursorCols ORDER_CURSOR = new Paging.CursorCols("mt_leverage_order", "o", "created_at", "id");

  /** 后台列表能筛的状态 */
  static final java.util.Set<String> ORDER_STATES = java.util.Set.of("PENDING", "APPROVED", "SENDING", "DONE", "REFUSED", "UNKNOWN", "MANUAL", "REJECTED", "WITHDRAWN");

  private static String orderStatus(String status) {
    String st = status == null || status.isBlank() ? null : status.strip().toUpperCase(java.util.Locale.ROOT);
    if (st != null && !ORDER_STATES.contains(st)) throw new BizException(400, "BAD_STATUS", "改杠杆单状态不认识");
    return st;
  }

  /** 后台列表筛选后的总条数（不筛 = 全部） */
  public long countOrders(String status) {
    String st = orderStatus(status);
    Long n = st == null ? jdbc.queryForObject("SELECT COUNT(*) FROM mt_leverage_order", Long.class)
        : jdbc.queryForObject("SELECT COUNT(*) FROM mt_leverage_order WHERE status=?", Long.class, st);
    return n == null ? 0 : n;
  }

  public long countStatus(String status) {
    Long n = jdbc.queryForObject("SELECT COUNT(*) FROM mt_leverage_order WHERE status=?", Long.class, status);
    return n == null ? 0 : n;
  }

  /** 后台改杠杆单的一页（全部客户；按（建单时间, id）倒序，游标是 Paging 的"毫秒_编号"） */
  public List<Map<String, Object>> adminOrders(String status, Paging page, int limit) {
    String st = orderStatus(status);
    List<Object> args = new ArrayList<>();
    if (st != null) args.add(st);
    String keyset = page.keyset(ORDER_CURSOR, false, args);
    args.add(limit);
    return jdbc.query(ORDER_SELECT + (st == null ? " WHERE 1=1" : " WHERE o.status=?") + keyset + " ORDER BY o.created_at DESC, o.id DESC LIMIT ?", (rs, i) -> orderRow(rs, true), args.toArray());
  }

  private static final String ORDER_SELECT = "SELECT o.id, o.order_no, o.login, o.from_leverage, o.to_leverage, o.status, o.reason, o.error_code, o.created_at, o.finished_at,"
      + " c.customer_no, c.name, a.status, a.result_reason, o.customer_id FROM mt_leverage_order o LEFT JOIN customer c ON c.id=o.customer_id"
      + " LEFT JOIN approval a ON a.type='" + TYPE + "' AND a.ref_id=o.order_no";

  private static Map<String, Object> orderRow(java.sql.ResultSet rs, boolean admin) throws java.sql.SQLException {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("id", rs.getLong(1));
    m.put("orderNo", rs.getString(2));
    m.put("login", rs.getLong(3));
    m.put("from", rs.getInt(4));
    m.put("to", rs.getInt(5));
    m.put("status", rs.getString(6));
    m.put("reason", app.crm.common.text.WalletMask.mask(rs.getString(7))); // LB-11（crm-scope-fix#3）
    m.put("error", rs.getString(8));
    m.put("createdAt", rs.getTimestamp(9).toLocalDateTime());
    m.put("finishedAt", rs.getTimestamp(10) == null ? null : rs.getTimestamp(10).toLocalDateTime());
    m.put("approvalStatus", rs.getString(13));
    m.put("rejectReason", app.crm.common.text.WalletMask.mask(rs.getString(14)));
    if (admin) {
      m.put("customerId", rs.getLong(15));
      m.put("customerNo", rs.getString(11));
      m.put("customerName", rs.getString(12));
    }
    return m;
  }

  public List<Map<String, Object>> orders(long customerId, boolean admin, Long beforeId, int limit) {
    // 审批单（只读，取驳回原因、有没有人领取）：档外的单才有；门户按它判断能不能撤回（AC-15-53）
    String sql = "SELECT o.id, o.order_no, o.login, o.from_leverage, o.to_leverage, o.status, o.reason, o.error_code, o.created_at, o.finished_at,"
        + " c.customer_no, c.name, a.status, a.result_reason FROM mt_leverage_order o LEFT JOIN customer c ON c.id=o.customer_id"
        + " LEFT JOIN approval a ON a.type='" + TYPE + "' AND a.ref_id=o.order_no"
        + (admin ? " WHERE 1=1" : " WHERE o.customer_id=?") + (beforeId == null ? "" : " AND o.id < " + beforeId) + " ORDER BY o.id DESC LIMIT " + limit;
    return jdbc.query(sql, (rs, i) -> {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("id", rs.getLong(1));
      m.put("orderNo", rs.getString(2));
      m.put("login", rs.getLong(3));
      m.put("from", rs.getInt(4));
      m.put("to", rs.getInt(5));
      m.put("status", rs.getString(6));
      m.put("reason", app.crm.common.text.WalletMask.mask(rs.getString(7))); // LB-11（crm-scope-fix#3）
      m.put("error", rs.getString(8));
      m.put("createdAt", rs.getTimestamp(9).toLocalDateTime());
      m.put("finishedAt", rs.getTimestamp(10) == null ? null : rs.getTimestamp(10).toLocalDateTime());
      m.put("approvalStatus", rs.getString(13));
      m.put("rejectReason", app.crm.common.text.WalletMask.mask(rs.getString(14)));
      if (admin) {
        m.put("customerNo", rs.getString(11));
        m.put("customerName", rs.getString(12));
      }
      return m;
    }, admin ? new Object[0] : new Object[] {customerId});
  }

  /** 审批通过后：在同一个事务里登记"提交后交给发送线程"（crm-async-dispatch#1），不占着审批事务和请求的连接做网络 */
  public void sendAfterCommit(long orderId) {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      dispatcher.afterCommit("改杠杆单 " + orderId + " 发 MT5", () -> {
        try {
          send(orderId);
        } catch (RuntimeException e) {
          log.warn("改杠杆单 {} 通过后发送失败：{}", orderId, e.getMessage());
        }
      });
    } else {
      // 只在事务里调（客户申请、审批通过）；不在事务里直接发会把发送这一段算进调用方事务（锁顺序检查按调用链走），#177 方向 B
      throw new IllegalStateException("sendAfterCommit 要在事务里调");
    }
  }
}
