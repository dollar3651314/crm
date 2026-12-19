package app.crm.risk.api;

/**
 * 客户限制（说明书 17；本批只做「限制出金」）。别的模块只通过本接口问，不直接读 restriction 表。
 */
public interface Restrictions {
  /** 限制出金（R-17-02）。 */
  String WITHDRAWAL = "WITHDRAWAL";
  /** 冻结佣金（第 5 批；表结构先留类型）。 */
  String COMMISSION_FREEZE = "COMMISSION_FREEZE";
  /** 禁开新账号（不在第 4 批；表结构先留类型）。 */
  String OPEN_ACCOUNT_BAN = "OPEN_ACCOUNT_BAN";

  /** 这个客户这一种限制现在有没有生效中的。 */
  boolean active(long customerId, String type);

  /** 这个客户现在能不能出金：没有生效中的「限制出金」。 */
  default boolean canWithdraw(long customerId) {
    return !active(customerId, WITHDRAWAL);
  }
}
