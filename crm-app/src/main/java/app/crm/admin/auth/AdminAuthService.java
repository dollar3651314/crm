package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.error.BizException;
import app.crm.common.guard.ProductionGuard;
import app.crm.common.ratelimit.FixedWindowLimiter;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.common.web.ClientIp;
import app.crm.common.web.TrustedProxies;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.LimiterDownAlert;
import app.crm.notify.api.TemplateMailer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 员工登录（说明书 R-14-06、R-14-07、R-14-11；技术方案 8.1、11.7）：IP 白名单 → 密码 → 2FA（TOTP）。
 * <ul>
 *   <li>按 IP 限次：同一 IP（IPv6 按 /64）每整分钟最多试 20 次（密码一步、2FA 一步都算），超了不验密码、提示"操作太频繁，请 x 分钟后再试"，
 *       不计入账号的错误次数；Redis 出故障时放行（没有按 IP 的限次，账号锁定照常），记警告。</li>
 *   <li>锁定：密码错、2FA 错计入同一个计数（按账号存库，换 IP 接着算），连续 5 次锁 15 分钟，锁定期间输对也不让进，提示剩余分钟数。</li>
 *   <li>密码对了发一张 10 分钟的"登录凭据"（只存 SHA-256），下一步拿它输 2FA；被重置过 2FA 的，凭据用途是"重新绑定"。</li>
 *   <li>会话：服务端会话表（只存令牌 SHA-256），登录满 12 小时、空闲满 30 分钟（按最后一次请求的时刻）都要重新登录。</li>
 *   <li>每次结果进 {@code login_log}（成功 / 白名单外 / 密码错 / 2FA 错 / 已锁定 / 重置已过期 / 未激活），失败另记一条审计（SJ-5）。</li>
 * </ul>
 * 时间一律取 crm 时钟（UTC），测试用可设定时钟。
 */
@Service
public class AdminAuthService {
  private static final Logger log = LoggerFactory.getLogger(AdminAuthService.class);

  static final int MAX_FAILED = 5;
  static final Duration LOCK = Duration.ofMinutes(15);
  static final Duration TICKET_TTL = Duration.ofMinutes(10);
  public static final Duration SESSION_TTL = Duration.ofHours(12);
  public static final Duration IDLE = Duration.ofMinutes(30);
  public static final Duration RESET_TTL = Duration.ofHours(24);
  static final long LOGIN_PER_IP_PER_MINUTE = 20;
  /** 同一 IPv4 /24、IPv6 /48 每整分钟合计（先查这一层，超了不再建 /64 的键；PR #8 运维安全复审 🟡4） */
  static final long LOGIN_PER_WIDE_PER_MINUTE = 100;
  static final String CATEGORY = "账号与权限";
  static final String ISSUER = "crm 内部后台";

  /**
   * 密码这一步的结果：下一步做什么（TOTP 输 2FA / REBIND 重新绑定）和凭据。重新绑定时另给打码的邮箱（验证码发到哪）和截止时刻
   * （重置后 24 小时，服务器时间 {@code yyyy-MM-dd HH:mm}，PR #8 产品审查 🟡2）。
   */
  public record Step(String next, String ticket, String maskedEmail, String rebindDeadline) {
    static Step totp(String ticket) {
      return new Step("TOTP", ticket, null, null);
    }
  }

  private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

  /** 重新绑定的截止时刻，按服务器时间（MT5 服务器的墙上时间，和前端顶栏"服务器时间 GMT+2"一致），截到分钟 */
  static String deadline(LocalDateTime resetAtUtc) {
    return ServerTime.toWall(resetAtUtc.plus(RESET_TTL).toInstant(ZoneOffset.UTC)).format(MINUTE);
  }

  /** 登录成功：会话令牌原值只在这里出现一次，写进 Cookie */
  public record Login(String token, long staffId, String name) {}

  /** 重新绑定时给前端的新密钥（只在验过邮箱验证码之后给一次） */
  public record NewSecret(String otpauthUri, String manualKey) {}

