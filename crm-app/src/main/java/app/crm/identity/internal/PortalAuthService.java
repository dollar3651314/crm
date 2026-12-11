package app.crm.identity.internal;

import app.crm.common.error.BizException;
import app.crm.common.ratelimit.FixedWindowLimiter;
import app.crm.common.time.ClockConfig;
import app.crm.customer.api.Customers;
import app.crm.customer.api.Customers.NewCustomer;
import app.crm.funds.api.Wallets;
import app.crm.ib.api.PromoCodes;
import app.crm.identity.api.PortalAuth;
import app.crm.notify.api.CustomerTemplate;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.TemplateMailer;
import app.crm.sales.api.SalesRules;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 门户注册、登录、找回密码（说明书 01 的 R-01-01～R-01-14）。
 * <p>注册一个事务里做完：验证码 → 客户 → 销售第一段 → 两个钱包（0.00）→ 协议 → IB 通知 → 会话。
 * 同样的邮箱两个标签页同时提交：验证码只能用一次（第二个人 CODE_INVALID），邮箱唯一键是第二道（AC-01-58）。
 * <p>密码：至少 8 位、同时有字母和数字（R-01-07）；只存 BCrypt。发验证码失败（邮件服务）不回滚已发的码——那条码还能用。
 */
@Service
public class PortalAuthService implements PortalAuth {
  private static final BCryptPasswordEncoder ENCODER = new BCryptPasswordEncoder(10);
  private static final String DUMMY_HASH = ENCODER.encode("dummy-password-for-timing");
  private static final Set<String> REF = Set.of("PROMO", "IB_INVITE", "NATURAL");

  private final Customers customers;
  private final Wallets wallets;
  private final PromoCodes promos;
  private final SalesRules sales;
  private final EmailCodes codes;
  private final LoginFailures failures;
  private final PortalSessions sessions;
  private final TemplateMailer mailer;
  private final FixedWindowLimiter limiter;
  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final Set<String> excluded;
  private final String portalUrl;

  public PortalAuthService(Customers customers, Wallets wallets, PromoCodes promos, SalesRules sales, EmailCodes codes, PortalSessions sessions,
      TemplateMailer mailer, FixedWindowLimiter limiter, LoginFailures failures, JdbcTemplate jdbc, Clock clock,
      @Value("${crm.registration.excluded-countries:}") String excludedCountries, @Value("${crm.portal.public-url:}") String portalUrl) {
    this.customers = customers;
    this.wallets = wallets;
    this.promos = promos;
    this.sales = sales;
    this.codes = codes;
    this.failures = failures;
    this.sessions = sessions;
    this.mailer = mailer;
    this.limiter = limiter;
    this.jdbc = jdbc;
    this.clock = clock;
    this.excluded = Set.copyOf(Arrays.stream(excludedCountries.split("[,;\\s]+")).map(s -> s.strip().toUpperCase(Locale.ROOT))
        .filter(s -> !s.isEmpty()).toList());
    this.portalUrl = portalUrl;
  }

  @Override
  @Transactional
  public void sendRegisterCode(String email, String ip) {
    String emailLc = emailLc(email);
    if (customers.byEmailLc(emailLc) != null) throw new BizException(409, "EMAIL_TAKEN", "这个邮箱已注册，去登录");
    String code = codes.issue(emailLc, EmailCodes.REGISTER, ip);
    sendCode(email, code);
  }

  @Override
  @Transactional
  public SignedIn register(Registration r, String ip) {
    String emailLc = emailLc(r.email());
    String country = country(r.countryCode());
    if (excluded.contains(country)) throw new BizException(400, "COUNTRY_EXCLUDED", "暂不对你所在的国家和地区提供服务");
    String password = password(r.password());
    if (!r.acceptedTerms() || !r.acceptedRisk()) throw new BizException(400, "AGREEMENT_REQUIRED", "请先阅读并勾选条款和风险揭示");
    if (customers.byEmailLc(emailLc) != null) throw new BizException(409, "EMAIL_TAKEN", "这个邮箱已注册，去登录");
    codes.verify(emailLc, EmailCodes.REGISTER, r.code());

    // 推广码：手填优先（D-Q6、AC-01-53）；手填的不存在就当没填，再看链接（AC-01-54）；都没有 = 自然流量
    PromoCodes.Resolved fromBody = promos.resolve(r.promoCode()).orElse(null);
    PromoCodes.Resolved used = fromBody != null ? fromBody : promos.fromToken(r.promoToken()).orElse(null);
    String refSource = used == null ? "NATURAL" : "PROMO";
    Long parentIb = used == null ? null : used.ibId();
    String promoCode = used == null ? null : used.code();

    LocalDateTime now = ClockConfig.utc(clock);
    long id;
    try {
      id = customers.create(new NewCustomer(r.email().strip(), emailLc, ENCODER.encode(password), country, parentIb, null, refSource, promoCode, ip, now));
    } catch (DuplicateKeyException e) {
      throw new BizException(409, "EMAIL_TAKEN", "这个邮箱已注册，去登录");
    }
    customers.markEmailVerified(id, now);
    Long salesId = sales.firstSegment(id, used == null ? null : used.ownerSalesId(), country);
    wallets.createBoth(id);
    signAgreements(id, now, ip);
    codes.consumeAll(emailLc, EmailCodes.REGISTER);
    customerNotice(id, "E-01", "欢迎", "Welcome", "注册成功，下一步完成身份认证。", "Registration complete. Next: verify your identity.", now);
    notifyIb(parentIb, id);

    String no = customers.get(id).no();
    return new SignedIn(sessions.issue(id, ip), id, no, salesId);
  }

