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

  /**
   * 同 {@link #active}，但用加锁读（{@code FOR SHARE}）读最新提交的那一版（第 5 批 B5-4，#96 审查 🟡2）。给快照已定的事务用（审批中心"通过"在加锁前已普通读过）。
   * 调用方必须已在本事务里锁住这个客户行：全局锁顺序"客户行 → 客户限制"，风控加 / 解除限制也是先锁客户行再写 restriction，所以锁住客户行后读到的就是定论。
   */
  boolean activeLocked(long customerId, String type);

  /** 这个客户现在能不能出金：没有生效中的「限制出金」。 */
  default boolean canWithdraw(long customerId) {
    return !active(customerId, WITHDRAWAL);
  }
}