  private final StaffAuthRepo repo;
  private final Audit audit;
  private final TemplateMailer mail;
  private final FixedWindowLimiter limiter;
  private final ActivityStore activity;
  private final TotpCipher cipher;
  private final Clock clock;
  private final TrustedProxies proxies;
  private final boolean production;
  private final AtomicLong lastWarn = new AtomicLong(Long.MIN_VALUE / 2);

  private final TeamRepo teams;
  /**
   * 凭据那几步（输 2FA、重新绑定 2FA）的事务（LockOrder 规则 15 #19，"RR 快照早于加锁"）：凭据先在事务外看一眼拿员工号，
   * 事务第一句就是锁员工行，锁上后再核对凭据。以前在事务里先读凭据，快照定在锁员工行之前：锁员工行时等着的"发验证码"刚插的新码，
   * 锁上后读最新验证码读不到，按旧码判对错（还给旧码记一次错）。
   */
  private final TransactionTemplate tx;
  /** 员工邮箱验证码的限流服务不可用告警（crm-batch-b#1 遗留 资金 B7；只有这一条路径用，10 分钟一封按本服务计） */
  private final LimiterDownAlert downAlert;

  AdminAuthService(StaffAuthRepo repo, Audit audit, TemplateMailer mail, FixedWindowLimiter limiter, ActivityStore activity, TotpCipher cipher, Clock clock,
      TrustedProxies proxies, Environment env, TeamRepo teams, PlatformTransactionManager txm) {
    this.tx = new TransactionTemplate(txm);
    this.downAlert = new LimiterDownAlert(mail, txm, clock);
    this.teams = teams;
    this.proxies = proxies;
    this.production = ProductionGuard.isProduction(env);
    this.repo = repo;
    this.audit = audit;
    this.mail = mail;
    this.limiter = limiter;
    this.activity = activity;
    this.cipher = cipher;
    this.clock = clock;
  }

  private LocalDateTime now() {
    return ClockConfig.utc(clock);
  }

  private static long minutesLeft(LocalDateTime now, LocalDateTime until) {
    long s = Duration.between(now, until).toSeconds();
    return Math.max(1, (s + 59) / 60);
  }

  // ---------------------------------------------------------------- 白名单、限次

  /**
   * 后台 IP 白名单（PR #8 运维安全 🔴1、🟡5）：
   * <ul>
   *   <li>客户端 IP 是"真实 IP 已经丢了"的地址（Docker 网桥网关，{@link TrustedProxies#unreliable}）：生产拒绝（503）并记 ERROR；测试环境记警告、照常走。</li>
   *   <li>白名单为空：测试环境不限制（原型 v6），每分钟最多记一次警告；生产拒绝并记 ERROR（生产至少要有一行）。</li>
   *   <li>格式不对的行跳过并记 ERROR（写明是第几行），不让一行写错把所有人（包括超管）都关在外面；启动时另有 {@link IpAllowCheck} 整表校验。</li>
   * </ul>
   */
  public boolean ipAllowed(String ip) {
    if (proxies.unreliable(ip)) {
      if (production) {
        log.error("取不到真实客户端 IP（看到的是 {}，入口代理没配好）：生产拒绝后台登录", ip);
        throw new BizException(503, "CLIENT_IP_UNKNOWN", "取不到你的真实 IP（入口代理没配好），后台暂时不能登录。请联系管理员。已记日志。");
      }
      warnEveryMinute("取不到真实客户端 IP（看到的是 " + ip + "）：白名单和按 IP 限次这时不可靠（测试环境放行）");
    }
    List<StaffAuthRepo.IpRow> rows = repo.ipAllow();
    if (rows.isEmpty()) {
      if (production) {
        log.error("生产的后台 IP 白名单是空的：拒绝后台登录（生产至少要有一行）");
        return false;
      }
      warnEveryMinute("后台 IP 白名单是空的：不限制（测试环境）");
      return true;
    }
    boolean anyValid = false;
    for (StaffAuthRepo.IpRow row : rows) {
      Optional<IpRanges> r = IpAllowCheck.parseRow(row.cidr());
      if (r.isEmpty()) {
        log.error("后台 IP 白名单第 {} 行（id={}）格式不对，已跳过", rows.indexOf(row) + 1, row.id());
        continue;
      }
      anyValid = true;
      if (r.get().contains(ip)) return true;
    }
    if (!anyValid) log.error("后台 IP 白名单没有一行格式对：所有人都进不来，按项目地图第 16 条改库恢复");
    return false;
  }

