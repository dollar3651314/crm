package app.crm.funds.adjustment;

import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalTypeHandler;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.customer.api.Customers;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.Wallets;
import java.util.List;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** 审批类型 ADJUSTMENT（B4-3）：通过才动钱；驳回 / 撤回不动钱，并把关联差异重新打开。 */
@Component
public class AdjustmentApprovalHandler implements ApprovalTypeHandler {
  public static final String TYPE = "ADJUSTMENT";
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final AdjustmentRepo repo;
  private final AdjustmentService service;
  private final Customers customers;

  public AdjustmentApprovalHandler(AdjustmentRepo repo, @Lazy AdjustmentService service, Customers customers) {
    this.repo = repo;
    this.service = service;
    this.customers = customers;
  }

  @Override
  public String type() {
    return TYPE;
  }

  @Override
  public Object lockSubject(Approval a) {
    long id = Long.parseLong(a.refId());
    // 锁顺序：客户行 → 调账资金单（「资金单」层）→ 钱包行 → 审批单；审批单由审批中心随后锁。
    // 客户行最先（#177 审查 🔴1）：通过时要改关联的对账差异（finishAdjustment），扣回监听器是"客户行 → 对账差异 FOR SHARE → 钱包"，
    // 这里不先锁客户行就是"钱包 → 对账差异"，和它反向死锁；先锁客户行两边在客户行上排队。客户 id 取审批单 payload（建单时写死、不变）。
    // 状态 / 金额 / 方向 / 来源 / 差异编号全部来自加锁读，不在加锁前或加锁后做普通读。
    long customerId = customerOf(a);
    customers.lockForUpdate(customerId);
    AdjustmentService.Locked locked = service.lockDetail(id);
    AdjustmentRepo.Detail detail = locked.detail();
    if (detail.customerId() != customerId) throw new IllegalStateException("调账审批单的客户和调账单的客户对不上");
    repo.lockWallet(detail.customerId(), AdjustmentService.kindOf(locked.fund())); // B5-8：佣金钱包调账锁佣金钱包
    return new Subject(locked.fund(), AdjustmentService.fundRow(detail), detail);
  }

  @Override
  public List<Long> involvedCustomers(Approval a) {
    // 审批单的 payload 在建单时已写入客户 id；这里不能再普通读 fund_tx（审批中心锁完业务单后才调本方法，快照可能已旧）。
    return List.of(customerOf(a));
  }

  static long customerOf(Approval a) {
    String payload = a.payloadJson();
    if (payload == null || payload.isBlank()) throw new IllegalStateException("调账审批单没有客户信息");
    long customerId = JSON.readTree(payload).path("customerId").asLong(0);
    if (customerId <= 0) throw new IllegalStateException("调账审批单没有客户信息");
    return customerId;
  }

  /** B6-10（N13，说明书 32 的 E-46 / E-47）：通过的金额，锁住时读到的 */
  @Override
  public java.math.BigDecimal approvedAmount(Approval a, Object subject) {
    return subject(subject, a).fund().amount().abs();
  }

  @Override
  public void onApproved(Approval a, Reviewer by, Object subject) {
    Subject s = subject(subject, a);
    service.approved(s.fund(), s.row(), s.detail(), by.staffId(), by.name());
  }

  @Override
  public void onRejected(Approval a, Reviewer by, String reason, Object subject) {
    Subject s = subject(subject, a);
    service.rejected(s.fund(), s.row(), by.staffId(), by.name(), reason);
  }

  @Override
  public void onWithdrawn(Approval a, Object subject) {
    Subject s = subject(subject, a);
    service.withdrawn(s.fund(), s.row());
  }

  @Override
  public boolean notifiesOwnResult() {
    return true; // 客户 E-18 在 AdjustmentService.notice 里发；审批中心不再给员工发 E-39
  }

  private static Subject subject(Object subject, Approval a) {
    if (!(subject instanceof Subject s) || s.row().id() != Long.parseLong(a.refId())) {
      throw new IllegalStateException("审批中心没有先调 lockSubject 锁住这张调账单");
    }
    return s;
  }

  public record Subject(FundTx fund, AdjustmentRepo.FundRow row, AdjustmentRepo.Detail detail) {}
}
