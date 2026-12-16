package app.crm.tradeacct.internal;

import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalTypeHandler;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 改杠杆审批（MT_LEV，审的人要 SP-03）。
 * <p>锁顺序：审批中心先调 {@link #lockSubject} 锁业务单（客户行 → 改杠杆单 → 审批单），之后 {@link #onApproved} / {@link #onRejected}
 * 用锁住时读到的那一份，不再对业务单加锁。通过后只把单改成 APPROVED，真正的 MT5 调用在事务提交之后（{@link MtLeverageService#sendAfterCommit}）。
 */
@Component
public class MtLeverageApprovalHandler implements ApprovalTypeHandler {
  private final JdbcTemplate jdbc;
  private final MtLeverageService service;
  private final Clock clock;

  public MtLeverageApprovalHandler(JdbcTemplate jdbc, MtLeverageService service, Clock clock) {
    this.jdbc = jdbc;
    this.service = service;
    this.clock = clock;
  }

  @Override
  public String type() {
    return MtLeverageService.TYPE;
  }

  @Override
  public Object lockSubject(Approval a) {
    List<Map<String, Object>> rows = jdbc.query("SELECT o.id, o.customer_id, o.login, o.from_leverage, o.to_leverage, o.status FROM mt_leverage_order o"
        + " WHERE o.order_no=?", (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong(1));
          m.put("customer", rs.getLong(2));
          m.put("login", rs.getLong(3));
          m.put("from", rs.getInt(4));
          m.put("to", rs.getInt(5));
          m.put("status", rs.getString(6));
          return m;
        }, a.refId());
    if (rows.isEmpty()) throw new BizException(404, "ORDER_NOT_FOUND", "审批单对应的改杠杆单不存在");
    return rows.get(0);
  }

  @Override
  @SuppressWarnings("unchecked")
  public List<Long> involvedCustomers(Approval a) {
    List<Long> ids = jdbc.query("SELECT customer_id FROM mt_leverage_order WHERE order_no=?", (rs, i) -> rs.getLong(1), a.refId());
    return ids;
  }

  @Override
  @SuppressWarnings("unchecked")
  public void onApproved(Approval a, Reviewer by, Object subject) {
    Map<String, Object> o = (Map<String, Object>) subject;
    if (!"PENDING".equals(o.get("status"))) throw new BizException(409, "ORDER_STATE", "这张改杠杆单已经不在待审状态");
    jdbc.update("UPDATE mt_leverage_order SET status='APPROVED', approved_at=? WHERE id=?", ClockConfig.utc(clock), o.get("id"));
    service.sendAfterCommit((Long) o.get("id"));
  }

  @Override
  @SuppressWarnings("unchecked")
  public void onRejected(Approval a, Reviewer by, String reason, Object subject) {
    Map<String, Object> o = (Map<String, Object>) subject;
    jdbc.update("UPDATE mt_leverage_order SET status='REJECTED', finished_at=? WHERE id=?", ClockConfig.utc(clock), o.get("id"));
    // 🟡7：拒绝后把本方这条待对账记录作废，别留在窗口里把外部真改动吞掉
    jdbc.update("UPDATE mt_change SET status='IGNORED', handled_at=? WHERE source='CRM' AND order_ref=? AND status='NEW'",
        ClockConfig.utc(clock), a.refId());
  }

  @Override
  public void onWithdrawn(Approval a) {
    jdbc.update("UPDATE mt_leverage_order SET status='WITHDRAWN', finished_at=? WHERE order_no=? AND status='PENDING'",
        ClockConfig.utc(clock), a.refId());
    jdbc.update("UPDATE mt_change SET status='IGNORED', handled_at=? WHERE source='CRM' AND order_ref=? AND status='NEW'",
        ClockConfig.utc(clock), a.refId());
  }

  @Override
  public boolean notifiesOwnResult() {
    return false;
  }
}