  private void warnEveryMinute(String msg) {
    long now = clock.millis();
    long last = lastWarn.get();
    if (now - last >= 60_000 && lastWarn.compareAndSet(last, now)) log.warn(msg);
  }

  /**
   * 同一 IP 每整分钟 20 次（R-14-07、P23）；超了抛 429。先按 /24（IPv6 /48）合计 100 次查一层，超了直接拒，不再给这个地址建键：
   * 写满 Redis 要同时有上千个 /24 或 /48，比只按 /64 计数难得多（PR #8 运维安全复审 🟡4；写满时仍按"限流服务不可用"放行并记 ERROR）。
   * Redis 出故障时放行（11.7）。
   */
  void limitLogin(String ip) {
    FixedWindowLimiter.Result r;
    try {
      r = limiter.hit("rl:login:w:" + ClientIp.wideKey(ip), LOGIN_PER_WIDE_PER_MINUTE, Duration.ofMinutes(1));
      if (r.allowed()) r = limiter.hit("rl:login:" + ClientIp.rateKey(ip), LOGIN_PER_IP_PER_MINUTE, Duration.ofMinutes(1));
    } catch (FixedWindowLimiter.Unavailable e) {
      log.warn("Redis 不可用：这段时间没有按 IP 的登录限次（账号锁定照常）");
      return;
    }
    if (!r.allowed()) {
      long m = Math.max(1, (r.retryAfterSeconds() + 59) / 60);
      throw new BizException(429, "RATE_LIMITED", "操作太频繁，请 " + m + " 分钟后再试", Map.of("retryAfterSeconds", r.retryAfterSeconds(), "minutes", m));
    }
  }

  private void failAudit(StaffAuthRepo.Staff s, String emailLc, String ip, String result) {
    Map<String, Object> extra = new LinkedHashMap<>();
    extra.put("result", result);
    if (s == null) extra.put("email", maskEmail(emailLc));
    audit.write(new Entry(s == null ? new Actor(Audit.ActorType.STAFF, null, "未知") : Actor.staff(s.id(), s.name()), CATEGORY, "staff",
        s == null ? null : String.valueOf(s.id()), "登录失败", null, null, extra, ip, null, false));
  }

  /** 日志里的邮箱打码（MG-7）：r***@example.com */
  static String maskEmail(String e) {
    if (e == null) return null;
    int at = e.indexOf('@');
    return at <= 0 ? "***" : e.charAt(0) + "***" + e.substring(at);
  }

  private void denyIp(StaffAuthRepo.Staff s, String emailLc, String ip) {
    repo.loginLog(s == null ? null : s.id(), emailLc, now(), ip, "IP_DENIED");
    failAudit(s, emailLc, ip, "IP_DENIED");
    throw new BizException(403, "IP_DENIED", "登录被拒：你的 IP " + ip + " 不在白名单。请联系管理员。已记日志。", Map.<String, Object>of("ip", ip));
  }

  private void failed(StaffAuthRepo.Staff s, String ip, String result) {
    LocalDateTime now = now();
    int n = s.failedCount() + 1;
    boolean lock = n >= MAX_FAILED;
    repo.setFailed(s.id(), lock ? 0 : n, lock ? now.plus(LOCK) : null);
    repo.loginLog(s.id(), s.emailLc(), now, ip, result);
    failAudit(s, s.emailLc(), ip, result);
    if (lock) throw locked(now, now.plus(LOCK));
  }

