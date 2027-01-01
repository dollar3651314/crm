package app.crm.identity.internal;

import app.crm.common.audit.Audit;
import app.crm.common.email.EmailOwners;
import app.crm.common.error.BizException;
import app.crm.common.guard.ExcludedCountries;
import app.crm.common.ratelimit.FixedWindowLimiter;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.common.web.ClientIp;
import app.crm.customer.api.CustomerNo;
import app.crm.customer.api.Customers;
import app.crm.customer.api.Customers.NewCustomer;
import app.crm.customer.api.MaskedName;
import app.crm.funds.api.Wallets;
import app.crm.ib.api.IbInvites;
import app.crm.ib.api.PromoCodes;
import app.crm.identity.api.PortalAuth;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import app.crm.sales.api.SalesRules;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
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
 * 同样的邮箱两个标签页同时提交：验证码只能用一次，后到的验码失败时邮箱已注册就回 409 EMAIL_TAKEN（AC-01-58，B1）；邮箱唯一键是第二道。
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
  private final app.crm.common.param.SysParams params;
  private final EmailOwners owners;
  private final IbInvites invites;
  private final Audit audit;
  /** 注册按来源地址限数（crm-a-batch#1#6）；容器里一定注入，直接 new 的单元用例不设 = 不限 */
  private PortalRegisterIpLimit ipLimit;

  @org.springframework.beans.factory.annotation.Autowired
  void registerIpLimit(PortalRegisterIpLimit l) {
    this.ipLimit = l;
  }

  /** 登录比对密码用的；平时就是 {@link #ENCODER}，用例换成计数的（三种失败都要算一次 BCrypt，耗时一样） */
  private PasswordEncoder encoder = ENCODER;

  public PortalAuthService(Customers customers, Wallets wallets, PromoCodes promos, SalesRules sales, EmailCodes codes, PortalSessions sessions,
      TemplateMailer mailer, FixedWindowLimiter limiter, LoginFailures failures, JdbcTemplate jdbc, PlatformTransactionManager txm, Clock clock,
      ExcludedCountries excluded, app.crm.common.param.SysParams params, EmailOwners owners,
      @Value("${crm.portal.public-url:}") String portalUrl, IbInvites invites, Audit audit) {
    this.invites = invites;
    this.audit = audit;
    this.params = params;
    this.owners = owners;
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
  public void revokeAllSessions(long customerId) {
    sessions.revokeAll(customerId);
  }

  @Override
  public void sendRegisterCode(String email, String country, String ip) {
    registerOpen();
    // G3：国家先查（不查库、不发码、不建验证码记录，AC-01-55）；没带国家的照旧（提交注册时还会再查一次）
    if (country != null) excludedCheck(country(country));
    String emailLc = emailLc(email);
    // crm-a-batch#1#6：这个地址注册成功的数到了上限，验证码也不发（发了也注册不了）
    if (ipLimit != null) ipLimit.check(ip);
    tx.executeWithoutResult(s -> {
      codes.guardProbe(emailLc, ip, "reg-code");
      // 邮箱全系统唯一（Amos 2026-12-18）：员工用着的也回同一句"已注册"，不说是员工（防探测，和已注册客户一模一样）
      if (taken(emailLc)) throw emailTaken();
      String code = codes.issue(emailLc, EmailCodes.REGISTER, ip);
      sendCode(email, code);
    });
  }

  @Override
  public SignedIn register(Registration r, String ip) {
    registerOpen();
    String emailLc = emailLc(r.email());
    codes.guardProbe(emailLc, ip, "reg");
    // crm-a-batch#1#6：按来源地址限注册成功数——在验证码之前查（被拒不用掉验证码），成功提交后才记
    if (ipLimit != null) ipLimit.check(ip);
    String country = country(r.countryCode());
    excludedCheck(country);
    String password = password(r.password());
    String name = name(r.name());
    String lang = lang(r.lang(), true);
    boolean viaLink = promoVia(r.promoVia());
    if (taken(emailLc)) throw emailTaken();
    try {
      codes.verify(emailLc, EmailCodes.REGISTER, r.code(), ip);
    } catch (BizException e) {
      // AC-01-58：两个标签页同时提交，先到的用掉了验证码；后到的验码失败时邮箱已经注册了 → 回"已注册"（不是"验证码不对"）。
      // 不多泄露什么：上面已经对已注册的邮箱回 409 了
      if ("CODE_INVALID".equals(e.code()) && takenByRaceWinner(emailLc)) throw emailTaken();
      throw e;
    }

    // 推广码：提交的码优先（D-Q6、AC-01-53）；不存在、无效（含 IB 被禁用，AC-01-04）就当没填，再看链接 Cookie（AC-01-54）；都没有 = 自然流量。
    // 来源三种（B1）：提交的码带 promoVia=LINK（前端 /promo 失败时）或来自 Cookie → 推广链接；提交的码不带 → 手填推广码
    PromoCodes.Resolved fromBody = promos.resolve(r.promoCode()).orElse(null);
    PromoCodes.Resolved used = fromBody != null ? fromBody : promos.fromToken(r.promoToken()).orElse(null);
    // "邀请下级 IB"链接（第 5 批 B5-6，R-07-05、AC-01-03、09）：Cookie 是邀请链接 → 另外生成 IB 申请单，上级预填邀请人；
    // 推广码一栏改填了别人的码（AC-01-09）→ 上级、销售照手填的码，申请单照样生成、拟定上级仍是邀请人
    PromoCodes.Resolved inviter = promos.inviterFromToken(r.promoToken()).orElse(null);
    String refSource = used == null ? Customers.REF_NATURAL : fromBody != null && !viaLink ? Customers.REF_CODE
        : fromBody == null && inviter != null ? Customers.REF_INVITE : Customers.REF_LINK;
    // 申请单号在事务外取（项目地图第 4 节第 33 条）
    String inviteNo = inviter == null ? null : invites.allocateNo();
    Long parentIb = used == null ? null : used.customerId();
    String promoCode = used == null ? null : used.code();
    // crm-proto-gap-2 新 13：手填了码但无效 → 后台记原文和原因（客户这边照常注册、回应一样，不提示，防探测哪些码有效）；
    // 链接 Cookie 有效时归属照链接，手填的无效码照样记下
    String badPromo = fromBody == null ? promos.whyInvalid(r.promoCode()).orElse(null) : null;

    // 建客户到发会话放在一个事务里；验证码校验在上面、事务外（🔴D）。
    // 密码哈希在事务外先算好（PR #23 联合审查 🟡1）：BCrypt 约 70 毫秒，放在事务里白占着连接。
    // 客户号由 customers.create 在事务里生成（随机、不查库，不借第二个连接；撞号它自己换号重试，用完回 500 不会变成 EMAIL_TAKEN）
    LocalDateTime now = ClockConfig.utc(clock);
    String passwordHash = ENCODER.encode(password);
    SignedIn done = tx.execute(status -> {
      // #177 方向 B（C1）：插客户的外键要给上级 IB 的客户行加共享锁、后面还给上级发站内信 → 事务第一句先锁上级 IB 的客户行
      //（新客户 id 一定比它大，顺序是升序；排在邮箱锁里的普通读之前，规则 15）
      if (parentIb != null) customers.lockForUpdate(parentIb);
      // 邮箱全系统唯一（Amos 2026-12-18）：拿邮箱锁（只拿锁不读表），和同一邮箱的新建员工 / 注册一个接一个（EmailOwners）。
      // 建客户（里面先加锁读查撞号）之后才普通读查员工占没占用（规则 15 #5，crm-rule15-legacy-review#1 🔴1：以前拿锁后先查两张表，快照早于撞号的加锁读）；
      // 客户那半边由客户表邮箱唯一键挡（撞了回同一句"邮箱已被占用"），员工用着 → 整个事务回滚
      owners.claim(emailLc);
      long id;
      try {
        id = customers.create(new NewCustomer(r.email().strip(), emailLc, passwordHash, country, name, parentIb, null, refSource, promoCode, ip, now));
      } catch (DuplicateKeyException e) {
        throw emailTaken();
      }
      if (owners.staffUses(emailLc)) throw emailTaken();
      customers.markEmailVerified(id, now);
      if (badPromo != null) customers.markBadPromo(id, r.promoCode(), badPromo);
      if (lang != null) customers.setPortalLang(id, lang);
      sales.firstSegment(id, used == null ? null : used.ownerSalesId(), country, now);
      wallets.createBoth(id);
      codes.consumeAll(emailLc, EmailCodes.REGISTER);
      String no = customers.get(id).no();
      customerNotice(id, "E-01", "欢迎", "Welcome", "注册成功，下一步完成身份认证。", "Registration complete. Next: verify your identity.", now);
      mailer.send(TemplateKey.CUST_REGISTERED, r.email().strip(), MailVars.of().put("customerNo", CustomerNo.display(no)));
      notifyIb(parentIb, MaskedName.of(name, r.email().strip()), promoCode);
      if (inviter != null) invites.create(inviteNo, id, inviter.customerId(), ip);
      return new SignedIn(sessions.issue(id, ip), id, no);
    });
    if (ipLimit != null) ipLimit.record(ip);
    return done;
  }

  @Override
  public SignedIn login(String email, String password, String ip) {
    return login(email, password, ip, null);
  }

  @Override
  public SignedIn login(String email, String password, String ip, String userAgent) {
    String device = DeviceName.of(userAgent);
    String emailLc = emailLc(email);
    LocalDateTime now = ClockConfig.utc(clock);
    loginIpLimit(ip);
    Customers.Customer c = customers.byEmailLc(emailLc);
    // 账号不存在也走一次 BCrypt，响应时间一样（不能靠时间猜邮箱）
    if (c == null) {
      encoder.matches(password == null ? "" : password, DUMMY_HASH);
      failures.record(null, emailLc, ip, device, "NO_ACCOUNT", now);
      throw badCredentials();
    }
    if (customers.locked(c, now)) {
      // 锁上了也不说（Amos 2026-12-12 裁决 2）：锁定照旧生效，只记一行 LOCKED 日志（不加失败次数、不顺延锁），回同一句 401。
      // 也照样算一次 BCrypt、结果丢掉（PR #23 联合审查 🟡3）：以前直接返回，比"密码错"快约 70 毫秒，靠耗时就能看出这个邮箱存在而且被锁了
      encoder.matches(password == null ? "" : password, DUMMY_HASH);
      failures.record(c.id(), emailLc, ip, device, "LOCKED", now);
      throw badCredentials();
    }
    if (!encoder.matches(password == null ? "" : password, passwordHash(c.id()))) {
      failures.record(c.id(), emailLc, ip, device, "WRONG_PASSWORD", now);
      throw badCredentials();
    }
    if (Customers.DISABLED.equals(c.status())) {
      sessions.revokeAll(c.id());
      throw new BizException(403, "CUSTOMER_DISABLED", "账号已停用，请联系客服");
    }
    return tx.execute(status -> {
      customers.loginOk(c.id(), now);
      log(emailLc, c.id(), ip, device, true, null, now);
      return new SignedIn(sessions.issue(c.id(), ip), c.id(), c.no());
    });
  }

  /** 先到的请求验码后还要算 BCrypt、开事务建客户（约 100 毫秒）：后到的最多等这么久看它建好没有 */
  static final Duration RACE_WAIT = Duration.ofSeconds(3);
  static final Duration RACE_POLL = Duration.ofMillis(100);
  /** 码被验对用掉多久以内才算"可能有别的请求正在建客户" */
  static final Duration RACE_RECENT = Duration.ofSeconds(30);

  /**
   * AC-01-58：验码失败后，邮箱已经注册了就算"已注册"。码是 {@link #RACE_RECENT} 内被别的请求验对用掉的（{@link EmailCodes#consumedRecently}），
   * 而客户还没建好，就等先到的那个（最多 {@link #RACE_WAIT}）。码不对、过期、错满作废的（最近一条没被验对用掉）不等。
   */
  private boolean takenByRaceWinner(String emailLc) {
    if (customers.byEmailLc(emailLc) != null) return true;
    if (!codes.consumedRecently(emailLc, EmailCodes.REGISTER, RACE_RECENT)) return false;
    long deadline = System.nanoTime() + RACE_WAIT.toNanos();
    while (System.nanoTime() < deadline) {
      try {
        Thread.sleep(RACE_POLL.toMillis());
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        return false;
      }
      if (customers.byEmailLc(emailLc) != null) return true;
    }
    return false;
  }

  /** 预检（不加锁）：已是客户，或有没作废的员工用着（Amos 2026-12-18 邮箱全系统唯一）。挡不住并发，并发靠事务里的 {@link EmailOwners#claim} */
  private boolean taken(String emailLc) {
    return customers.byEmailLc(emailLc) != null || owners.staffUses(emailLc);
  }

  private static BizException emailTaken() {
    return new BizException(409, "EMAIL_TAKEN", "这个邮箱已注册，去登录");
  }

  private void excludedCheck(String country) {
    if (excluded.contains(country)) throw new BizException(400, "COUNTRY_EXCLUDED", "暂不对你所在的国家和地区提供服务");
  }

  /** 门户语言：只许 zh / en（R-01-09）；allowNull 时空就是没给 */
  static String lang(String lang, boolean allowNull) {
    if (lang == null && allowNull) return null;
    if ("zh".equals(lang) || "en".equals(lang)) return lang;
    throw new BizException(400, "LANG_INVALID", "语言只能是中文或英文");
  }

  /** promoVia 只认空和 LINK（方案 6.2"来源"），别的 400 */
  static boolean promoVia(String via) {
    if (via == null) return false;
    if ("LINK".equals(via)) return true;
    throw new BizException(400, "PROMO_VIA_INVALID", "推广来源不对");
  }

  /** 登录失败一律 401 + 同一句话：分不出是邮箱没注册、密码错还是被锁（Amos 2026-12-12 裁决 2） */
  private static BizException badCredentials() {
    return new BizException(401, "BAD_CREDENTIALS", "邮箱或密码错误，或尝试太多次请稍后再试");
  }

  @Override
  @Transactional
  public java.util.Optional<String> rememberPromo(String code, String ip) {
    // 先限次再查库（第 2 轮 🟡7）：不登录的接口，不限次就能一直打库
    anonLimit("promo", ip);
    return promos.remember(code, ip);
  }

  @Override
  @Transactional
  public java.util.Optional<String> rememberInvite(String inviteCode, String ip) {
    anonLimit("promo", ip);
    return promos.rememberInvite(inviteCode, ip);
  }

  /** 不登录的推广类接口按 IP 限次：和登录一样先计汇总层，超了直接拒、不再给每个地址建键（Redis 里的键数有上限）；Redis 不可用 503 */
  private void anonLimit(String prefix, String ip) {
    try {
      FixedWindowLimiter.Result w = limiter.hit(prefix + ":ipw:" + ClientIp.wideKey(ip), PROMO_WIDE_PER_MINUTE, Duration.ofMinutes(1));
      if (!w.allowed()) throw promoTooFrequent(w.retryAfterSeconds());
      FixedWindowLimiter.Result r = limiter.hit(prefix + ":ip:" + ClientIp.rateKey(ip), PROMO_IP_PER_MINUTE, Duration.ofMinutes(1));
      if (!r.allowed()) throw promoTooFrequent(r.retryAfterSeconds());
    } catch (FixedWindowLimiter.Unavailable e) {
      throw new BizException(503, "LIMITER_UNAVAILABLE", "系统繁忙，请稍后再试");
    }
  }

  @Override
  public java.util.Optional<Referrer> referrer(String promoToken, String ip) {
    // 没带 Cookie 不查库也不计数：注册页每次打开都会问一次
    if (promoToken == null || promoToken.isBlank()) return java.util.Optional.empty();
    anonLimit("ref", ip);
    return promos.fromToken(promoToken).map(r -> new Referrer(MaskedName.of(r.ibName(), r.ibEmail()), r.code()));
  }

  /** 发码后多少秒能重发（{@link EmailCodes} 里同一邮箱 60 秒间隔） */
  static final int RESEND_SECONDS = 60;

  @Override
  public Config config() {
    return new Config(excluded.codes().stream().sorted().toList(), EmailCodes.EXPIRE_MINUTES, RESEND_SECONDS, registerPausedReason().orElse(""));
  }

  /** 应急开关"注册"关着时的原因（AC-01-06）；开着 = 空 */
  public java.util.Optional<String> registerPausedReason() {
    return params.get(app.crm.common.param.SysParams.REGISTER_PAUSED).filter(v -> !v.isBlank());
  }

  /** 超管关 / 开注册（应急开关，XT-05 ★）：关要写原因（就是给访客看的那句话），开 = 清空 */
  public void setRegisterPaused(boolean paused, String reason, long staffId) {
    params.set(app.crm.common.param.SysParams.REGISTER_PAUSED, paused ? reason : "", staffId);
  }

  /** AC-01-06：注册关着时发验证码、提交注册都拒（403 REGISTER_PAUSED，message 是超管写的原因）；登录、找回密码不受影响 */
  private void registerOpen() {
    java.util.Optional<String> why = registerPausedReason();
    if (why.isPresent()) throw new BizException(403, "REGISTER_PAUSED", why.get());
  }

  @Override
  @Transactional
  public void setLang(long customerId, String lang) {
    customers.setPortalLang(customerId, lang(lang, false));
  }

  @Override
  public Profile profile(long customerId) {
    Customers.Customer c = customers.get(customerId);
    String referrer = null;
    if (c.parentIbId() != null) {
      try {
        Customers.Customer ib = customers.get(c.parentIbId());
        referrer = MaskedName.of(ib.name(), ib.email());
      } catch (BizException e) {
        referrer = null;
      }
    }
    var m = sales.manager(c.salesId());
    return new Profile(c.name(), referrer, m.map(SalesRules.Manager::name).orElse(null), m.map(SalesRules.Manager::email).orElse(null),
        customers.portalLang(customerId));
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
  public void sendWithdrawCode(long customerId, String ip) {
    app.crm.customer.api.Customers.Customer c = customers.get(customerId);
    String emailLc = c.email().strip().toLowerCase(java.util.Locale.ROOT);
    codes.guardProbe(emailLc, ip, "withdraw-code");
    String code = codes.issue(emailLc, EmailCodes.WITHDRAW, ip);
    sendCode(c.email(), code);
  }

  @Override
  public long checkWithdrawCode(long customerId, String code, String ip) {
    app.crm.customer.api.Customers.Customer c = customers.get(customerId);
    return codes.check(c.email().strip().toLowerCase(java.util.Locale.ROOT), EmailCodes.WITHDRAW, code, ip);
  }

  @Override
  public void consumeWithdrawCode(long codeId) {
    codes.consume(codeId);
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
      if (c == null) throw EmailCodes.invalid(EmailCodes.WRONG);
      LocalDateTime now = ClockConfig.utc(clock);
      jdbc.update("UPDATE customer SET password_hash = ?, failed_count = 0, locked_until = NULL, updated_at = ? WHERE id = ?", passwordHash, now, c.id());
      sessions.revokeAll(c.id());
      codes.consumeAll(emailLc, EmailCodes.RESET);
      // AC-36-04：客户改密码记一条审计，密码只写"已改"（Audit.SENSITIVE）；找回密码和"我的 › 安全"改密码走的都是这里（crm-proto-gap#1）
      audit.write(new Audit.Entry(new Audit.Actor(Audit.ActorType.CUSTOMER, c.id(), c.auditName()), "客户资料", "customer", c.no(), "改登录密码",
          Map.of(), Map.of("password", Audit.CHANGED), Map.of(), ip, null, false));
      // crm-pwd-notify#1：同一事务写进发信队列（改密码回滚就不发）；只写时间和 IP 大致范围，不带任何链接
      String area = ipArea(ip);
      MailVars vars = MailVars.of().put("time", ServerTime.toWall(now.toInstant(ZoneOffset.UTC)).format(MINUTE));
      mailer.send(TemplateKey.CUST_PASSWORD_CHANGED, c.email(), area == null ? vars.put("ipArea", "未知", "unknown") : vars.put("ipArea", area));
    });
  }

  private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

  /**
   * 安全通知里的"IP 大致范围"（crm-pwd-notify#1）：IPv4 写到 /24、IPv6 写到 /48（和登录汇总限流同一口径 {@link ClientIp#wideKey}），
   * 不写完整 IP；不是合法 IP 字面量（取不到）的回 null，信里写"未知"。没有 GeoIP 库，所以不写城市。
   */
  static String ipArea(String ip) {
    if (ip == null) return null;
    String w = ClientIp.wideKey(ip);
    return w.equals(ip) ? null : w; // wideKey 认不出的原样返回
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

  private void customerNotice(long customerId, String event, String titleZh, String titleEn, String bodyZh, String bodyEn, LocalDateTime now) {
    jdbc.update("INSERT INTO customer_notice (customer_id, event, title_zh, title_en, body_zh, body_en, created_at) VALUES (?,?,?,?,?,?,?)", customerId,
        event, titleZh, titleEn, bodyZh, bodyEn, now);
  }

  /**
   * IB 收到站内信 + 邮件（AC-01-01）。<b>收件人是 IB 本人</b>（{@code promo_link.ib_id} 指向 ib_node，解析出来的是 IB 的客户号）：
   * 以前把 ib_node.id 当客户号，新客户的客户号会发给一个无关客户（PR-③ 返工 🔴6）。节点对应的客户不存在时只记日志，不影响注册。
   */
  private void notifyIb(Long ibCustomerId, String maskedName, String promoCode) {
    if (ibCustomerId == null) return;
    Customers.Customer ib;
    try {
      ib = customers.get(ibCustomerId);
    } catch (BizException e) {
      org.slf4j.LoggerFactory.getLogger(PortalAuthService.class).warn("IB 节点对应的客户不存在，跳过新客户通知（ibCustomerId={}）", ibCustomerId);
      return;
    }
    // 不带新客户的客户号（C162、G12）：只给打码名；邮件用新模板键 CUST_IB_NEW_REFERRAL（旧键 CUST_IB_NEW_CUSTOMER 不再发送）
    customerNotice(ibCustomerId, "E-02", "你有新客户注册", "You have a new customer", "新客户 " + maskedName + " 已通过你的推广链接注册。",
        "A new customer " + maskedName + " registered through your promotion link.", ClockConfig.utc(clock));
    mailer.send(TemplateKey.CUST_IB_NEW_REFERRAL, ib.email(), MailVars.of().put("maskedName", maskedName).put("promoCode", promoCode == null ? "—" : promoCode));
  }

  private void sendCode(String email, String code) {
    mailer.send(TemplateKey.CUST_CODE, email.strip(), MailVars.of().put("code", code).put("minutes", EmailCodes.EXPIRE_MINUTES));
  }

  private void log(String emailLc, Long customerId, String ip, String device, boolean ok, String reason, LocalDateTime now) {
    jdbc.update("INSERT INTO customer_login_log (email_lc, customer_id, ip, device, ok, reason, at_utc) VALUES (?,?,?,?,?,?,?)", emailLc, customerId, ip, device, ok, reason,
        now);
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
