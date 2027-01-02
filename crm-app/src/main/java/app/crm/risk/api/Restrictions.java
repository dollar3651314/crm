package app.crm.risk.api;

/**
 * 客户限制（说明书 17；本批只做「限制出金」）。别的模块只通过本接口问，不直接读 restriction 表。
 */
public interface Restrictions {
  /** 限制出金（R-17-02）。 */
  String WITHDRAWAL = "WITHDRAWAL";
  /** 冻结佣金（第 5 批；表结构先留类型）。 */
  String COMMISSION_FREEZE = "COMMISSION_FREEZE";
  /** 禁开新账号（crm-regression-fix-a#1）：风控加，开户时锁客户行后加锁读，生效中 → 409 MT_OPEN_BANNED；不影响出金、提佣、已在开的单。 */
  String OPEN_ACCOUNT_BAN = "OPEN_ACCOUNT_BAN";
  /**
   * 恢复后差异（第 7 批 B7-5，R-43-08）：恢复点之后多拿了钱（孤儿付款、钱包 → MT5 的孤儿 deal）的客户，由系统加；限制出金、划转、互转。
   * 风控的"解除限制"撤不掉，这个客户的孤儿差异全部已处理后由系统撤（{@link #releaseBySystem}，不发 E-48，只记审计）。
   */
  String RESTORE_DIFF = "RESTORE_DIFF";

  /** 一条生效中的限制（界面改版 PR2 客户档案"风险与限制"卡）：类型、原因（已打码）、加的时刻（UTC） */
  record Active(String type, String reason, java.time.LocalDateTime addedAtUtc) {}

  /** 这个客户所有生效中的限制，按加的时刻倒序；没有是空列表。走 idx_restriction_customer (customer_id, type, status, id) */
  java.util.List<Active> activeOf(long customerId);

  /** 这个客户这一种限制现在有没有生效中的。 */
  boolean active(long customerId, String type);

  /** 这种限制还在生效的客户 id（第 7 批 B7-5 #161 🟡1：恢复后差异限制的兜底重算用；只读） */
  java.util.List<Long> activeCustomers(String type);

  /**
   * 同 {@link #active}，但用加锁读（{@code FOR SHARE}）读最新提交的那一版（第 5 批 B5-4，#96 审查 🟡2）。给快照已定的事务用（审批中心"通过"在加锁前已普通读过）。
   * 调用方必须已在本事务里锁住这个客户行：全局锁顺序"客户行 → 客户限制"，风控加 / 解除限制也是先锁客户行再写 restriction，所以锁住客户行后读到的就是定论。
   */
  boolean activeLocked(long customerId, String type);

  /** 这个客户现在能不能出金：没有生效中的「限制出金」。 */
  default boolean canWithdraw(long customerId) {
    return !active(customerId, WITHDRAWAL) && !active(customerId, RESTORE_DIFF);
  }

  /** 同 {@link #canWithdraw}，加锁读（{@link #activeLocked}；调用方已锁客户行）：快照还没定、之后还要加锁的事务用（规则 15 #27，crm-rule15-legacy#1 PR②） */
  default boolean canWithdrawLocked(long customerId) {
    return !activeLocked(customerId, WITHDRAWAL) && !activeLocked(customerId, RESTORE_DIFF);
  }

  /**
   * 第 7 批 B7-5：系统加一条限制（现在只给 {@link #RESTORE_DIFF} 用）。必须在调用方事务里调，<b>调用方必须已在本事务里先锁住这个客户行</b>
   * （{@code Customers#lockForUpdate}；rule15-fix：调用方锁客户行后要先加锁读自己的依据（对账差异）再来这里，这里再锁一次客户行会被锁顺序检查报"后锁客户行"，所以不再自己锁）。
   * 已经在限制中返回 false、什么都不写；加上了记审计（经办人"系统"）返回 true。
   */
  boolean addBySystem(long customerId, String type, String reason);

  /**
   * 第 7 批 B7-5：系统撤一条限制（条件更新，只撤还在的；不发 E-48，只记审计，经办人"系统"）。必须在调用方事务里调，调用方必须已先锁住这个客户行
   * （同 {@link #addBySystem}）。撤掉了返回 true
   */
  boolean releaseBySystem(long customerId, String type, String reason);
}
