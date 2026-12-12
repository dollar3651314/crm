package app.crm.identity.api;

import java.util.Optional;

/**
 * 门户（客户）注册、登录、找回密码（说明书 01；技术方案 11.7）。后台员工走 admin 模块，和这里完全分开：
 * 两套 Cookie、两套会话表、两套锁定计数。
 *
 * <p>本接口只做"身份"：客户记录、钱包、销售分配、推广链接这些由注册流程调用别的模块的 api 完成。
 * 所有方法都在调用方的事务里跑（注册一次建客户 + 两个钱包 + 一段分配，不能只成功一半）。
 */
public interface PortalAuth {
  /** 注册结果：会话令牌（原值只在 Cookie 里）；客户号和分到的销售给页面用 */
  record SignedIn(String token, long customerId, String customerNo, Long salesId) {}

  /** 注册提交的东西；promoCode 是手填的码，promoToken 是推广链接记在 Cookie 里的令牌（手填优先，AC-01-53） */
  record Registration(String email, String code, String password, String countryCode, String name, String promoCode, String promoToken,
      boolean acceptedTerms, boolean acceptedRisk) {}

  /** 发注册验证码（同一邮箱 60 秒 1 次、每小时 10 封；同一 IP 每分钟 10 封、每小时 100 封，11.7；回应计入防探测限次） */
  void sendRegisterCode(String email, String ip);

  /** 注册：验证码 → 客户 → 销售分配 → 两个钱包 → 协议 → 会话 */
  SignedIn register(Registration r, String ip);

  /** 登录；密码错 5 次锁 15 分钟（R-01-14），按 IP 每分钟 20 次（AC-01-66） */
  SignedIn login(String email, String password, String ip);

  /** 退出：会话撤销（幂等） */
  void logout(String token);

  /** 令牌 → 客户号；过期、撤销、认不出返回空 */
  Optional<Long> customerOf(String token);

  /** 发找回密码的验证码（限流口径和注册一组："不登录的"各 10 封，AC-01-65；不论邮箱是否注册，回应、计数、耗时一致） */
  void sendResetCode(String email, String ip);

  /**
   * 推广链接落地：记一次点击（30 天），返回要写进 Cookie 的令牌（PR-③ 返工 🟡8：以前只有用例调用，Cookie 不会写）。
   * 按 IP 限次（同一 IP 每分钟 {@code 30}、汇总层每分钟 {@code 120}，超了 429，Redis 不可用 503）；码无效不落库、返回空（第 2 轮 🟡7）。
   */
  java.util.Optional<String> rememberPromo(String code, String ip);

  /** 用验证码改密码：成功后把该客户所有会话撤销 */
  void resetPassword(String email, String code, String newPassword, String ip);
}
