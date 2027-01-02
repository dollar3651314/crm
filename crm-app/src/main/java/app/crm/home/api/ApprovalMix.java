package app.crm.home.api;

import app.crm.admin.api.AdminContext;
import java.util.List;

/**
 * 看板"待审批分布"（界面改版 PR2）：按审批类型数能领的单。实现在 admin 模块（和审批中心角标同一批单：本人能审的类型、
 * 不是自己发起的、带客户的单按归属过滤），所以各类型加起来 = 审批中心角标的数。
 */
public interface ApprovalMix {
  /** 一种审批类型的张数 */
  record Slice(String type, String zh, String en, long n) {}

  /** 张数 &gt; 0 的类型，按张数倒序、类型码升序；没有就是空列表 */
  List<Slice> claimableByType(AdminContext ctx);
}