  private static BizException locked(LocalDateTime now, LocalDateTime until) {
    long m = minutesLeft(now, until);
    return new BizException(423, "LOCKED", "失败次数过多，账号已锁定，请 " + m + " 分钟后再试", Map.of("minutes", m));
  }

  private void checkLocked(StaffAuthRepo.Staff s, String ip) {
    LocalDateTime now = now();
    if (s.lockedUntil() != null && s.lockedUntil().isAfter(now)) {
      repo.loginLog(s.id(), s.emailLc(), now, ip, "LOCKED");
      failAudit(s, s.emailLc(), ip, "LOCKED");
      throw locked(now, s.lockedUntil());
    }
  }

  private boolean resetExpired(StaffAuthRepo.Staff s) {
    return s.totpResetAt() != null && !now().isBefore(s.totpResetAt().plus(RESET_TTL));
  }

  // ---------------------------------------------------------------- 第一步：密码

  @Transactional(noRollbackFor = BizException.class)
  public Step password(String email, String password, String ip) {
    limitLogin(ip);
    String emailLc = email == null ? "" : email.strip().toLowerCase(Locale.ROOT);
    StaffAuthRepo.Staff found = emailLc.isEmpty() ? null : repo.byEmail(emailLc);
    if (!ipAllowed(ip)) denyIp(found, emailLc, ip);
    if (found == null) {
      Passwords.matches(password == null ? "" : password, Passwords.DUMMY_HASH);
      repo.loginLog(null, emailLc, now(), ip, "BAD_PASSWORD");
      failAudit(null, emailLc, ip, "BAD_PASSWORD");
      throw badCredentials();
    }
    StaffAuthRepo.Staff s = repo.byIdForUpdate(found.id());
    checkLocked(s, ip);
    if (!Passwords.matches(password, s.passwordHash())) {
      failed(s, ip, "BAD_PASSWORD");
      throw badCredentials();
    }
    if (!"ACTIVE".equals(s.status())) {
      repo.loginLog(s.id(), emailLc, now(), ip, "NOT_ACTIVE");
      failAudit(s, emailLc, ip, "NOT_ACTIVE");
      throw "DISABLED".equals(s.status()) ? new BizException(403, "NOT_ACTIVE", "这个账号已被禁用，不能登录", Map.<String, Object>of("reason", "DISABLED"))
          : new BizException(403, "NOT_ACTIVE", "还没激活：请先打开邀请邮件设置密码并绑 2FA", Map.<String, Object>of("reason", "INVITED"));
    }
    if (s.totpResetAt() != null) {
      if (resetExpired(s)) {
        repo.loginLog(s.id(), emailLc, now(), ip, "RESET_EXPIRED");
        failAudit(s, emailLc, ip, "RESET_EXPIRED");
        throw new BizException(403, "RESET_EXPIRED", "2FA 重置已过期，请联系超管");
      }
      return new Step("REBIND", ticket(s.id(), "REBIND", ip), maskEmail(s.emailLc()), deadline(s.totpResetAt()));
    }
    if (s.totpSecretEnc() == null) {
      // 在职却没有 2FA 密钥（不该出现）：按未激活拒绝，不让绕过 2FA
      repo.loginLog(s.id(), emailLc, now(), ip, "NOT_ACTIVE");
      failAudit(s, emailLc, ip, "NOT_ACTIVE");
      throw new BizException(403, "NOT_ACTIVE", "还没绑 2FA，请联系超管", Map.<String, Object>of("reason", "NO_2FA"));
    }
    return Step.totp(ticket(s.id(), "TOTP", ip));
  }

  private static BizException badCredentials() {
    return new BizException(401, "BAD_CREDENTIALS", "邮箱或密码不对（连续 5 次锁 15 分钟）");
  }

