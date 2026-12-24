package app.crm.rebate.internal;

import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalTypeHandler;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.customer.api.Customers;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import app.crm.risk.api.Restrictions;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/**
 * 审批类型 CWD 提佣（第 5 批 B5-4；R-11-10～R-11-15，技术方案 6.11）。审批人要 SP-07（V40），单人审；领取、30 分钟释放、只读、不能审自己的单都用审批中心现成的。
 *
 * <p>锁顺序（Q1 A：客户行 → 客户限制 → 钱包 → 出金单 → 提佣单 → 日结单 → … → 审批单）：{@link #lockSubject} 先锁 IB 的客户行、加锁读佣金冻结，
 * 再按钱包 id 从小到大锁这位 IB 的佣金钱包和主钱包，{@link CommissionWithdrawalRepo#lockForUpdate} 锁提佣单，最后 FOR SHARE 读核对范围里的日结单算指纹，
 * 锁住的值作为 subject 交回；审批中心随后才锁审批单。之后 WalletOps 再锁的是本事务已锁的同一钱包行（RELOCK）。
 * "IB 本人是员工"不能审：{@link #involvedCustomers} 返回 IB 的客户号（R-11-10，AC-11-54）。
 */
@Component
public class CommissionWithdrawalApprovalHandler implements ApprovalTypeHandler {
  public static final String TYPE = "CWD";

  private final CommissionWithdrawalRepo repo;
  private final CommissionWithdrawalService service;
  private final CommissionWithdrawalReview review;
  private final Customers customers;
  private final Restrictions restrictions;

  public CommissionWithdrawalApprovalHandler(CommissionWithdrawalRepo repo, @Lazy CommissionWithdrawalService service, @Lazy CommissionWithdrawalReview review,
      @Lazy Customers customers, @Lazy Restrictions restrictions) {
    this.repo = repo;
    this.service = service;
    this.review = review;
    this.customers = customers;
    this.restrictions = restrictions;
  }

  @Override
  public String type() {
    return TYPE;
  }

  @Override
  public Object lockSubject(Approval a) {
    long id = Long.parseLong(a.refId());
    // 客户号取审批单的发起人（提佣单只由 IB 本人在门户发起，CommissionWithdrawalService#submit 建单时发起人 = 客户号，建单后不变）：
    // 事务里第一句就是锁客户行，不再先普通读提佣单（LockOrder 规则 15，"RR 快照早于加锁"第 7 次；以前先 repo.byId 定了快照）。
    // 锁住提佣单后再核对它的客户号就是发起人
    if (!Approval.BY_CUSTOMER.equals(a.initiatorType()) || a.initiatorId() == null) {
      throw new BizException(404, "WITHDRAWAL_NOT_FOUND", "审批单对应的提佣单不存在");
    }
    long customerId = a.initiatorId();
    // 客户行 → 客户限制（#96 审查 🟡2：风控加冻结也是先锁客户行；冻结用加锁读）
    customers.lockForUpdate(customerId);
    boolean frozen = restrictions.activeLocked(customerId, Restrictions.COMMISSION_FREEZE);
    Map<String, WalletOps.State> w = repo.lockWallets(customerId);
    FundTx f = repo.lockForUpdate(id);
    if (f == null || f.customerId() == null || f.customerId() != customerId) {
      throw new BizException(404, "WITHDRAWAL_NOT_FOUND", "审批单对应的提佣单不存在");
    }
    // 日结单层（提佣单之后、审批单之前）：核对范围的指纹，和审批页打开核对时存下的比（#96 审查 🔴：重算不在这个事务里做）
    CommissionWithdrawalService.Scope s = CommissionWithdrawalService.scope(a.payloadJson());
    String print = repo.settledPrintLocked(s.ibId(), s.since());
    return new Subject(f, w.get(Wallets.COMMISSION), w.get(Wallets.MAIN), frozen, print);
  }

  @Override
  public List<Long> involvedCustomers(Approval a) {
    // 提佣单只由 IB 本人在门户发起（发起人 = 客户号，lockSubject 锁住提佣单后核对过）：涉及的客户就是发起人，
    // 不再普通读提佣单（规则 15：crm-rule15-legacy#1 修 #29 后露出）
    return Approval.BY_CUSTOMER.equals(a.initiatorType()) && a.initiatorId() != null ? List.of(a.initiatorId()) : List.of();
  }

  /**
   * "通过"前要不要写说明（R-11-12）。只做便宜的检查（#96 审查 🔴）：重算、持仓、同 IP 在审批页打开"提佣核对"时算好存在 cwd_review，
   * 这里只比指纹——核对之后又入账了日结单（指纹变了）→ 409 {@code REVIEW_STALE} 让财务刷新核对；没打开过核对 → 409 {@code REVIEW_REQUIRED}。
   * 红项 = 快照里的红项 + 锁下重查的佣金冻结。
   */
  @Override
  public String approveNoteRequired(Approval a, Object subject) {
    Subject s = subject(subject, a);
    return review.redOnApprove(s.fund().id(), s.print(), s.frozen());
  }

  /** B6-10（N13，说明书 32 的 E-46 / E-47）：通过的金额，锁住时读到的 */
  @Override
  public java.math.BigDecimal approvedAmount(Approval a, Object subject) {
    return subject(subject, a).fund().amount().abs();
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

  /** 没人领取时能撤；被风控冻结佣金挂起期间也能撤（R-11-15，同出金 R-05-10；B5-8，AC-17-58） */
  @Override
  public boolean withdrawableIn(String status) {
    return Approval.PENDING.equals(status) || Approval.SUSPENDED.equals(status);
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

  /** 锁住时的提佣单、两只钱包（佣金钱包、主钱包；没建的为 null）、锁下读到的佣金冻结、核对范围指纹 */
  public record Subject(FundTx fund, WalletOps.State commission, WalletOps.State main, boolean frozen, String print) {}
}
