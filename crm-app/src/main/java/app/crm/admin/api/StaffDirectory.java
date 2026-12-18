package app.crm.admin.api;

/** 别的模块要知道某位员工在不在职（说明书 32 的 TZ-7：已禁用的员工不发站内信、邮件）。普通读，不加锁。 */
public interface StaffDirectory {
  /** 在职（status = ACTIVE）才是 true；不存在、已邀请没激活、已禁用都是 false */
  boolean active(long staffId);
}