  private String ticket(long staffId, String purpose, String ip) {
    String t = Tokens.newToken();
    LocalDateTime now = now();
    repo.insertTicket(Tokens.sha256(t), staffId, purpose, now, now.plus(TICKET_TTL), ip);
    return t;
  }

  /**
   * 原来是 {@code @Transactional(noRollbackFor = BizException.class)}：业务拒绝（记了失败次数、登录日志）照样提交，提交后再抛。
   * 事务里第一句是锁员工行（员工号来自事务外看的凭据），锁上后再核对一遍凭据（{@link #lockedTicket}）
   */
  private <T> T underStaffLock(java.util.function.Supplier<T> body) {
    Object[] out = {null};
    BizException[] refused = {null};
    tx.executeWithoutResult(st -> {
      try {
        out[0] = body.get();
      } catch (BizException e) {
        refused[0] = e;
      }
    });
    if (refused[0] != null) throw refused[0];
    @SuppressWarnings("unchecked")
    T r = (T) out[0];
    return r;
  }

  /** 锁上员工行之后再核对凭据：员工号和事务外看的那一眼不同（不会发生）也按"请重新输入密码" */
  private StaffAuthRepo.Ticket lockedTicket(String ticket, String purpose, long staffId) {
    StaffAuthRepo.Ticket t = validTicket(ticket, purpose);
    if (t.staffId() != staffId) throw new BizException(401, "TICKET_INVALID", "登录已过期，请重新输入密码");
    return t;
  }

  /** 取有效的登录凭据：没有、过期、用过、用途不对都按"请重新输入密码" */
  private StaffAuthRepo.Ticket validTicket(String ticket, String purpose) {
    StaffAuthRepo.Ticket t = ticket == null || ticket.isBlank() ? null : repo.ticket(Tokens.sha256(ticket.strip()));
    if (t == null || t.usedAt() != null || !t.expiresAt().isAfter(now()) || !purpose.equals(t.purpose())) {
      throw new BizException(401, "TICKET_INVALID", "登录已过期，请重新输入密码");
    }
    return t;
  }

  // ---------------------------------------------------------------- 第二步：2FA

  public Login totp(String ticket, String code, String ip) {
    limitLogin(ip);
    long staffId = validTicket(ticket, "TOTP").staffId();
    return underStaffLock(() -> totpTx(ticket, code, ip, staffId));
  }

  private Login totpTx(String ticket, String code, String ip, long staffId) {
    StaffAuthRepo.Staff s = repo.byIdForUpdate(staffId);
    StaffAuthRepo.Ticket t = lockedTicket(ticket, "TOTP", staffId);
    if (!ipAllowed(ip)) denyIp(s, s.emailLc(), ip);
    checkLocked(s, ip);
    if (!"ACTIVE".equals(s.status()) || s.totpSecretEnc() == null || s.totpResetAt() != null) {
      throw new BizException(401, "TICKET_INVALID", "登录已过期，请重新输入密码");
    }
    long step = Totp.verify(cipher.decrypt(s.id(), s.totpSecretEnc()), code, clock.instant(), s.totpLastStep());
    if (step < 0) {
      failed(s, ip, "BAD_TOTP");
      throw new BizException(401, "BAD_TOTP", "2FA 码不对或已过期，请看 Authenticator 上最新的码");
    }
    // 条件更新：同一张凭据并发两个请求（分别带当前档和下一档的码）时只有一个用得掉（PR #8 测试审查 🟡1）
    if (!repo.useTicket(t.hash(), now())) throw new BizException(401, "TICKET_INVALID", "登录已过期，请重新输入密码");
    repo.loginOk(s.id(), step, now());
    return startSession(s, ip);
  }

  private Login startSession(StaffAuthRepo.Staff s, String ip) {
    LocalDateTime now = now();
    String token = Tokens.newToken();
    String hash = Tokens.sha256(token);
    repo.insertSession(hash, s.id(), now, now.plus(SESSION_TTL), ip);
    activity.set(hash, clock.instant());
    repo.loginLog(s.id(), s.emailLc(), now, ip, "SUCCESS");
    return new Login(token, s.id(), s.name());
  }

