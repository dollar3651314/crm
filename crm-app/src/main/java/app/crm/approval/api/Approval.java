package app.crm.approval.api;

import java.time.LocalDateTime;

/**
 * 一张审批单（{@code approval} 表的一行，说明书 16.5）。时间都是 UTC。
 * 状态：{@link #PENDING} 待领取 → {@link #CLAIMED} 审核中 → {@link #APPROVED} 已通过 / {@link #REJECTED} 已驳回；
 * 审核中 → 待领取（30 分钟释放、领取人被禁用或权限没了、放弃领取）；待领取 → {@link #WITHDRAWN} 已撤回；
 * 待领取 / 审核中 → {@link #SUSPENDED} 已挂起；已挂起 → 待领取（挂起原因全部解除，要重新领取）。终态：已通过、已驳回、已撤回。
 */
public record Approval(long id, String no, String type, String refId, String summary, String payloadJson, String initiatorType, Long initiatorId,
    String initiatorName, String status, Long claimedBy, String claimedByName, LocalDateTime claimedAt, LocalDateTime deadlineAt,
    LocalDateTime createdAt, LocalDateTime finishedAt, Long finishedBy, String resultReason) {

  public static final String PENDING = "PENDING";
  public static final String CLAIMED = "CLAIMED";
  public static final String SUSPENDED = "SUSPENDED";
  public static final String APPROVED = "APPROVED";
  public static final String REJECTED = "REJECTED";
  public static final String WITHDRAWN = "WITHDRAWN";

  /** 发起人类型 */
  public static final String BY_STAFF = "STAFF";
  public static final String BY_CUSTOMER = "CUSTOMER";
  public static final String BY_SYSTEM = "SYSTEM";

  /** 已结束（已通过、已驳回、已撤回）：不能再改 */
  public boolean finished() {
    return APPROVED.equals(status) || REJECTED.equals(status) || WITHDRAWN.equals(status);
  }

  /** 这位员工发起的 */
  public boolean initiatedByStaff(long staffId) {
    return BY_STAFF.equals(initiatorType) && initiatorId != null && initiatorId == staffId;
  }
}