  @Override
  @Transactional
  public SignedIn login(String email, String password, String ip) {
    String emailLc = emailLc(email);
    LocalDateTime now = ClockConfig.utc(clock);
    loginIpLimit(ip);
    Customers.Customer c = customers.byEmailLc(emailLc);
    // 账号不存在也走一次 BCrypt，响应时间一样（不能靠时间猜邮箱）
    if (c == null) {
      ENCODER.matches(password == null ? "" : password, DUMMY_HASH);
      failures.record(null, emailLc, ip, "NO_ACCOUNT", now);
      throw new BizException(401, "BAD_CREDENTIALS", "邮箱或密码不对");
    }
    if (customers.locked(c, now)) {
      long minutes = Math.max(1, java.time.Duration.between(now, c.lockedUntil()).toMinutes() + 1);
      failures.record(c.id(), emailLc, ip, "LOCKED", now);
      throw new BizException(423, "LOCKED", "密码错误次数太多，请 " + minutes + " 分钟后再试", Map.of("minutes", minutes));
    }
    if (!ENCODER.matches(password == null ? "" : password, passwordHash(c.id()))) {
      LocalDateTime until = failures.record(c.id(), emailLc, ip, "WRONG_PASSWORD", now);
      if (until != null) {
        throw new BizException(423, "LOCKED", "密码错误次数太多，请 15 分钟后再试", Map.of("minutes", 15));
      }
      throw new BizException(401, "BAD_CREDENTIALS", "邮箱或密码不对");
    }
    if (Customers.DISABLED.equals(c.status())) throw new BizException(403, "CUSTOMER_DISABLED", "账号已停用，请联系客服");
    customers.loginOk(c.id(), now);
    log(emailLc, c.id(), ip, true, null, now);
    return new SignedIn(sessions.issue(c.id(), ip), c.id(), c.no(), c.salesId());
  }

  @Override
  @Transactional
  public void logout(String token) {
    sessions.revoke(token);
  }

  @Override
  public java.util.Optional<Long> customerOf(String token) {
    return sessions.customerOf(token);
  }

  @Override
  @Transactional
  public void sendResetCode(String email, String ip) {
    String emailLc = emailLc(email);
    // 不发到没注册的邮箱，也不告诉对方"这个邮箱没注册"（和登录同一个口径）
    if (customers.byEmailLc(emailLc) != null) sendCode(email, codes.issue(emailLc, EmailCodes.RESET, ip));
  }

  @Override
  @Transactional
  public void resetPassword(String email, String code, String newPassword, String ip) {
    String emailLc = emailLc(email);
    String password = password(newPassword);
    codes.verify(emailLc, EmailCodes.RESET, code);
    Customers.Customer c = customers.byEmailLc(emailLc);
    if (c == null) throw new BizException(400, "CODE_INVALID", "验证码不对");
    jdbc.update("UPDATE customer SET password_hash = ?, failed_count = 0, locked_until = NULL, updated_at = ? WHERE id = ?", ENCODER.encode(password),
        ClockConfig.utc(clock), c.id());
    sessions.revokeAll(c.id());
    codes.consumeAll(emailLc, EmailCodes.RESET);
  }

  @Override
  @Transactional
  public long seedVerifiedCustomer(String email, String password, String countryCode, LocalDateTime atUtc) {
    String emailLc = emailLc(email);
    long id = customers.create(new NewCustomer(email.strip(), emailLc, ENCODER.encode(password), country(countryCode), null, null, "NATURAL", null, "127.0.0.1",
        atUtc));
    customers.markEmailVerified(id, atUtc);
    wallets.createBoth(id);
    sales.firstSegment(id, null, countryCode);
    return id;
  }