  // ---------------------------------------------------------------- 重新绑定 2FA（R-14-11、N17 ②）

  /** 事务里第一句：锁员工行（员工号来自事务外看的凭据） */
  private StaffAuthRepo.Staff rebindStaff(long staffId, String ip) {
    StaffAuthRepo.Staff s = repo.byIdForUpdate(staffId);
    if (!ipAllowed(ip)) denyIp(s, s.emailLc(), ip);
    if (!"ACTIVE".equals(s.status()) || s.totpResetAt() == null) throw new BizException(401, "TICKET_INVALID", "登录已过期，请重新输入密码");
    if (resetExpired(s)) throw new BizException(403, "RESET_EXPIRED", "2FA 重置已过期，请联系超管");
    return s;
  }

  /**
   * 发邮箱验证码（6 位、5 分钟、错 5 次作废，码只存哈希）。员工单独一组计数（11.7"员工"一行）：同一员工 60 秒 1 次、每整点小时 10 封；
   * 按 IP（IPv6 按 /64）和客户共用：每整分钟 10 封、每整点小时 100 封。限流服务出故障时不放行，提示"系统繁忙，请稍后再试"。
   */
  public void sendRebindCode(String ticket, String ip) {
    long staffId = validTicket(ticket, "REBIND").staffId();
    underStaffLock(() -> {
      sendRebindCodeTx(ticket, ip, staffId);
      return null;
    });
  }

  private void sendRebindCodeTx(String ticket, String ip, long staffId) {
    StaffAuthRepo.Staff s = rebindStaff(staffId, ip);
    lockedTicket(ticket, "REBIND", staffId);
    String ipk = ClientIp.rateKey(ip);
    try {
      if (!limiter.once("vc:staff60:" + s.id(), Duration.ofSeconds(60))) {
        throw new BizException(429, "RATE_LIMITED", "60 秒内只能发一次，请稍后再试", Map.of("retryAfterSeconds", 60, "minutes", 1));
      }
      for (var c : List.of(new Object[] {"vc:staff:" + s.id(), 10L, Duration.ofHours(1)}, new Object[] {"vc:ip:" + ipk + ":m", 10L, Duration.ofMinutes(1)},
          new Object[] {"vc:ip:" + ipk + ":h", 100L, Duration.ofHours(1)})) {
        FixedWindowLimiter.Result r = limiter.hit((String) c[0], (Long) c[1], (Duration) c[2]);
        if (!r.allowed()) {
          long m = Math.max(1, (r.retryAfterSeconds() + 59) / 60);
          throw new BizException(429, "RATE_LIMITED", "操作太频繁，请 " + m + " 分钟后再试", Map.of("retryAfterSeconds", r.retryAfterSeconds(), "minutes", m));
        }
      }
    } catch (FixedWindowLimiter.Unavailable e) {
      log.warn("Redis 不可用：员工邮箱验证码不发（11.7）");
      // crm-batch-b#1（遗留 资金 B7）：同时发告警（同一路径 10 分钟一封，另开事务）
      downAlert.fire("员工邮箱验证码（重新绑定 2FA）", "staff email codes (2FA re-bind)");
      throw new BizException(503, "BUSY", "系统繁忙，请稍后再试");
    }
    String code = Tokens.sixDigits();
    LocalDateTime now = now();
    repo.insertEmailCode(s.id(), Tokens.sha256(code), now, now.plusMinutes(5));
    mail.send(TemplateKey.STAFF_CODE, s.email(), MailVars.of().put("code", code));
  }

  /** 验邮箱验证码：对了才生成新密钥（加密存成"待绑定"），返回扫码地址 */
  public NewSecret verifyRebindCode(String ticket, String code, String ip) {
    long staffId = validTicket(ticket, "REBIND").staffId();
    return underStaffLock(() -> verifyRebindCodeTx(ticket, code, ip, staffId));
  }

