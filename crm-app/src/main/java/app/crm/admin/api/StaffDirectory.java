package app.crm.admin.api;

/** 别的模块要知道某位员工在不在职（说明书 32 的 TZ-7：已禁用的员工不发站内信、邮件）。普通读，不加锁。 */
public interface StaffDirectory {
  /** 在职（status = ACTIVE）才是 true；不存在、已邀请没激活、已禁用都是 false */
  boolean active(long staffId);

  /**
   * 在职、角色启用、有这个权限点的员工（超管 sa 全部权限点都有），按编号从小到大；给"提醒运营"这类按权限点发站内信用（第 5 批 B5-3 E-45）。
   * 普通读，不加锁。
   */
  java.util.List<Long> activeWithPerm(String perm);

  /** 员工名字（资金类只给经办人名字，不给员工号以外的资料）；员工不存在时是 null。普通读，不加锁（crm-batch-b#2：出金详情"谁退回的"） */
  String name(long staffId);
}
