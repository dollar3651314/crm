package app.crm.funds.adjustment;

import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalTypeHandler;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.funds.api.Wallets;
import java.util.List;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/** 审批类型 ADJUSTMENT（B4-3）：通过才动钱；驳回 / 撤回不动钱，并把关联差异重新打开。 */
@Component
public class AdjustmentApprovalHandler implements ApprovalTypeHandler {
  public static final String TYPE = "ADJUSTMENT";

  private final AdjustmentRepo repo;
  private final AdjustmentService service;

  public AdjustmentApprovalHandler(AdjustmentRepo repo, @Lazy AdjustmentService service) {
    this.repo = repo;
    this.service = service;
  }

  @Override
  public String type() {
    return TYPE;
  }

  @Override
  public Object lockSubject(Approval a) {
    long id = Long.parseLong(a.refId());
    AdjustmentRepo.Detail peek = repo.byFundTx(id);
    if (peek == null) throw new BizException(404, "ADJUSTMENT_NOT_FOUND", "审批单对应的调账单不存在");
    // 锁顺序：调账资金单（「资金单」层）→ 钱包行 → 审批单；审批单由审批中心随后锁。
    AdjustmentRepo.FundRow row = service.lockRow(id);
    repo.lockWallet(peek.customerId(), Wallets.MAIN);
    if (row == null) throw new BizException(404, "ADJUSTMENT_NOT_FOUND", "审批单对应的调账单不存在");
    AdjustmentRepo.Detail detail = repo.byFundTx(id);
    if (detail == null) throw new BizException(404, "ADJUSTMENT_NOT_FOUND", "审批单对应的调账单不存在");
    return new Subject(row, detail);
  }

  @Override
  public List<Long> involvedCustomers(Approval a) {
    AdjustmentRepo.Detail d = repo.byFundTx(Long.parseLong(a.refId()));
    return d == null ? List.of() : List.of(d.customerId());
  }

  @Override
  public void onApproved(Approval a, Reviewer by, Object subject) {
    Subject s = subject(subject, a);
    service.approved(s.row(), s.detail(), by.staffId(), by.name());
  }

  @Override
  public void onRejected(Approval a, Reviewer by, String reason, Object subject) {
    Subject s = subject(subject, a);
    service.rejected(s.row(), by.staffId(), by.name(), reason);
  }

  @Override
  public void onWithdrawn(Approval a) {
    AdjustmentRepo.Detail d = repo.byFundTx(Long.parseLong(a.refId()));
    if (d != null) service.withdrawn(new AdjustmentRepo.FundRow(d.fundTxId(), d.customerId(), d.amount(), d.status(), d.txNo(),
        d.reason(), d.source()));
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

  public record Subject(AdjustmentRepo.FundRow row, AdjustmentRepo.Detail detail) {}
}
