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
  /** 注册 / 登录结果：会话令牌（原值只在 Cookie 里）；客户号给页面用。<b>不带销售 id</b>（G12、C162：内部 id 不出门户） */
  record SignedIn(String token, long customerId, String customerNo) {}

  /**
   * 注册提交的东西；promoCode 是提交的码，promoToken 是推广链接记在 Cookie 里的令牌。promoVia 只许空或 {@code LINK}
   * （前端 /promo 失败时把网址里的码当 promoCode 提交并带 LINK，来源记推广链接而不是手填，G1 / 方案 6.2"来源"）；lang 只许空、zh、en（R-01-09）。
   * 协议（条款、风险揭示）不在注册时勾，挪到 KYC 提交（D1，B2）。
   */
  record Registration(String email, String code, String password, String countryCode, String name, String promoCode, String promoToken,
      String promoVia, String lang) {}

  /** 推荐人（G1）：打码名和码；不带客户号、邮箱、内部 id */
  record Referrer(String maskedName, String promoCode) {}

  /** 注册页要的常量（G3、D5）：不接受的国家、验证码几分钟有效、几秒后能重发 */
  /** registerPausedReason：应急开关"注册"关着时的原因（AC-01-06），开着是空串 */
  record Config(java.util.List<String> excludedCountries, int codeExpireMinutes, int resendSeconds, String registerPausedReason) {}

  /** "我的"（G6）：姓名、推荐人打码名（自然流量为空）、客户经理（待分配为空）、门户语言 */
  record Profile(String name, String referrerMaskedName, String managerName, String managerEmail, String lang) {}

  /**
   * 发注册验证码（同一邮箱 60 秒 1 次、每小时 10 封；同一 IP 每分钟 10 封、每小时 100 封，11.7；回应计入防探测限次）。
   * country 不是空就先查（G3）：格式不对 400 COUNTRY_INVALID，在不接受名单里 400 COUNTRY_EXCLUDED，都不发码、不建验证码记录
   */
  void sendRegisterCode(String email, String country, String ip);

  /** 按推广链接 Cookie 的令牌回当前推荐人（G1）；没有、过期、码已无效（含 IB 被禁用，AC-01-04）回空。按 IP 限次（同 /promo） */
  Optional<Referrer> referrer(String promoToken, String ip);

  /** B6-11b 禁用客户（KH-12★，R-01-15）：撤销这个客户的全部门户会话。在调用方事务里写；解禁不恢复（R-01-16） */
  void revokeAllSessions(long customerId);

  /** 注册页常量（G3） */
  Config config();

  /** 切换门户语言（R-01-09）；只许 zh / en，别的 400 LANG_INVALID */
  void setLang(long customerId, String lang);

  /** "我的"要的资料（G6） */
  Profile profile(long customerId);

  /** 注册：验证码 → 客户 → 销售分配 → 两个钱包 → 协议 → 会话 */
  SignedIn register(Registration r, String ip);

  /** 登录；密码错 5 次锁 15 分钟（R-01-14），按 IP 每分钟 20 次（AC-01-66） */
  SignedIn login(String email, String password, String ip);

  /**
   * 同上，带浏览器的 User-Agent（crm-batch-b#1，遗留客户与门户 3）：登录记录（成功、失败都算）按它记"设备"（{@code DeviceName}，只存"浏览器 / 系统"，不存原文）。
   */
  default SignedIn login(String email, String password, String ip, String userAgent) {
    return login(email, password, ip);
  }

  /** 退出：会话撤销（幂等） */
  void logout(String token);

  /** 令牌 → 客户号；过期、撤销、认不出返回空 */
  Optional<Long> customerOf(String token);

  /** 发/验出金验证码（B4-1；用途 WITHDRAW，门户出金页用，和注册/找回同一套限流和猜码保护） */
  void sendWithdrawCode(long customerId, String ip);

  /**
   * 核对出金验证码、不用掉（crm-regression-fix-a#1 X11 / X34）：错了照样记一次、第 5 次作废；对上了返回码的编号。
   * 出金所有业务检查过了，再在建单的事务里 {@link #consumeWithdrawCode} 用掉；被业务规则拒（金额、限制、地址……）码还能再用。
   */
  long checkWithdrawCode(long customerId, String code, String ip);

  /** 用掉核对过的出金验证码（放在建单事务里；同一个码已被别的请求用掉 → 400 CODE_INVALID / USED_UP，事务回滚） */
  void consumeWithdrawCode(long codeId);

  /** 发找回密码的验证码（限流口径和注册一组："不登录的"各 10 封，AC-01-65；不论邮箱是否注册，回应、计数、耗时一致） */
  void sendResetCode(String email, String ip);

  /**
   * 推广链接落地：记一次点击（30 天），返回要写进 Cookie 的令牌（PR-③ 返工 🟡8：以前只有用例调用，Cookie 不会写）。
   * 按 IP 限次（同一 IP 每分钟 {@code 30}、汇总层每分钟 {@code 120}，超了 429，Redis 不可用 503）；码无效不落库、返回空（第 2 轮 🟡7）。
   */
  java.util.Optional<String> rememberPromo(String code, String ip);

  /** "邀请下级 IB"链接落地（第 5 批 B5-6，R-07-05）：按邀请码记一次（同推广链接的 Cookie、限次）；码无效返回空 */
  java.util.Optional<String> rememberInvite(String inviteCode, String ip);

  /** 用验证码改密码：成功后把该客户所有会话撤销 */
  void resetPassword(String email, String code, String newPassword, String ip);
}
