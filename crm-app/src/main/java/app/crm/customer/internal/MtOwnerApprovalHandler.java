package app.crm.customer.internal;

import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalTypeHandler;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 账号归属变更审批（MT_OWN，IB-03 审）。锁顺序：审批中心先锁业务单 {@code ib_owner_request}，再锁审批单；
 * 通过后才写归属段（🔴F），驳回/撤回只改申请单状态，不碰现有段。
 */
@Component
public class MtOwnerApprovalHandler implements ApprovalTypeHandler {
  private final JdbcTemplate jdbc;
  private final IbPromoService service;

  public MtOwnerApprovalHandler(JdbcTemplate jdbc, IbPromoService service) {
    this.jdbc = jdbc;
    this.service = service;
  }

  @Override
  public String type() {
    return IbPromoService.OWNER_TYPE;
  }

  @Override
  public Object lockSubject(Approval a) {
    List<Map<String, Object>> rows = jdbc.query("SELECT id, login, ib_id, status FROM ib_owner_request WHERE id=?", (rs, i) -> {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("id", rs.getLong(1));
      m.put("login", rs.getLong(2));
      m.put("ibId", rs.getLong(3));
      m.put("status", rs.getString(4));
      return m;
    }, Long.parseLong(a.refId()));
    if (rows.isEmpty()) throw new BizException(404, "REQUEST_NOT_FOUND", "归属变更申请不存在");
    // 客户行要在审批单之前锁（全局锁顺序：客户行 → 审批单），审批中心随后才锁审批单
    Long customerId = jdbc.query("SELECT customer_id FROM mt_account WHERE login=?", rs -> rs.next() ? rs.getObject(1, Long.class) : null,
        rows.get(0).get("login"));
    if (customerId != null) {
      jdbc.query("SELECT c.id FROM customer c WHERE c.id=? FOR UPDATE OF c", (rs, i) -> rs.getLong(1), customerId);
      app.crm.customer.api.CustomerLocks.registerHeld(customerId);
    }
    return rows.get(0);
  }

  /** 涉及的客户 = 这个 MT5 账号的主人（customer_id，不是登录号；🔴F）。账号还没落快照（没有主人）时为空 */
  @Override
  public List<Long> involvedCustomers(Approval a) {
    return jdbc.query("SELECT m.customer_id FROM ib_owner_request r JOIN mt_account m ON m.login = r.login WHERE r.id = ? AND m.customer_id IS NOT NULL",
        (rs, i) -> rs.getLong(1), Long.parseLong(a.refId()));
  }

  @Override
  public void onApproved(Approval a, Reviewer by, Object subject) {
    @SuppressWarnings("unchecked") Map<String, Object> r = (Map<String, Object>) subject;
    if (!"PENDING".equals(r.get("status"))) throw new BizException(409, "REQUEST_STATE", "这张归属申请已经不在待审状态");
    service.applyOwner((Long) r.get("id"), (Long) r.get("login"), (Long) r.get("ibId"));
  }

  @Override
  public void onRejected(Approval a, Reviewer by, String reason, Object subject) {
    service.finishRequest(Long.parseLong(a.refId()), "REJECTED");
  }

  @Override
  public void onWithdrawn(Approval a) {
    service.finishRequest(Long.parseLong(a.refId()), "WITHDRAWN");
  }

  @Override
  public boolean notifiesOwnResult() {
    return false;
  }
}
