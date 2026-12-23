package app.crm.kyc.internal;

import app.crm.kyc.api.Kyc;
import java.util.List;

/** 别的包的用例要直接驳回 / 通过一张认证单（不走后台接口）时用：和审批处理器调的是同一段写回 */
public final class KycTestHooks {
  private KycTestHooks() {}

  public static void reject(KycService s, long applicationId, List<Kyc.RejectItem> items) {
    s.markRejected(s.lockForReview(applicationId, s.customerOfOrNull(applicationId)), items, null, true);
  }

  public static void approve(KycService s, long applicationId, long staffId) {
    s.markApproved(s.lockForReview(applicationId, s.customerOfOrNull(applicationId)), staffId, "用例审核员", true);
  }
}
