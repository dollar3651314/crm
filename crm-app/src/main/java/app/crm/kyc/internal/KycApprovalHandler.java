package app.crm.kyc.internal;

import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalTypeHandler;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.kyc.api.Kyc.RejectItem;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 审批类型 KYC（说明书 16；技术方案 8.4）。审批中心负责领取、30 分钟、权限、审计；这里只把结果写回 KYC 单和客户。
 * <p>驳回的逐项原因由后台在调 {@code ApprovalCenter.reject} 之前写进 {@code kyc_reject_item}（同一个事务）：
 * 审批中心只传一段汇总文字，逐项原因属于 KYC 自己的数据。处理器在 {@link #onRejected} 里读出来，累计次数、满 3 次锁补件。
 * <p>业务单锁：客户行 → KYC 单（{@link KycService#lockForReview}），然后审批中心才锁审批单（业务单 → 审批单）。
 */
@Component
public class KycApprovalHandler implements ApprovalTypeHandler {
  static final String TYPE = "KYC";

  private final JdbcTemplate jdbc;
  private final KycService service;

  public KycApprovalHandler(JdbcTemplate jdbc, KycService service) {
    this.jdbc = jdbc;
    this.service = service;
  }

  @Override
  public String type() {
    return TYPE;
  }

  /**
   * 业务单 = 客户行 + 认证单，<b>先锁客户、后锁认证单</b>（第 2 轮 🟡2）：提交、撤销、重置驳回次数都是"客户 → 认证单"；
   * 以前这里只锁认证单，第 3 次驳回要在认证单之后去改客户的 kyc_locked，和"重置驳回次数"（客户 → 认证单）对调，5 次测 5 次死锁回 500。
   */
  @Override
  public Object lockSubject(Approval a) {
    // 认证单由客户本人提交（发起人 = 这位客户，建好不变）：直接按发起人锁客户行，不先普通读认证单（规则 15 #30，crm-rule15-legacy#1）；
    // lockForReview 锁上认证单后核对它真是这位客户的
    return service.lockForReview(Long.parseLong(a.refId()), Approval.BY_CUSTOMER.equals(a.initiatorType()) ? a.initiatorId() : null);
  }

  /** 审批中心交回的、本事务锁住的认证单；不是这张单的（没先 lockSubject）直接报错，不退回去重锁 */
  private static KycService.ReviewLock locked(Approval a, Object subject) {
    if (!(subject instanceof KycService.ReviewLock lk) || lk.applicationId() != Long.parseLong(a.refId())) {
      throw new IllegalStateException("审批中心没有先调 lockSubject 锁住这张认证单");
    }
    return lk;
  }

  @Override
  public List<Long> involvedCustomers(Approval a) {
    // 认证单只由客户本人提交：涉及的客户就是发起人（lockSubject 锁住认证单后核对过），不再普通读认证单（规则 15 #30）
    return Approval.BY_CUSTOMER.equals(a.initiatorType()) && a.initiatorId() != null ? List.of(a.initiatorId()) : List.of();
  }

  @Override
  @Transactional
  public void onApproved(Approval a, Reviewer by, Object subject) {
    KycService.ReviewLock lk = locked(a, subject);
    long id = lk.applicationId();
    if (!"SUBMITTED".equals(lk.status())) throw new BizException(409, "KYC_STATE", "这张认证单不在待审状态");
    // 被禁用的客户也能审完：记录认证时刻，状态保持已禁用（AC-02-59）；禁用的客户不发通知
    boolean notify = !app.crm.customer.api.Customers.DISABLED.equals(customerStatus(id));
    service.markApproved(lk, by.staffId(), by.name(), notify);
  }

  @Override
  public boolean notifiesOwnResult() {
    return true; // KYC 自己给客户发 E-05 / E-06；审批中心不再给员工写 E-39
  }

  @Override
  @Transactional
  public void onRejected(Approval a, Reviewer by, String reason, Object subject) {
    KycService.ReviewLock lk = locked(a, subject);
    long id = lk.applicationId();
    if (!"SUBMITTED".equals(lk.status())) throw new BizException(409, "KYC_STATE", "这张认证单不在待审状态");
    List<RejectItem> items = jdbc.query("SELECT item, reason_code, reason_text FROM kyc_reject_item WHERE application_id = ? ORDER BY id",
        (rs, i) -> new RejectItem(rs.getString(1), rs.getString(2), rs.getString(3)), id);
    // 没有驳回项 = 走了审批中心的通用驳回（只有一段文字）。B2 起补件只收被驳回的项，没有驳回项的单子客户什么都不用传就能再交一版，
    // 所以 KYC 只能在审核页逐项驳回（POST /api/admin/kyc/approvals/{id}/reject 先写驳回项再进这里）
    if (items.isEmpty()) throw new BizException(400, "REJECT_ITEMS_REQUIRED", "KYC 要在审核页逐项驳回：勾选驳回项并选原因");
    service.markRejected(lk, items, reason, !app.crm.customer.api.Customers.DISABLED.equals(customerStatus(id)));
  }

  private String customerStatus(long applicationId) {
    return jdbc.queryForObject("SELECT c.status FROM customer c JOIN kyc_application a ON a.customer_id = c.id WHERE a.id = ?", String.class, applicationId);
  }
}
