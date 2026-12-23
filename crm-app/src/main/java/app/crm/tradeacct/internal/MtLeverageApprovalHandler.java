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

  private final app.crm.customer.api.Customers customers;

  public MtLeverageApprovalHandler(JdbcTemplate jdbc, MtLeverageService service, Clock clock, app.crm.customer.api.Customers customers) {
    this.customers = customers;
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
    // #177 方向 B：第一句锁客户行（驳回 / 通过要写站内信）。客户号取审批单的发起人（改杠杆只由客户本人在门户发起，建单后不变），
    // 不先普通读改杠杆单（规则 15）；读到单子后核对它的客户就是发起人
    if (!Approval.BY_CUSTOMER.equals(a.initiatorType()) || a.initiatorId() == null) {
      throw new BizException(404, "ORDER_NOT_FOUND", "审批单对应的改杠杆单不存在");
    }
    customers.lockForUpdate(a.initiatorId());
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
    if (((Long) rows.get(0).get("customer")).longValue() != a.initiatorId()) throw new IllegalStateException("改杠杆审批单的发起人和改杠杆单的客户对不上");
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
    // 规则 14：改杠杆单是 lockSubject 普通读的（快照早于加锁），按"还在待审"条件改，改不到 = 状态已变
    if (jdbc.update("UPDATE mt_leverage_order SET status='APPROVED', approved_at=? WHERE id=? AND status='PENDING'", ClockConfig.utc(clock), o.get("id")) == 0) {
      throw new BizException(409, "ORDER_STATE", "这张改杠杆单已经不在待审状态");
    }
    service.sendAfterCommit((Long) o.get("id"));
  }

  @Override
  @SuppressWarnings("unchecked")
  public void onRejected(Approval a, Reviewer by, String reason, Object subject) {
    Map<String, Object> o = (Map<String, Object>) subject;
    if (jdbc.update("UPDATE mt_leverage_order SET status='REJECTED', finished_at=? WHERE id=? AND status='PENDING'", ClockConfig.utc(clock), o.get("id")) == 0) {
      throw new BizException(409, "ORDER_STATE", "这张改杠杆单已经不在待审状态");
    }
    // 🟡7：拒绝后把本方这条待对账记录作废，别留在窗口里把外部真改动吞掉（经 mtsync 的 api）
    service.voidLocalChanges(a.refId());
    // E-10、AC-15-04 b：驳回给客户站内信，带原因
    service.rejected((Long) o.get("id"), reason);
  }

  @Override
  public void onWithdrawn(Approval a) {
    jdbc.update("UPDATE mt_leverage_order SET status='WITHDRAWN', finished_at=? WHERE order_no=? AND status='PENDING'",
        ClockConfig.utc(clock), a.refId());
    service.voidLocalChanges(a.refId());
  }

  /** 结果通知由改杠杆自己发给客户（E-10：完成 / 失败在发 MT5 之后，驳回在 {@link #onRejected}）；发起人是客户，通知中心本来也不给发 E-39 */
  @Override
  public boolean notifiesOwnResult() {
    return true;
  }
}
