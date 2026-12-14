package app.crm.customer.api;

import java.time.LocalDateTime;

/**
 * 客户（说明书 30 的 3.9；本批只有注册、认证需要的字段）。别的模块只通过这个接口读写客户，不碰表（ModuleBoundaryTest）。
 * 时间都是 UTC；状态见 {@link #REGISTERED}、{@link #ACTIVE}、{@link #DISABLED}。
 */
public interface Customers {
  /** 已注册（未认证）：注册成功后的初始状态（AC-01-01） */
  String REGISTERED = "REGISTERED";
  /** 正常（认证通过） */
  String ACTIVE = "ACTIVE";
  /** 已禁用（客服禁用；认证结果照记，解禁后回到认证过的状态，AC-02-59） */
  String DISABLED = "DISABLED";

  /** 客户的公开视图（不含密码哈希、证件号这类不给别的模块看的东西） */
  record Customer(long id, String no, String email, String name, String countryCode, String status, Long parentIbId, Long salesId, boolean kycLocked,
      int failedCount, LocalDateTime lockedUntil, LocalDateTime createdAt) {}

  /**
   * 注册时写进去的东西；parentIbId、salesId、promoCode 由注册流程按推广链接算好。
   * <p>客户号不由调用方给：{@link #create} 自己生成（{@link CustomerNo}，随机、不查库）。{@code passwordHash} 先算好再进事务
   * （PR #23 联合审查 🟡1：BCrypt 约 70 毫秒，放在事务里就白占着连接）。
   */
  record NewCustomer(String email, String emailLc, String passwordHash, String countryCode, String name, Long parentIbId, Long salesId,
      String refSource, String promoCode, String ip, LocalDateTime now) {}

  /**
   * 新建，客户号在这里生成（{@link CustomerNo}）：撞了客户号唯一键就换一个号重插，最多 5 次，用完抛 {@link CustomerNoExhaustedException}（回 500）。
   * 邮箱唯一键冲突照旧抛 DuplicateKeyException，由调用方转成"已注册"。生成号不查库，所以可以在事务里调（不借第二个连接）。
   */
  long create(NewCustomer c);

  /** 按小写邮箱找；没有返回 null */
  Customer byEmailLc(String emailLc);

  /** 按客户号找；没有抛 404 */
  Customer get(long id);

  /** 邮箱验证通过的时刻（注册时验证码验过才算） */
  void markEmailVerified(long id, LocalDateTime atUtc);

  /** 登录成功：清空错误次数和锁定 */
  void loginOk(long id, LocalDateTime atUtc);

  /** 登录成功不重置锁定（锁定期间输对也不让进），只在锁定过期后的下一次成功时清 */
  boolean locked(Customer c, LocalDateTime atUtc);

  /** 连错 3 次驳回后锁住补件入口（AC-02-07）；后台重置后放开 */
  void setKycLocked(long id, boolean locked);

  /** 改状态（客服禁用 / 解禁） */
  void setStatus(long id, String status, String byType, Long byId, LocalDateTime atUtc);
}