  private NewSecret verifyRebindCodeTx(String ticket, String code, String ip, long staffId) {
    StaffAuthRepo.Staff s = rebindStaff(staffId, ip);
    StaffAuthRepo.Ticket t = lockedTicket(ticket, "REBIND", staffId);
    StaffAuthRepo.EmailCode c = repo.latestCode(s.id());
    LocalDateTime now = now();
    if (c == null || c.usedAt() != null || !c.expiresAt().isAfter(now) || c.attempts() >= 5) {
      throw new BizException(400, "EMAIL_CODE_EXPIRED", "验证码已失效，请重新发送");
    }
    if (code == null || !Tokens.sameHash(Tokens.sha256(code.strip()), c.codeHash())) {
      repo.codeAttempt(c.id());
      throw new BizException(400, "BAD_EMAIL_CODE", "邮箱验证码不对，请重新输入");
    }
    repo.codeUsed(c.id(), now);
    repo.ticketEmailVerified(t.hash(), now);
    byte[] secret = Totp.newSecret();
    repo.setPending(s.id(), cipher.encrypt(s.id(), secret));
    return new NewSecret(Totp.otpauthUri(ISSUER, s.email(), secret), Totp.base32(secret));
  }

  /** 输新 Authenticator 上的码：对了把新密钥换上去、清掉重置标记、发"你的 2FA 已重新绑定"，然后照原型回到"输 2FA 登录"那一步 */
  public Step confirmRebind(String ticket, String code, String ip) {
    long staffId = validTicket(ticket, "REBIND").staffId();
    return underStaffLock(() -> confirmRebindTx(ticket, code, ip, staffId));
  }

  private Step confirmRebindTx(String ticket, String code, String ip, long staffId) {
    StaffAuthRepo.Staff s = rebindStaff(staffId, ip);
    StaffAuthRepo.Ticket t = lockedTicket(ticket, "REBIND", staffId);
    if (t.emailVerifiedAt() == null || s.totpPendingEnc() == null) throw new BizException(400, "EMAIL_CODE_REQUIRED", "请先验邮箱验证码");
    checkLocked(s, ip);
    byte[] pending = cipher.decrypt(s.id(), s.totpPendingEnc());
    long step = Totp.verify(pending, code, clock.instant(), null);
    if (step < 0) {
      failed(s, ip, "BAD_TOTP");
      throw new BizException(401, "BAD_TOTP", "2FA 码不对或已过期，请看 Authenticator 上最新的码");
    }
    LocalDateTime now = now();
    if (!repo.useTicket(t.hash(), now)) throw new BizException(401, "TICKET_INVALID", "登录已过期，请重新输入密码");
    repo.rebound(s.id(), cipher.encrypt(s.id(), pending), step);
    audit.write(new Entry(Actor.staff(s.id(), s.name()), CATEGORY, "staff", String.valueOf(s.id()), "重新绑定 2FA", Map.of("2fa", "待重新绑定"),
        Map.of("2fa", Audit.CHANGED), Map.of("emailCode", "已验"), ip, null, false));
    mail.send(TemplateKey.E49_REBOUND, s.email(), MailVars.of());
    return Step.totp(ticket(s.id(), "TOTP", ip));
  }

  // ---------------------------------------------------------------- 会话

  /** 失效的原因：给前端分"空闲 / 满 12 小时 / 被作废" */
  static final class SessionInvalid extends BizException {
    SessionInvalid(String code) {
      super(401, code, "请重新登录");
    }
  }

