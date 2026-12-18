package app.crm.recon.api;

/**
 * 后台日报的一行（第 3 批 B3-7）：一个服务器日的注册、认证、首次入金、入金、出金、净入金、手数、佣金。
 * 金额按字符串两位小数；出金在 B4-1 接上，手数 / 佣金还没有，对应字段是 null（页面显示“—”）。
 */
public record DailyReportRow(String serverDay, boolean today, long registrations, long kycApproved, long firstDeposits,
    String depositTotal, String withdrawTotal, String netDeposit, String lots, String commission) {}
