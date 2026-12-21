package app.crm.ib.api;

/**
 * "邀请下级 IB"（第 5 批 B5-6；R-07-01、R-07-05；AC-07-03、05、12、63，AC-01-03、09）：访客用 IB 的邀请链接注册 → 自动生成 IB 申请单
 * （来源"IB 邀请"、发起人"系统"、上级预填邀请人），之后和后台发起的单一样走审批中心。注册流程（identity）只调这里，不碰 ib 的表。
 */
public interface IbInvites {
  /** 是不是 IB（门户导航只给 IB 显示"邀请下级 IB"，R-07-01） */
  boolean isIb(long customerId);

  /** 事务外先取申请单号（审批单号，项目地图第 4 节第 33 条）；取了没用上只是空一个号 */
  String allocateNo();

  /**
   * 在注册事务里建邀请申请单和审批单。邀请人（IB 的<b>客户 id</b>）已不是有效 IB、还没有返佣方案、或已在第 5 级（被邀请人会超过 5 级）
   * → 不建、返回 false（注册照常成功，只是不生成申请单；上级照推广链接规则）。
   */
  boolean create(String no, long customerId, long inviterCustomerId, String ip);
}
