package app.crm.notify.api;

/**
 * 发信情况给运行监控的只读口子（第 6 批 B6-7，技术方案 13.7"邮件连续失败 5 封"）。只普通读。
 */
public interface MailHealth {
  /**
   * 最近发完的信（已发或最终失败，按发件箱编号从新到旧）开头连着有几封是最终失败（{@code FAILED}），最多数到 max。
   * 还在发、还在等重试的不算"发完"，不参加。
   */
  int trailingFailures(int max);
}
