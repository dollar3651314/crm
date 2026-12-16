package app.crm.tradeacct.internal;

import app.crm.approval.api.ApprovalCenter;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.docno.DocNo;
import app.crm.common.docno.DocNoAllocator;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.customer.api.Customers;
import app.crm.mtsync.api.GatewayResult;
import app.crm.mtsync.api.MtGatewayClient;
import app.crm.mtsync.api.MtSync;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 改杠杆（B2-4，说明书 15；技术方案 05-2）。客户提交 → 审批（SP-03）→ 通过后发 {@code user/update}。
 *
 * <p>状态：PENDING →（审批通过）APPROVED → SENDING → DONE / REFUSED / UNKNOWN；审批驳回 REJECTED，撤回 WITHDRAWN。
 * 一个账号同时只能有一张待审 / 处理中的单（AC-16-03）。结果不明只查询、不重发，人工核对走 SP-09。
 *
 * <p>发送在审批通过的事务<b>提交之后</b>（{@link TransactionSynchronization#afterCommit}），网络调用不占审批事务；
 * 发送前先把自己的变更记成 CRM（{@link MtSync#noteLocalChange}），B2-2 同步不会把自己的改杠杆当成外部篡改。
 */
@Service
public class MtLeverageService {
  private static final Logger log = LoggerFactory.getLogger(MtLeverageService.class);
  public static final String TYPE = "MT_LEV";
  static final int LEV_MIN = 1;
  static final int LEV_MAX = 2000;
  /** SENDING 超过这么久转 UNKNOWN（🔴G） */
  static final int SEND_STALE_SECONDS = 30;
  /** UNKNOWN 自动按账号查的间隔 */
  static final int UNKNOWN_CHECK_MINUTES = 5;

  private final JdbcTemplate jdbc;
  private final ApprovalCenter approvals;
  private final Customers customers;
  private final MtGatewayClient gateway;
  private final MtSync sync;
  private final DocNoAllocator docNo;
  private final Audit audit;
  private final java.time.Clock clock;
  private final TransactionTemplate tx;

  public MtLeverageService(JdbcTemplate jdbc, @org.springframework.context.annotation.Lazy ApprovalCenter approvals, Customers customers, MtGatewayClient gateway, MtSync sync, DocNoAllocator docNo,
      Audit audit, java.time.Clock clock, PlatformTransactionManager txm) {
    this.jdbc = jdbc;
    this.approvals = approvals;
    this.customers = customers;
    this.gateway = gateway;
    this.sync = sync;
    this.docNo = docNo;
    this.audit = audit;
    this.clock = clock;
    this.tx = new TransactionTemplate(txm);
  }

  /** 客户提交改杠杆：记单 + 建审批单，同一个事务 */
  public Map<String, Object> apply(long customerId, long login, int to, String reason, String ip) {
    if (to < LEV_MIN || to > LEV_MAX) throw new BizException(400, "LEVERAGE_INVALID", "杠杆要在 1 到 2000 之间");
    Customers.Customer c = customers.get(customerId);
    if (Customers.DISABLED.equals(c.status())) throw new BizException(403, "CUSTOMER_DISABLED", "账号已停用，请联系客服");
    Map<String, Object> acc = sync.accountsOf(customerId).stream().filter(a -> ((Number) a.get("login")).longValue() == login).findFirst()
        .orElseThrow(() -> new BizException(404, "ACCOUNT_NOT_FOUND", "没有这个交易账号"));
    int from = ((Number) acc.get("leverage")).intValue();
    if (from == to) throw new BizException(400, "LEVERAGE_SAME", "杠杆没有变化");
    String why = reason == null ? "" : reason.strip();
    if (why.length() > 500) throw new BizException(400, "REASON_TOO_LONG", "理由最多 500 个字");
    // 🟡5：在事务里先锁客户行再判重，防两个请求同时数到 0
    tx.executeWithoutResult(st -> {
      jdbc.query("SELECT c.id FROM customer c WHERE c.id=? FOR UPDATE OF c", (rs, i) -> rs.getLong(1), customerId);
      Long pending = jdbc.queryForObject("SELECT COUNT(*) FROM mt_leverage_order WHERE login=? AND status IN ('PENDING','APPROVED','SENDING','UNKNOWN')",
          Long.class, login);
      if (pending != null && pending > 0) throw new BizException(409, "LEVERAGE_PENDING", "这个账号有一张还没结束的改杠杆单");
    });

    String no = docNo.next(DocNo.Type.LEV, ServerTime.serverDay(clock.instant()));
    Map<String, Object> result = new LinkedHashMap<>();
    boolean direct = withinTier(login, to);
    tx.executeWithoutResult(st -> {
      jdbc.update("INSERT INTO mt_leverage_order (order_no, customer_id, login, from_leverage, to_leverage, status, reason, created_at)"
          + " VALUES (?,?,?,?,?,?,?,?)", no, customerId, login, from, to, direct ? "APPROVED" : "PENDING", why.isEmpty() ? null : why, ClockConfig.utc(clock));
      long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
      if (direct) {
        jdbc.update("UPDATE mt_leverage_order SET approved_at=? WHERE id=?", ClockConfig.utc(clock), id);
        sendAfterCommit(id);
      } else {
        String payload = "{\"login\":" + login + ",\"from\":" + from + ",\"to\":" + to + "}";
        long approvalId = approvals.create(TYPE, no, "改杠杆 " + login + "：" + from + " → " + to + "（" + no + "）", payload,
            "CUSTOMER", customerId, c.name(), new Actor(Audit.ActorType.CUSTOMER, customerId, c.name()), ip);
        result.put("approvalId", approvalId);
      }
      result.put("orderId", id);
      result.put("orderNo", no);
      result.put("from", from);
      result.put("to", to);
      result.put("direct", direct);
    });
    audit.write(new Entry(new Actor(Audit.ActorType.CUSTOMER, customerId, actorName(c)), "风控", "mt_leverage_order", String.valueOf(result.get("orderId")),
        "申请改杠杆", Map.of("leverage", from), Map.of("leverage", to), Map.of("orderNo", no), ip, null, false));
    return result;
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
    String n = c.name();
    return n == null || n.isBlank() ? c.no() : n;
  }

  /** 审批通过后发送（afterCommit 调；也可以人工重试）。事务只包住“认领 + 记本方变更”，网络调用在外面 */
  public String send(long orderId) {
    Map<String, Object> o = tx.execute(st -> {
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
    GatewayResult r;
    try {
      r = gateway.call("user/update", Map.of("login", o.get("login"), "leverage", o.get("to")));
    } catch (BizException e) {
      finish(orderId, "UNKNOWN", "GATEWAY_" + e.code());
      return "UNKNOWN";
    }
    if (r.done()) {
      finish(orderId, "DONE", null);
      return "DONE";
    }
    if (r.refused()) {
      finish(orderId, "REFUSED", "MT5_REFUSED/" + r.retcode());
      return "REFUSED";
    }
    finish(orderId, "UNKNOWN", "MT5_UNKNOWN/" + r.retcode());
    return "UNKNOWN";
  }

  private void finish(long orderId, String status, String error) {
    tx.executeWithoutResult(st -> {
      jdbc.update("UPDATE mt_leverage_order SET status=?, retcode=?, error_code=?, finished_at=? WHERE id=?",
          status, null, error, "UNKNOWN".equals(status) ? null : ClockConfig.utc(clock), orderId);
      if ("DONE".equals(status)) {
        // 🟡10：发送成功同一个事务里更新账号快照杠杆，门户不再显示旧值
        Map<String, Object> row = jdbc.query("SELECT login, to_leverage FROM mt_leverage_order WHERE id=?", rs -> rs.next()
          ? Map.of("login", rs.getLong(1), "lev", rs.getInt(2)) : null, orderId);
        if (row != null) jdbc.update("UPDATE mt_account SET leverage=? WHERE login=?", row.get("lev"), row.get("login"));
      }
    });
    audit.write(new Entry(Actor.system(), "风控", "mt_leverage_order", String.valueOf(orderId), "改杠杆结果",
        Map.of(), Map.of("status", status), Map.of("error", error == null ? "" : error), null, null, "UNKNOWN".equals(status)));
  }

  /** 人工核对（SP-09）：查 {@code user/get} 的杠杆与目标一致就算成功；不一致 / 查不到仍不明 */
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
    if (!"UNKNOWN".equals(o.get("status"))) return Map.of("status", o.get("status"), "changed", false);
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
    return Map.of("status", "UNKNOWN", "changed", false);
  }

  /** 人工标结果（SP-09）：只从 UNKNOWN 改 DONE / REFUSED */
  public void manual(long orderId, String status) {
    String s = status == null ? "" : status.toUpperCase();
    if (!"DONE".equals(s) && !"REFUSED".equals(s)) throw new BizException(400, "BAD_STATUS", "只能标完成或失败");
    int n = jdbc.update("UPDATE mt_leverage_order SET status=?, finished_at=? WHERE id=? AND status='UNKNOWN'", s, ClockConfig.utc(clock), orderId);
    if (n != 1) throw new BizException(409, "ORDER_STATE", "只有状态不明的单能人工标结果");
  }

  /** 定时扫描（🔴G）：SENDING 超 30 秒转 UNKNOWN；UNKNOWN 每 5 分钟按账号查一次，30 分钟仍不明交人工 */
  public int scanStale() {
    int n = 0;
    List<Long> ids = jdbc.query("SELECT id FROM mt_leverage_order WHERE status='SENDING' AND sent_at < ?",
        (rs, i) -> rs.getLong(1), ClockConfig.utc(clock).minusSeconds(SEND_STALE_SECONDS));
    for (Long id : ids) {
      n += jdbc.update("UPDATE mt_leverage_order SET status='UNKNOWN', error_code='SENDING_TIMEOUT' WHERE id=? AND status='SENDING'", id);
    }
    List<Long> unknown = jdbc.query("SELECT id FROM mt_leverage_order WHERE status='UNKNOWN' AND (checked_at IS NULL OR checked_at < ?) ORDER BY id LIMIT 50",
        (rs, i) -> rs.getLong(1), ClockConfig.utc(clock).minusMinutes(UNKNOWN_CHECK_MINUTES));
    for (Long id : unknown) {
      try {
        check(id);
        n++;
      } catch (RuntimeException ignore) {
        // 下一轮再查
      }
    }
    return n;
  }

  public List<Map<String, Object>> orders(long customerId, boolean admin, Long beforeId, int limit) {
    String sql = "SELECT o.id, o.order_no, o.login, o.from_leverage, o.to_leverage, o.status, o.reason, o.error_code, o.created_at, o.finished_at,"
        + " c.customer_no, c.name FROM mt_leverage_order o LEFT JOIN customer c ON c.id=o.customer_id"
        + (admin ? " WHERE 1=1" : " WHERE o.customer_id=?") + (beforeId == null ? "" : " AND o.id < " + beforeId) + " ORDER BY o.id DESC LIMIT " + limit;
    return jdbc.query(sql, (rs, i) -> {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("id", rs.getLong(1));
      m.put("orderNo", rs.getString(2));
      m.put("login", rs.getLong(3));
      m.put("from", rs.getInt(4));
      m.put("to", rs.getInt(5));
      m.put("status", rs.getString(6));
      m.put("reason", rs.getString(7));
      m.put("error", rs.getString(8));
      m.put("createdAt", rs.getTimestamp(9).toLocalDateTime());
      m.put("finishedAt", rs.getTimestamp(10) == null ? null : rs.getTimestamp(10).toLocalDateTime());
      if (admin) {
        m.put("customerNo", rs.getString(11));
        m.put("customerName", rs.getString(12));
      }
      return m;
    }, admin ? new Object[0] : new Object[] {customerId});
  }

  /** 审批通过后：在同一个事务里注册“提交后再发”，不占着审批事务做网络 */
  public void sendAfterCommit(long orderId) {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override
        public void afterCommit() {
          try {
            send(orderId);
          } catch (RuntimeException e) {
            log.warn("改杠杆单 {} 通过后发送失败：{}", orderId, e.getMessage());
          }
        }
      });
    } else {
      send(orderId);
    }
  }
}
