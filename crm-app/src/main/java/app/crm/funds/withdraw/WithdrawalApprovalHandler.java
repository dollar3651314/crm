package app.crm.funds.withdraw;

import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalTypeHandler;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.funds.api.Wallets;
import java.util.List;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/**
 * 审批类型 WITHDRAW（B4-1）：通过 → 原子认领成 PAYING，事务提交后发 TopUP；驳回 → 解冻、已失败、通知；客户撤回 → 解冻、已撤回。
 * 审批中心的领取、30 分钟、只读、不能审自己作为客户的单都沿用现成能力，这里不改 approval/ 通用代码。
 */
@Component
public class WithdrawalApprovalHandler implements ApprovalTypeHandler {
  public static final String TYPE = "WITHDRAW";

  private final WithdrawalRepo repo;
  private final WithdrawalPayoutService service;
  private final java.time.Clock clock;

  private final app.crm.customer.api.Customers customers;

  public WithdrawalApprovalHandler(WithdrawalRepo repo, @Lazy WithdrawalPayoutService service, java.time.Clock clock,
      app.crm.customer.api.Customers customers) {
    this.customers = customers;
    this.repo = repo;
    this.service = service;
    this.clock = clock;
  }

  @Override
  public String type() {
    return TYPE;
  }

  @Override
  public Object lockSubject(Approval a) {
    long id = Long.parseLong(a.refId());
    // #177 方向 B：第一句锁客户行（驳回 / 通过会写站内信、业绩等带客户外键的行）。客户号取审批单的发起人（出金只由客户本人在门户提交，建单后不变），
    // 不先普通读出金单（规则 15）；读到出金单后核对它的客户就是发起人
    if (!Approval.BY_CUSTOMER.equals(a.initiatorType()) || a.initiatorId() == null) {
      throw new BizException(404, "WITHDRAWAL_NOT_FOUND", "审批单对应的出金单不存在");
    }
    customers.lockForUpdate(a.initiatorId());
    // 先锁钱包行，再锁出金单（技术方案 5.5 续；Q1 A）；钱包快照跟着锁一起带回来，通过时复核补单限制不再普通读钱包。
    // 钱包按发起人锁（就是出金单的客户），不先普通读出金单（规则 15：crm-rule15-legacy#1 修 #29 时露出，以前这句普通读定了快照）；锁住出金单后核对客户
    app.crm.funds.api.WalletOps.State wallet = repo.lockWallet(a.initiatorId(), Wallets.MAIN);
    WithdrawalRepo.Row row = repo.lockForUpdate(id);
    if (row == null) throw new BizException(404, "WITHDRAWAL_NOT_FOUND", "审批单对应的出金单不存在");
    if (row.customerId() != a.initiatorId()) throw new IllegalStateException("出金审批单的发起人和出金单的客户对不上");
    // 流水读写都在持有钱包行锁时完成；放在审批中心锁审批单之前，和 B4-3 调账 lockSubject 的做法一致。
    // 限制时长在 SQL 里读 sys_param，避免在 lockSubject 里普通读配置表（PlainRead 规则 10）。
    java.time.LocalDateTime now = app.crm.common.time.ClockConfig.utc(clock);
    java.math.BigDecimal held = repo.lockMakeupCredits(row.customerId(), now).min(wallet.balance());
    return new Subject(row.id(), row.customerId(), row.amount(), row.status(), wallet.balance(), wallet.frozen(), wallet.debt(), held,
        row.restoreCheck());
  }

  @Override
  public List<Long> involvedCustomers(Approval a) {
    // 出金只由客户本人发起（lockSubject 只认客户发起的单、锁住后核对出金单的客户就是发起人）：涉及的客户就是发起人，
    // 不再普通读出金单（规则 15：crm-rule15-legacy#1 修 #29 后露出）
    return Approval.BY_CUSTOMER.equals(a.initiatorType()) && a.initiatorId() != null ? List.of(a.initiatorId()) : List.of();
  }

  /** B6-10（N13，说明书 32 的 E-46 / E-47）：通过的金额，锁住时读到的 */
  @Override
  public java.math.BigDecimal approvedAmount(Approval a, Object subject) {
    return subject(subject, a).amount().abs();
  }

  @Override
  public void onApproved(Approval a, Reviewer by, Object subject) {
    Subject s = subject(subject, a);
    if ("PENDING".equals(s.status()) && s.held().signum() > 0
        && s.balance().subtract(s.held()).compareTo(s.frozen()) < 0) {
      throw new BizException(409, "WITHDRAW_MAKEUP_HOLD", "补单入账未满 24 小时，可出金额不足");
    }
    if ("PENDING".equals(s.status()) && s.debt().signum() > 0) {
      throw new BizException(409, "CUSTOMER_HAS_DEBT", "客户有欠款 " + s.debt().setScale(2).toPlainString() + "，请先处理");
    }
    service.approved(s.id(), s.customerId(), s.status(), by.staffId(), by.name(), s.restoreCheck());
  }

  @Override
  public void onRejected(Approval a, Reviewer by, String reason, Object subject) {
    Subject s = subject(subject, a);
    service.rejected(s.id(), s.customerId(), s.amount(), s.status(), by.staffId(), by.name(), reason);
  }

  @Override
  public void onWithdrawn(Approval a, Object subject) {
    // 用 lockSubject 锁住出金单时读到的那一行（状态、客户、金额），不再普通读出金单（规则 15：crm-rule15-legacy#1 修 #29 后露出）
    Subject s = subject(subject, a);
    service.withdrawn(s.id(), s.customerId(), s.amount(), s.status());
  }

  @Override
  public boolean notifiesOwnResult() {
    return true; // 出金自己在提交 / 驳回 / 完成时发客户站内信；审批中心不再给员工发 E-39
  }

  @Override
  public boolean withdrawableIn(String status) {
    // R-05-09 / R-05-10：出金待领取、审核中、已挂起都能由客户撤回
    return Approval.PENDING.equals(status) || Approval.CLAIMED.equals(status) || Approval.SUSPENDED.equals(status);
  }

  private static Subject subject(Object subject, Approval a) {
    if (!(subject instanceof Subject s) || s.id() != Long.parseLong(a.refId())) {
      throw new IllegalStateException("审批中心没有先调 lockSubject 锁住这张出金单");
    }
    return s;
  }

  public record Subject(long id, long customerId, java.math.BigDecimal amount, String status,
      java.math.BigDecimal balance, java.math.BigDecimal frozen, java.math.BigDecimal debt, java.math.BigDecimal held,
      /* B7-2（N17 ①）：恢复数据后标了待核对（restore_check，从加锁读的那一行取） */ boolean restoreCheck) {}
}
