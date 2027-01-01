package app.crm.identity.internal;

import app.crm.common.crypto.DocCrypto;
import app.crm.common.error.BizException;
import app.crm.notify.api.LimiterDownAlert;
import app.crm.common.ratelimit.FixedWindowLimiter;
import app.crm.common.time.ClockConfig;
import app.crm.common.web.ClientIp;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 邮箱验证码（R-01-06、11.7）：6 位数字，5 分钟有效，60 秒 1 次，错 5 次作废；库里只存 SHA-256（AC-01-60）。
 *
 * <p><b>限次（PR-③ 返工 🔴1、🔴2，Amos 2026-12-11 裁决第 1 条）</b>：发码、注册提交、找回密码三处的回应都计入按 IP 的限次——
 * IPv4 /32、IPv6 /64（{@link ClientIp#rateKey}）和汇总层 IPv4 /24、IPv6 /48（{@link ClientIp#wideKey}），键名和后台发员工验证码共用
 * （{@code vc:ip:<rateKey>:m} / {@code :h}），同一地址在两处一起算。<b>先计数、后判断邮箱是否存在</b>：已注册 / 没注册计数一样，
 * 靠限次拦住"反复试邮箱是否已注册"，而不是把提示改掉（提示保留原型口径）。
 *
 * <p><b>猜码</b>：错一次要把 tries 落下去（{@link CodeAttempts} 独立事务，REQUIRES_NEW），否则外层注册事务回滚会把计数一起回滚，
 * 验证码就可无限猜（审查实测连错 8 次 tries 仍为 0）。第 5 次作废；作废后即使第 6 次输对也不行。
 */
@Component
public class EmailCodes {
  public static final String REGISTER = "REGISTER";
  public static final String RESET = "RESET";
  /** 出金验证码（V9 customer_email_code 已有这个用途） */
  public static final String WITHDRAW = "WITHDRAW";
  /** 不登录的那一组：注册和找回密码共用 10 封（S-Q55、AC-01-65） */
  static final String GROUP_ANON = "anon";
  static final int PER_HOUR = 10;
  /** 发码：同一地址每分钟 10 封、每小时 100 封（和后台同一个键） */
  static final int IP_PER_MINUTE = 10;
  static final int IP_PER_HOUR = 100;
  /** 汇总层（/24、/48）：一个人手里的地址再多，也不能把发码量放大 */
  static final int WIDE_PER_MINUTE = 30;
  static final int WIDE_PER_HOUR = 300;
  /** 校验：同一地址每分钟最多猜 20 次（注册 / 找回共用） */
  static final int VERIFY_PER_MINUTE = 20;
  static final int VERIFY_WIDE_PER_MINUTE = 60;
  static final int EXPIRE_MINUTES = 5;
  static final int MAX_TRIES = 5;
  /** 验证码输入最长 64 个字符（方案 5.1 输入上限） */
  static final int MAX_CODE_INPUT = 64;
  private static final SecureRandom RANDOM = new SecureRandom();

  private final JdbcTemplate jdbc;
  private final FixedWindowLimiter limiter;
  private final CodeAttempts attempts;
  private final Clock clock;
  private final LimiterDownAlert downAlert;

  public EmailCodes(JdbcTemplate jdbc, FixedWindowLimiter limiter, CodeAttempts attempts, Clock clock, LimiterDownAlert downAlert) {
    this.downAlert = downAlert;
    this.jdbc = jdbc;
    this.limiter = limiter;
    this.attempts = attempts;
    this.clock = clock;
  }

  /** 发一封；返回验证码（只用来发信，别的地方不返回、不记日志） */
  public String issue(String emailLc, String purpose, String ip) {
    String code = String.format("%06d", RANDOM.nextInt(1_000_000));
    LocalDateTime now = ClockConfig.utc(clock);
    checkLimits(emailLc, ip, now);
    jdbc.update("INSERT INTO customer_email_code (email_lc, purpose, code_hash, sent_at, expires_at, ip) VALUES (?,?,?,?,?,?)", emailLc, purpose,
        DocCrypto.sha256(code.getBytes(StandardCharsets.UTF_8)), now, now.plusMinutes(EXPIRE_MINUTES), ip);
    return code;
  }

  /**
   * 注册发码、注册提交、找回密码三处共用的"防探测"限次（Amos 裁决 1）：按 IP 计分钟 / 小时两个键和汇总层两个键。
   * 60 秒间隔在 {@link #issue} 里（发码路径统一走那里）。已注册、没注册都走这里，计数和回应一致。
   */
  public void guardProbe(String emailLc, String ip, String action) {
    try {
      hit("vc:probe:" + action + ":m:" + ClientIp.rateKey(ip), WIDE_PER_MINUTE, Duration.ofMinutes(1));
      hit("vc:probe:" + action + ":h:" + ClientIp.rateKey(ip), WIDE_PER_HOUR, Duration.ofHours(1));
      hit("vc:probe:" + action + ":wm:" + ClientIp.wideKey(ip), WIDE_PER_MINUTE, Duration.ofMinutes(1));
      hit("vc:probe:" + action + ":wh:" + ClientIp.wideKey(ip), WIDE_PER_HOUR, Duration.ofHours(1));
    } catch (FixedWindowLimiter.Unavailable e) {
      throw limiterDown();
    }
  }

  /** 限流：先按 IP（分钟、小时、汇总层），再按邮箱（60 秒、每小时）。Redis 不可用 → 503，不放行（AC-01-64）。 */
  void checkLimits(String emailLc, String ip, LocalDateTime now) {
    try {
      hit("vc:ip:" + ClientIp.rateKey(ip) + ":m", IP_PER_MINUTE, Duration.ofMinutes(1));
      hit("vc:ip:" + ClientIp.rateKey(ip) + ":h", IP_PER_HOUR, Duration.ofHours(1));
      hit("vc:ipw:" + ClientIp.wideKey(ip) + ":m", WIDE_PER_MINUTE, Duration.ofMinutes(1));
      hit("vc:ipw:" + ClientIp.wideKey(ip) + ":h", WIDE_PER_HOUR, Duration.ofHours(1));
      if (!limiter.once("vc:gap:" + emailLc, Duration.ofSeconds(60))) throw tooFrequent(60);
      FixedWindowLimiter.Result mail = limiter.hit("vc:" + GROUP_ANON + ":" + emailLc, PER_HOUR, Duration.ofHours(1));
      if (!mail.allowed()) throw tooFrequent(mail.retryAfterSeconds());
    } catch (FixedWindowLimiter.Unavailable e) {
      throw limiterDown();
    }
  }

  /** 限流服务不可用：发告警（同一路径 10 分钟一封，另开事务），回 503 不放行（AC-01-64） */
  private BizException limiterDown() {
    downAlert.fire(PORTAL_CODE_ZH, PORTAL_CODE_EN);
    return new BizException(503, "LIMITER_UNAVAILABLE", "系统繁忙，请稍后再试");
  }

  static final String PORTAL_CODE_ZH = "门户验证码（发码、核码、注册 / 找回密码限次）";
  static final String PORTAL_CODE_EN = "portal verification codes (send, check, sign-up / reset limits)";

  private void hit(String key, long limit, Duration window) {
    FixedWindowLimiter.Result r = limiter.hit(key, limit, window);
    if (!r.allowed()) throw tooFrequent(r.retryAfterSeconds());
  }

  private static BizException tooFrequent(long seconds) {
    long minutes = Math.max(1, (seconds + 59) / 60);
    return new BizException(429, "TOO_FREQUENT", "操作太频繁，请 " + minutes + " 分钟后再试", Map.of("retryAfter", seconds));
  }

  /**
   * 校验：取这个邮箱这种用途最近一条没用掉的码；没有 → 400 USED_UP；过期 → 400 EXPIRED（AC-01-57）；错 5 次 → 作废 USED_UP（AC-01-56）；
   * 对不上 → 次数 +1（独立事务，外层回滚也不丢），第 5 次时作废并提示"已失效"。
   * <p>用掉这一条改成条件更新 {@code WHERE used_at IS NULL AND tries < 5}：两个人同时输对，只有一个人能改成。
   */
  public void verify(String emailLc, String purpose, String code, String ip) {
    consume(check(emailLc, purpose, code, ip));
  }

  /**
   * 只核对、不用掉（crm-regression-fix-a#1 X11 / X34：出金先核码、再查金额和限制，被业务规则拒时码还能再用）：
   * 规则和 {@link #verify} 相同（错一次照样记一次、第 5 次作废），对上了返回这条码的编号，交给 {@link #consume} 在建单的事务里用掉。
   */
  public long check(String emailLc, String purpose, String code, String ip) {
    verifyIpLimit(ip);
    // 输入上限（方案 5.1）：超过 64 个字符的码不可能对，不查库、不算一次尝试
    if (code != null && code.length() > MAX_CODE_INPUT) throw invalid(WRONG);
    List<Row> rows = jdbc.query("SELECT id, code_hash, expires_at, tries, used_at FROM customer_email_code WHERE email_lc = ? AND purpose = ?"
        + " ORDER BY id DESC LIMIT 1", (rs, i) -> new Row(rs.getLong(1), rs.getString(2), rs.getObject(3, LocalDateTime.class), rs.getInt(4),
        rs.getObject(5, LocalDateTime.class)), emailLc, purpose);
    if (rows.isEmpty() || rows.get(0).usedAt() != null) throw invalid(USED_UP);
    Row r = rows.get(0);
    LocalDateTime now = ClockConfig.utc(clock);
    if (!r.expiresAt().isAfter(now)) throw invalid(EXPIRED);
    if (r.tries() >= MAX_TRIES) throw invalid(USED_UP);
    byte[] given = DocCrypto.sha256((code == null ? "" : code.strip()).getBytes(StandardCharsets.UTF_8)).getBytes(StandardCharsets.US_ASCII);
    byte[] stored = r.codeHash().getBytes(StandardCharsets.US_ASCII);
    if (!MessageDigest.isEqual(given, stored)) {
      int tries = attempts.fail(r.id(), MAX_TRIES, now);
      throw invalid(tries >= MAX_TRIES ? USED_UP : WRONG);
    }
    return r.id();
  }

  /** 用掉 {@link #check} 核对过的那条码（条件更新：两个请求同时用同一个码，只有一个改得成，另一个 400 USED_UP）；放在调用方事务里，事务回滚码就没用掉 */
  public void consume(long codeId) {
    int changed = jdbc.update("UPDATE customer_email_code SET used_at = ? WHERE id = ? AND used_at IS NULL AND tries < ?", ClockConfig.utc(clock), codeId,
        MAX_TRIES);
    if (changed != 1) throw invalid(USED_UP);
  }

  /** 同一地址每分钟最多猜 20 次（汇总层 60 次）；Redis 挂了按"不发码不放行"同一口径拒（11.7） */
  private void verifyIpLimit(String ip) {
    try {
      hit("vc:verify:" + ClientIp.rateKey(ip) + ":m", VERIFY_PER_MINUTE, Duration.ofMinutes(1));
      hit("vc:verifyw:" + ClientIp.wideKey(ip) + ":m", VERIFY_WIDE_PER_MINUTE, Duration.ofMinutes(1));
    } catch (FixedWindowLimiter.Unavailable e) {
      throw limiterDown();
    }
  }

  /** 作废这个邮箱这种用途还没用掉的码（注册成功后） */
  public void consumeAll(String emailLc, String purpose) {
    jdbc.update("UPDATE customer_email_code SET used_at = ? WHERE email_lc = ? AND purpose = ? AND used_at IS NULL", ClockConfig.utc(clock), emailLc, purpose);
  }

  /**
   * 这个邮箱这种用途最近一条码是不是刚被<b>用掉</b>（{@code used_at} 在 {@code within} 之内）。错满 5 次作废的码 {@code used_at} 是空的，不算；
   * 注册成功后 {@link #consumeAll} 也会写 {@code used_at}，那时邮箱已经注册了，调用方先看邮箱、用不到这里。
   * AC-01-58 用：两个请求同时拿同一个码注册，后到的验码失败时先到的可能还在建客户。
   */
  public boolean consumedRecently(String emailLc, String purpose, Duration within) {
    LocalDateTime since = ClockConfig.utc(clock).minus(within);
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM (SELECT used_at FROM customer_email_code WHERE email_lc = ? AND purpose = ? ORDER BY id DESC LIMIT 1) t"
        + " WHERE t.used_at IS NOT NULL AND t.used_at >= ?", Integer.class, emailLc, purpose, since);
    return n != null && n > 0;
  }

  /** CODE_INVALID 的原因（G4，B1）：码不对 / 过期 / 已失效（用掉、错满 5 次、没发过） */
  public static final String WRONG = "WRONG";
  public static final String EXPIRED = "EXPIRED";
  public static final String USED_UP = "USED_UP";

  /** 400 CODE_INVALID，正文带 {@code reason}（前端按它选文案：重填 / 重发） */
  public static BizException invalid(String reason) {
    String message = switch (reason) {
      case WRONG -> "验证码不对";
      case EXPIRED -> "验证码已过期，请重新发送";
      default -> "验证码已失效，请重新发送";
    };
    return new BizException(400, "CODE_INVALID", message, Map.of("reason", reason));
  }

  record Row(long id, String codeHash, LocalDateTime expiresAt, int tries, LocalDateTime usedAt) {}
}
