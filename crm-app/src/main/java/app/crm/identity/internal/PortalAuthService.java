package app.crm.identity.internal;

import app.crm.common.error.BizException;
import app.crm.common.guard.ExcludedCountries;
import app.crm.common.ratelimit.FixedWindowLimiter;
import app.crm.common.time.ClockConfig;
import app.crm.common.web.ClientIp;
import app.crm.customer.api.Customers;
import app.crm.customer.api.Customers.NewCustomer;
import app.crm.funds.api.Wallets;
import app.crm.ib.api.PromoCodes;
import app.crm.identity.api.PortalAuth;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import app.crm.sales.api.SalesRules;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 门户注册、登录、找回密码（说明书 01 的 R-01-01～R-01-14）。
 * <p>注册：验证码、取客户号、算 BCrypt 都在事务外（不拿着连接再借第二个、不拿着连接算 70 毫秒，PR #23 联合审查 🟡1），
 * 然后一个事务里做完：客户 → 销售第一段 → 两个钱包（0.00）→ 协议 → 站内信 / 邮件 → 会话。
 * 同样的邮箱两个标签页同时提交：验证码只能用一次（第二个人 CODE_INVALID），邮箱唯一键是第二道（AC-01-58）。
 * <p>密码：至少 8 位、同时有字母和数字（R-01-07）；只存 BCrypt。发验证码失败（邮件服务）不回滚已发的码——那条码还能用。
 *
 * <p><b>防探测（PR-③ 返工 🔴2，Amos 2026-12-11 裁决第 1 条）</b>：注册发码、注册提交、找回密码三处都先走
 * {@link EmailCodes#guardProbe}（按 /32、/64 和汇总层 /24、/48 计数），再判断邮箱是否存在；找回密码不论邮箱是否存在，都发同一条路径
 * （同样建码记录、同样的回应、同样的 60 秒间隔和耗时）。
 */
@Service
public class PortalAuthService implements PortalAuth {
  private static final BCryptPasswordEncoder ENCODER = new BCryptPasswordEncoder(10);
  private static final String DUMMY_HASH = ENCODER.encode("dummy-password-for-timing");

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
  private final TransactionTemplate tx;
  private final Clock clock;
  private final ExcludedCountries excluded;
  private final String portalUrl;
  /** 登录比对密码用的；平时就是 {@link #ENCODER}，用例换成计数的（三种失败都要算一次 BCrypt，耗时一样） */
  private PasswordEncoder encoder = ENCODER;

  public PortalAuthService(Customers customers, Wallets wallets, PromoCodes promos, SalesRules sales, EmailCodes codes, PortalSessions sessions,
      TemplateMailer mailer, FixedWindowLimiter limiter, LoginFailures failures, JdbcTemplate jdbc, PlatformTransactionManager txm, Clock clock,
      ExcludedCountries excluded,
      @Value("${crm.portal.public-url:}") String portalUrl) {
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
    this.tx = new TransactionTemplate(txm);
    this.clock = clock;
    this.excluded = excluded;
    this.portalUrl = portalUrl;
  }

  /** 只给用例用：换掉登录比对密码的编码器（数 matches 调了几次） */
  void encoderForTests(PasswordEncoder e) {
    this.encoder = e;
  }

  @Override
  public void sendRegisterCode(String email, String ip) {
    String emailLc = emailLc(email);
    tx.executeWithoutResult(s -> {
      codes.guardProbe(emailLc, ip, "reg-code");
      if (customers.byEmailLc(emailLc) != null) throw new BizException(409, "EMAIL_TAKEN", "这个邮箱已注册，去登录");
      String code = codes.issue(emailLc, EmailCodes.REGISTER, ip);
      sendCode(email, code);
    });
  }

  @Override
  public SignedIn register(Registration r, String ip) {
    String emailLc = emailLc(r.email());
    codes.guardProbe(emailLc, ip, "reg");
    String country = country(r.countryCode());
    if (excluded.contains(country)) throw new BizException(400, "COUNTRY_EXCLUDED", "暂不对你所在的国家和地区提供服务");
    String password = password(r.password());
    String name = name(r.name());
    if (!r.acceptedTerms() || !r.acceptedRisk()) throw new BizException(400, "AGREEMENT_REQUIRED", "请先阅读并勾选条款和风险揭示");
    if (customers.byEmailLc(emailLc) != null) throw new BizException(409, "EMAIL_TAKEN", "这个邮箱已注册，去登录");
    codes.verify(emailLc, EmailCodes.REGISTER, r.code(), ip);

    // 推广码：手填优先（D-Q6、AC-01-53）；手填的不存在就当没填，再看链接（AC-01-54）；都没有 = 自然流量
    PromoCodes.Resolved fromBody = promos.resolve(r.promoCode()).orElse(null);
    PromoCodes.Resolved used = fromBody != null ? fromBody : promos.fromToken(r.promoToken()).orElse(null);
    String refSource = used == null ? "NATURAL" : "PROMO";
    Long parentIb = used == null ? null : used.customerId();
    String promoCode = used == null ? null : used.code();

    // 建客户到发会话放在一个事务里；验证码校验在上面、事务外（🔴D）。
    // 客户号、密码哈希也在事务外先算好（PR #23 联合审查 🟡1）：取号是独立事务（REQUIRES_NEW），在事务里取一个请求要占两个连接，
    // Hikari 10 个连接、Tomcat 20 个线程时十来个人同时注册就把连接池占满、全部卡 30 秒回 500；BCrypt 约 70 毫秒，放在事务里也白占着连接。
    // 先取的号在后面失败时（邮箱撞了等）作废，单号允许有空洞（DocNoAllocator）
    LocalDateTime now = ClockConfig.utc(clock);
    String customerNo = customers.allocateNo(now);
    String passwordHash = ENCODER.encode(password);
    return tx.execute(status -> {
      long id;
      try {
        id = customers.create(new NewCustomer(customerNo, r.email().strip(), emailLc, passwordHash, country, name, parentIb, null, refSource, promoCode, ip, now));
      } catch (DuplicateKeyException e) {
        throw new BizException(409, "EMAIL_TAKEN", "这个邮箱已注册，去登录");
      }
      customers.markEmailVerified(id, now);
      Long salesId = sales.firstSegment(id, used == null ? null : used.ownerSalesId(), country);
      wallets.createBoth(id);
      signAgreements(id, now, ip);
      codes.consumeAll(emailLc, EmailCodes.REGISTER);
      String no = customers.get(id).no();
      customerNotice(id, "E-01", "欢迎", "Welcome", "注册成功，下一步完成身份认证。", "Registration complete. Next: verify your identity.", now);
      mailer.send(TemplateKey.CUST_REGISTERED, r.email().strip(), MailVars.of().put("customerNo", no));
      notifyIb(parentIb, no, promoCode);
      return new SignedIn(sessions.issue(id, ip), id, no, salesId);
    });
  }

  @Override
  public SignedIn login(String email, String password, String ip) {
    String emailLc = emailLc(email);
    LocalDateTime now = ClockConfig.utc(clock);
    loginIpLimit(ip);
    Customers.Customer c = customers.byEmailLc(emailLc);
    // 账号不存在也走一次 BCrypt，响应时间一样（不能靠时间猜邮箱）
    if (c == null) {
      encoder.matches(password == null ? "" : password, DUMMY_HASH);
      failures.record(null, emailLc, ip, "NO_ACCOUNT", now);
      throw badCredentials();
    }
    if (customers.locked(c, now)) {
      // 锁上了也不说（Amos 2026-12-12 裁决 2）：锁定照旧生效，只记一行 LOCKED 日志（不加失败次数、不顺延锁），回同一句 401。
      // 也照样算一次 BCrypt、结果丢掉（PR #23 联合审查 🟡3）：以前直接返回，比"密码错"快约 70 毫秒，靠耗时就能看出这个邮箱存在而且被锁了
      encoder.matches(password == null ? "" : password, DUMMY_HASH);
      failures.record(c.id(), emailLc, ip, "LOCKED", now);
      throw badCredentials();
    }
    if (!encoder.matches(password == null ? "" : password, passwordHash(c.id()))) {
      failures.record(c.id(), emailLc, ip, "WRONG_PASSWORD", now);
      throw badCredentials();
    }
    if (Customers.DISABLED.equals(c.status())) {
      sessions.revokeAll(c.id());
      throw new BizException(403, "CUSTOMER_DISABLED", "账号已停用，请联系客服");
    }
    return tx.execute(status -> {
      customers.loginOk(c.id(), now);
      log(emailLc, c.id(), ip, true, null, now);
      return new SignedIn(sessions.issue(c.id(), ip), c.id(), c.no(), c.salesId());
    });
  }

  /** 登录失败一律 401 + 同一句话：分不出是邮箱没注册、密码错还是被锁（Amos 2026-12-12 裁决 2） */
  private static BizException badCredentials() {
    return new BizException(401, "BAD_CREDENTIALS", "邮箱或密码错误，或尝试太多次请稍后再试");
  }

  @Override
  @Transactional
  public java.util.Optional<String> rememberPromo(String code, String ip) {
    // 先限次再查库（第 2 轮 🟡7）：不登录的接口，不限次就能一直打库
    try {
      // 和登录一样先计汇总层：超了直接拒、不再给每个地址建键（Redis 里的键数有上限）
      FixedWindowLimiter.Result w = limiter.hit("promo:ipw:" + ClientIp.wideKey(ip), PROMO_WIDE_PER_MINUTE, Duration.ofMinutes(1));
      if (!w.allowed()) throw promoTooFrequent(w.retryAfterSeconds());
      FixedWindowLimiter.Result r = limiter.hit("promo:ip:" + ClientIp.rateKey(ip), PROMO_IP_PER_MINUTE, Duration.ofMinutes(1));
      if (!r.allowed()) throw promoTooFrequent(r.retryAfterSeconds());
    } catch (FixedWindowLimiter.Unavailable e) {
      throw new BizException(503, "LIMITER_UNAVAILABLE", "系统繁忙，请稍后再试");
    }
    return promos.remember(code, ip);
  }

  /** 推广链接落地的限次：同一 IP（IPv4 一个地址、IPv6 /64）每分钟、汇总层（IPv4 /24、IPv6 /48）每分钟 */
  static final int PROMO_IP_PER_MINUTE = 30;
  static final int PROMO_WIDE_PER_MINUTE = 120;

  private static BizException promoTooFrequent(long seconds) {
    long minutes = Math.max(1, (seconds + 59) / 60);
    return new BizException(429, "TOO_FREQUENT", "操作太频繁，请 " + minutes + " 分钟后再试", Map.of("retryAfter", seconds));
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

  /**
   * 找回密码：<b>不论邮箱是否存在走同一条路</b>（Amos 裁决 1）——同样先计限次、同样建一条验证码记录（没注册的码永远验不过，
   * 因为 resetPassword 最后找不到客户也回 CODE_INVALID）、同样 60 秒间隔，回应一律 {@code {sent:true}}，不上不下 409 / 404。
   */
  @Override
  public void sendResetCode(String email, String ip) {
    String emailLc = emailLc(email);
    codes.guardProbe(emailLc, ip, "reset-code");
    String code = codes.issue(emailLc, EmailCodes.RESET, ip);
    if (customers.byEmailLc(emailLc) != null) sendCode(email, code);
  }

  @Override
  public void resetPassword(String email, String code, String newPassword, String ip) {
    String emailLc = emailLc(email);
    codes.guardProbe(emailLc, ip, "reset");
    String password = password(newPassword);
    codes.verify(emailLc, EmailCodes.RESET, code, ip);
    // BCrypt 在事务外算好（同注册，PR #23 联合审查 🟡1）：不在拿着连接的时候算 70 毫秒
    String passwordHash = ENCODER.encode(password);
    tx.executeWithoutResult(s2 -> {
      Customers.Customer c = customers.byEmailLc(emailLc);
      if (c == null) throw new BizException(400, "CODE_INVALID", "验证码不对");
      jdbc.update("UPDATE customer SET password_hash = ?, failed_count = 0, locked_until = NULL, updated_at = ? WHERE id = ?", passwordHash,
          ClockConfig.utc(clock), c.id());
      sessions.revokeAll(c.id());
      codes.consumeAll(emailLc, EmailCodes.RESET);
    });
  }

  /** 同一 IP 每分钟最多试 20 次登录，汇总层每分钟 60 次；被拦下的不验密码、不计账号错误次数（AC-01-66） */
  private void loginIpLimit(String ip) {
    try {
      FixedWindowLimiter.Result w = limiter.hit("lg:ipw:" + ClientIp.wideKey(ip), 60, Duration.ofMinutes(1));
      if (!w.allowed()) throw tooFrequent(w.retryAfterSeconds());
      FixedWindowLimiter.Result r = limiter.hit("lg:ip:" + ClientIp.rateKey(ip), 20, Duration.ofMinutes(1));
      if (!r.allowed()) throw tooFrequent(r.retryAfterSeconds());
    } catch (FixedWindowLimiter.Unavailable e) {
      // Redis 挂了登录照常放行（这段时间没有按 IP 的限流，账号锁定仍在，11.7）
    }
  }

  private static BizException tooFrequent(long seconds) {
    long minutes = Math.max(1, (seconds + 59) / 60);
    return new BizException(429, "TOO_FREQUENT", "操作太频繁，请 " + minutes + " 分钟后再试", Map.of("retryAfter", seconds));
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

  /**
   * IB 收到站内信 + 邮件（AC-01-01）。<b>收件人是 IB 本人</b>（{@code promo_link.ib_id} 指向 ib_node，解析出来的是 IB 的客户号）：
   * 以前把 ib_node.id 当客户号，新客户的客户号会发给一个无关客户（PR-③ 返工 🔴6）。节点对应的客户不存在时只记日志，不影响注册。
   */
  private void notifyIb(Long ibCustomerId, String newNo, String promoCode) {
    if (ibCustomerId == null) return;
    Customers.Customer ib;
    try {
      ib = customers.get(ibCustomerId);
    } catch (BizException e) {
      org.slf4j.LoggerFactory.getLogger(PortalAuthService.class).warn("IB 节点对应的客户不存在，跳过新客户通知（ibCustomerId={}）", ibCustomerId);
      return;
    }
    customerNotice(ibCustomerId, "E-01", "你有新客户注册", "You have a new customer", "新客户 " + newNo + " 已通过你的推广链接注册。",
        "A new customer " + newNo + " registered through your promotion link.", ClockConfig.utc(clock));
    mailer.send(TemplateKey.CUST_IB_NEW_CUSTOMER, ib.email(), MailVars.of().put("customerNo", newNo).put("promoCode", promoCode == null ? "—" : promoCode));
  }

  private void sendCode(String email, String code) {
    mailer.send(TemplateKey.CUST_CODE, email.strip(), MailVars.of().put("code", code).put("minutes", EmailCodes.EXPIRE_MINUTES));
  }

  private void log(String emailLc, Long customerId, String ip, boolean ok, String reason, LocalDateTime now) {
    jdbc.update("INSERT INTO customer_login_log (email_lc, customer_id, ip, ok, reason, at_utc) VALUES (?,?,?,?,?,?)", emailLc, customerId, ip, ok, reason, now);
  }

  private String country(String code) {
    if (code == null || !code.strip().matches("[A-Za-z]{2}")) throw new BizException(400, "COUNTRY_INVALID", "请选择国家或地区");
    return code.strip().toUpperCase(Locale.ROOT);
  }

  /** 姓名：可不填；填了就是 1～64 个字（和 customer.name 列长一致），去掉首尾空格（审核页用） */
  static String name(String n) {
    if (n == null) return null;
    String v = n.strip();
    if (v.isEmpty()) return null;
    if (v.codePointCount(0, v.length()) > 64) throw new BizException(400, "NAME_TOO_LONG", "姓名最多 64 个字");
    return v;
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