  /** 同一 IP 每分钟最多试 20 次登录；被拦下的不验密码、不计账号错误次数（AC-01-66） */
  private void loginIpLimit(String ip) {
    FixedWindowLimiter.Result r;
    try {
      r = limiter.hit("lg:ip:" + EmailCodes.ipKey(ip), 20, Duration.ofMinutes(1));
    } catch (FixedWindowLimiter.Unavailable e) {
      return; // Redis 挂了登录照常放行（这段时间没有按 IP 的限流，账号锁定仍在，11.7）
    }
    if (!r.allowed()) {
      long minutes = Math.max(1, (r.retryAfterSeconds() + 59) / 60);
      throw new BizException(429, "TOO_FREQUENT", "操作太频繁，请 " + minutes + " 分钟后再试", Map.of("retryAfter", r.retryAfterSeconds()));
    }
  }

  private String passwordHash(long customerId) {
    List<String> l = jdbc.query("SELECT password_hash FROM customer WHERE id = ?", (rs, i) -> rs.getString(1), customerId);
    return l.isEmpty() ? DUMMY_HASH : l.get(0);
  }

  private void signAgreements(long customerId, LocalDateTime now, String ip) {
    for (String agreement : List.of("TERMS", "RISK")) {
      jdbc.update("INSERT INTO customer_agreement (customer_id, agreement, version, accepted_at, ip) VALUES (?,?,?,?,?)", customerId, agreement, "v1", now, ip);
    }
  }

  private void customerNotice(long customerId, String event, String titleZh, String titleEn, String bodyZh, String bodyEn, LocalDateTime now) {
    jdbc.update("INSERT INTO customer_notice (customer_id, event, title_zh, title_en, body_zh, body_en, created_at) VALUES (?,?,?,?,?,?,?)", customerId,
        event, titleZh, titleEn, bodyZh, bodyEn, now);
  }

  /** IB 收到站内信 + 邮件（AC-01-01）；IB 自己的邮箱从客户表取 */
  private void notifyIb(Long parentIb, long newCustomerId) {
    if (parentIb == null) return;
    Customers.Customer ibCustomer = customers.get(parentIb);
    String newNo = customers.get(newCustomerId).no();
    customerNotice(parentIb, "E-01", "你有新客户注册", "You have a new customer", "新客户 " + newNo + " 已通过你的推广链接注册。",
        "A new customer " + newNo + " registered through your promotion link.", ClockConfig.utc(clock));
    mailer.sendCustomer(CustomerTemplate.CUST_REGISTERED, ibCustomer.email(), MailVars.of().put("customerNo", newNo));
  }

  private void sendCode(String email, String code) {
    mailer.sendCustomer(CustomerTemplate.CUST_CODE, email.strip(), MailVars.of().put("code", code).put("minutes", EmailCodes.EXPIRE_MINUTES));
  }

  private void log(String emailLc, Long customerId, String ip, boolean ok, String reason, LocalDateTime now) {
    jdbc.update("INSERT INTO customer_login_log (email_lc, customer_id, ip, ok, reason, at_utc) VALUES (?,?,?,?,?,?)", emailLc, customerId, ip, ok, reason, now);
  }

  private String country(String code) {
    if (code == null || !code.strip().matches("[A-Za-z]{2}")) throw new BizException(400, "COUNTRY_INVALID", "请选择国家或地区");
    return code.strip().toUpperCase(Locale.ROOT);
  }

  /** 邮箱统一小写、去首尾空格（3.1：防 A@x.com 和 a@x.com 重复注册） */
  static String emailLc(String email) {
    if (email == null || email.strip().isEmpty()) throw new BizException(400, "EMAIL_INVALID", "请填邮箱");
    String e = email.strip().toLowerCase(Locale.ROOT);
    if (!e.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+") || e.length() > 254) throw new BizException(400, "EMAIL_INVALID", "邮箱格式不对");
    return e;
  }

  /** 至少 8 位、同时有字母和数字（R-01-07）；上限 64，BCrypt 只算前 72 字节 */
  static String password(String p) {
    if (p == null || p.length() < 8) throw new BizException(400, "PASSWORD_WEAK", "密码至少 8 位");
    if (p.length() > 64) throw new BizException(400, "PASSWORD_WEAK", "密码最多 64 位");
    if (!p.matches(".*[A-Za-z].*") || !p.matches(".*\\d.*")) throw new BizException(400, "PASSWORD_WEAK", "密码要同时有字母和数字");
    return p;
  }
}
