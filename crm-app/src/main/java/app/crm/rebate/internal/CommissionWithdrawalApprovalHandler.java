package app.crm.rebate.internal;

import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalTypeHandler;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/**
 * 审批类型 CWD 提佣（第 5 批 B5-4；R-11-10～R-11-15，技术方案 6.11）。审批人要 SP-07（V40），单人审；领取、30 分钟释放、只读、不能审自己的单都用审批中心现成的。
 *
 * <p>锁顺序（Q1 A：钱包 → 出金单 → 提佣单 → 日结单 → … → 审批单）：{@link #lockSubject} 先按钱包 id 从小到大锁这位 IB 的佣金钱包和主钱包，
 * 再 {@link CommissionWithdrawalRepo#lockForUpdate} 锁提佣单，锁住的值作为 subject 交回；审批中心随后才锁审批单。之后 WalletOps 再锁的是本事务已锁的同一钱包行（RELOCK）。
 * "IB 本人是员工"不能审：{@link #involvedCustomers} 返回 IB 的客户号（R-11-10，AC-11-54）。
 */
@Component
public class CommissionWithdrawalApprovalHandler implements ApprovalTypeHandler {
  public static final String TYPE = "CWD";

  private final CommissionWithdrawalRepo repo;
  private final CommissionWithdrawalService service;
  private final CommissionWithdrawalReview review;

  public CommissionWithdrawalApprovalHandler(CommissionWithdrawalRepo repo, @Lazy CommissionWithdrawalService service, @Lazy CommissionWithdrawalReview review) {
    this.repo = repo;
    this.service = service;
    this.review = review;
  }

  @Override
  public String type() {
    return TYPE;
  }

  @Override
  public Object lockSubject(Approval a) {
    long id = Long.parseLong(a.refId());
    // 只拿客户号（建单后不变）去锁钱包；状态、金额用随后加锁读的那一行（LockOrder.PLAIN_READ_OK 登记）
    CommissionWithdrawalRepo.Row peek = repo.byId(id);
    if (peek == null) throw new BizException(404, "WITHDRAWAL_NOT_FOUND", "审批单对应的提佣单不存在");
    Map<String, WalletOps.State> w = repo.lockWallets(peek.customerId());
    FundTx f = repo.lockForUpdate(id);
    if (f == null) throw new BizException(404, "WITHDRAWAL_NOT_FOUND", "审批单对应的提佣单不存在");
    return new Subject(f, w.get(Wallets.COMMISSION), w.get(Wallets.MAIN));
  }

  @Override
  public List<Long> involvedCustomers(Approval a) {
    CommissionWithdrawalRepo.Row row = repo.byId(Long.parseLong(a.refId()));
    return row == null ? List.of() : List.of(row.customerId());
  }

  @Override
  public String approveNoteRequired(Approval a, Object subject) {
    FundTx f = subject(subject, a).fund();
    CommissionWithdrawalService.Scope s = CommissionWithdrawalService.scope(a.payloadJson());
    List<String> red = review.redFlags(s.ibId(), f.customerId(), s.since());
    return red.isEmpty() ? null : String.join("、", red);
  }

  @Override
  public void onApproved(Approval a, Reviewer by, Object subject) {
    service.approved(subject(subject, a), by.staffId(), by.name());
  }

  @Override
  public void onRejected(Approval a, Reviewer by, String reason, Object subject) {
    service.rejected(subject(subject, a), by.staffId(), by.name(), reason);
  }

  @Override
  public void onWithdrawn(Approval a, Object subject) {
    service.withdrawn(subject(subject, a), a.initiatorName());
  }

  @Override
  public boolean notifiesOwnResult() {
    return true; // 提交 / 驳回 / 到账给 IB 的站内信、驳回邮件都由 CommissionWithdrawalNotices 发（E-29）
  }

  private static Subject subject(Object subject, Approval a) {
    if (!(subject instanceof Subject s) || s.fund().id() != Long.parseLong(a.refId())) {
      throw new IllegalStateException("审批中心没有先调 lockSubject 锁住这张提佣单");
    }
    return s;
  }

  /** 锁住时的提佣单和两只钱包（佣金钱包、主钱包；没建的为 null） */
  public record Subject(FundTx fund, WalletOps.State commission, WalletOps.State main) {}
}
