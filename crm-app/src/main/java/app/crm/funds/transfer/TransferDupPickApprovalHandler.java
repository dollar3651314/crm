package app.crm.funds.transfer;

import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalTypeHandler;
import app.crm.approval.api.Reviewer;
import java.util.List;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 审批类型 DUP_DEAL_PICK（资金第 4 条，Amos 01-01 定）：MT5 同单号多笔，财务选一笔记完成，另一位有 ZJ-04 的同事通过才生效
 * （审批中心拦"不能审自己发起的单"，管理员除外，Amos 12-23）。关联对象 = 选择的 id（{@code transfer_dup_pick}），payload 写死客户 id、资金单 id。
 * 通过 → {@link TransferDupPickService#approved}；驳回 / 撤回 → 选择结束，资金单照旧待人工。
 */
@Component
class TransferDupPickApprovalHandler implements ApprovalTypeHandler {
  static final String TYPE = "DUP_DEAL_PICK";
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final TransferDupPickService service;

  TransferDupPickApprovalHandler(@Lazy TransferDupPickService service) {
    this.service = service;
  }

  @Override
  public String type() {
    return TYPE;
  }

  @Override
  public Object lockSubject(Approval a) {
    JsonNode p = payload(a);
    return service.lockSubject(Long.parseLong(a.refId()), p.path("customerId").asLong(), p.path("fundTxId").asLong());
  }

  /** 客户 id 取 payload（建单时写死、不变），不普通读业务表 */
  @Override
  public List<Long> involvedCustomers(Approval a) {
    return List.of(payload(a).path("customerId").asLong());
  }

  @Override
  public void onApproved(Approval a, Reviewer by, Object subject) {
    service.approved(subject(a, subject), by, a.no());
  }

  @Override
  public void onRejected(Approval a, Reviewer by, String reason, Object subject) {
    service.closed(subject(a, subject), TransferDupPickService.REJECTED, by.staffId());
  }

  @Override
  public void onWithdrawn(Approval a, Object subject) {
    service.closed(subject(a, subject), TransferDupPickService.WITHDRAWN, null);
  }

  /** 客户的"划转完成"站内信在 {@link TransferDupPickService#approved} 里发；员工的结果通知照审批中心默认 */
  @Override
  public boolean notifiesOwnResult() {
    return false;
  }

  private static JsonNode payload(Approval a) {
    JsonNode p = a.payloadJson() == null ? null : JSON.readTree(a.payloadJson());
    if (p == null || p.path("customerId").asLong(0) <= 0 || p.path("fundTxId").asLong(0) <= 0) throw new IllegalStateException("选笔审批单没有客户、资金单信息");
    return p;
  }

  private static TransferDupPickService.Subject subject(Approval a, Object subject) {
    if (!(subject instanceof TransferDupPickService.Subject s) || s.pick().id() != Long.parseLong(a.refId())) {
      throw new IllegalStateException("审批中心没有先调 lockSubject 锁住这次选择");
    }
    return s;
  }
}