  /** 按 Cookie 里的令牌找到有效会话；没有、作废、满 12 小时、空闲满 30 分钟、员工不在职都抛 401 */
  @Transactional
  public AdminContext authenticate(String token, String ip) {
    if (token == null || token.isBlank()) throw new SessionInvalid("UNAUTHORIZED");
    String hash = Tokens.sha256(token);
    StaffAuthRepo.Session ses = repo.session(hash);
    LocalDateTime now = now();
    Instant nowI = clock.instant();
    if (ses == null) throw new SessionInvalid("UNAUTHORIZED");
    if (ses.revokedAt() != null) throw new SessionInvalid("SESSION_REVOKED");
    if (!now.isBefore(ses.expiresAt())) throw new SessionInvalid("SESSION_EXPIRED");
    Instant last = activity.get(hash);
    if (last == null) last = ses.lastActiveAt().toInstant(ZoneOffset.UTC);
    if (Duration.between(last, nowI).compareTo(IDLE) >= 0) {
      repo.revoke(hash, now);
      activity.remove(hash);
      throw new SessionInvalid("SESSION_IDLE");
    }
    StaffAuthRepo.Staff s = repo.byId(ses.staffId());
    if (s == null || !"ACTIVE".equals(s.status())) throw new SessionInvalid("SESSION_REVOKED");
    activity.set(hash, nowI);
    if (ses.lastActiveAt().plusMinutes(1).isBefore(now)) repo.touch(hash, now);
    // 权限点每次请求都从库里读（不缓存）：改了角色或角色的权限点，下一次请求就按新的（R-14-08、R-31-03）
    String scope = repo.dataScopeOf(s.id());
    return new AdminContext(s.id(), s.name(), s.email(), s.roleCode(), new java.util.HashSet<>(repo.permsOf(s.id())), ip, hash, false, scope, teamOf(s.id(), scope));
  }

  /**
   * 数据范围是"本团队"时本人当前所在团队的当前成员（R-31-02；V43 员工团队段的当前段）：每次请求和权限点一起读（不缓存，换了团队下一次请求就按新的）。
   * 别的范围、本人没有团队 → 空集（TEAM 退成只看本人）
   */
  java.util.Set<Long> teamOf(long staffId, String scope) {
    if (app.crm.common.web.DataScope.of(scope) != app.crm.common.web.DataScope.TEAM) return java.util.Set.of();
    Long team = teams.currentTeam(staffId);
    return team == null ? java.util.Set.of() : new java.util.HashSet<>(teams.currentMembers(team));
  }

  /**
   * 只看会话还有没有效，不改任何东西（PR #29 第 3 轮 🟡1，给 Web 的 Nginx 在读请求体之前问）：有效回 null，无效回和 {@link #authenticate} 一样的错误码。
   * 和 authenticate 的区别：空闲超时只判不作废、不刷新活跃时间（真正的作废和刷新留给随后的那次请求）。
   */
  public String sessionProblem(String token) {
    if (token == null || token.isBlank()) return "UNAUTHORIZED";
    String hash = Tokens.sha256(token);
    StaffAuthRepo.Session ses = repo.session(hash);
    if (ses == null) return "UNAUTHORIZED";
    if (ses.revokedAt() != null) return "SESSION_REVOKED";
    if (!now().isBefore(ses.expiresAt())) return "SESSION_EXPIRED";
    Instant last = activity.get(hash);
    if (last == null) last = ses.lastActiveAt().toInstant(ZoneOffset.UTC);
    if (Duration.between(last, clock.instant()).compareTo(IDLE) >= 0) return "SESSION_IDLE";
    StaffAuthRepo.Staff s = repo.byId(ses.staffId());
    if (s == null || !"ACTIVE".equals(s.status())) return "SESSION_REVOKED";
    return null;
  }

  /** 这次请求是不是改了角色或角色的权限点之后的第一次（是就把会话的权限版本同步过来，只提示一次；技术方案 8.2"权限已变更"） */
  public boolean takePermChanged(String sessionHash) {
    return sessionHash != null && repo.takePermChanged(sessionHash);
  }

  @Transactional
  public void logout(String token) {
    if (token == null || token.isBlank()) return;
    String hash = Tokens.sha256(token);
    repo.revoke(hash, now());
    activity.remove(hash);
  }

  Optional<StaffAuthRepo.Staff> staff(long id) {
    return Optional.ofNullable(repo.byId(id));
  }
}
