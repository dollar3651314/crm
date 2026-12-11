package app.crm.identity.internal;

import app.crm.common.crypto.DocCrypto;
import app.crm.common.ratelimit.FixedWindowLimiter;
import app.crm.common.time.ClockConfig;
import app.crm.common.error.BizException;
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
 * 限流分两组：不登录的（注册、找回密码）和登录后的（出金、改邮箱）各 10 封 / 整点小时；按 IP 每分钟 10 封、每小时 100 封。
 * Redis 挂了：发码不放行（放行会被刷邮件，11.7），登录不受影响。
 */
@Component
public class EmailCodes {
  public static final String REGISTER = "REGISTER";
  public static final String RESET = "RESET";
  /** 不登录的那一组：注册和找回密码共用 10 封（S-Q55、AC-01-65） */
  static final String GROUP_ANON = "anon";
  static final int PER_HOUR = 10;
  static final int IP_PER_MINUTE = 10;
  static final int IP_PER_HOUR = 100;
  static final int EXPIRE_MINUTES = 5;
  static final int MAX_TRIES = 5;
  private static final SecureRandom RANDOM = new SecureRandom();

  private final JdbcTemplate jdbc;
  private final FixedWindowLimiter limiter;
  private final Clock clock;

  public EmailCodes(JdbcTemplate jdbc, FixedWindowLimiter limiter, Clock clock) {
    this.jdbc = jdbc;
    this.limiter = limiter;
    this.clock = clock;
  }

  /** 发一封；返回验证码（只用来发信，别的地方不返回、不记日志） */
  public String issue(String emailLc, String purpose, String ip) {
    String code = String.format("%06d", RANDOM.nextInt(1_000_000));
    LocalDateTime now = ClockConfig.utc(clock);
    checkLimits(emailLc, ip, now);
    jdbc.update("INSERT INTO customer_email_code (email_lc, purpose, code_hash, sent_at, expires_at, ip) VALUES (?,?,?,?,?,?)", emailLc, purpose,
        DocCrypto.sha256(code.getBytes(java.nio.charset.StandardCharsets.UTF_8)), now, now.plusMinutes(EXPIRE_MINUTES), ip);
    return code;
  }

  /** 限流：先按 IP（分钟、小时），再按邮箱（60 秒、每小时）。Redis 不可用 → 503，不放行（AC-01-64）。 */
  void checkLimits(String emailLc, String ip, LocalDateTime now) {
    try {
      FixedWindowLimiter.Result minute = limiter.hit("vc:ip:min:" + ipKey(ip), IP_PER_MINUTE, Duration.ofMinutes(1));
      if (!minute.allowed()) throw tooFrequent(minute.retryAfterSeconds());
      FixedWindowLimiter.Result hour = limiter.hit("vc:ip:hour:" + ipKey(ip), IP_PER_HOUR, Duration.ofHours(1));
      if (!hour.allowed()) throw tooFrequent(hour.retryAfterSeconds());
      if (!limiter.once("vc:gap:" + emailLc, Duration.ofSeconds(60))) throw tooFrequent(60);
      FixedWindowLimiter.Result mail = limiter.hit("vc:" + GROUP_ANON + ":" + emailLc, PER_HOUR, Duration.ofHours(1));
      if (!mail.allowed()) throw tooFrequent(mail.retryAfterSeconds());
    } catch (FixedWindowLimiter.Unavailable e) {
      throw new BizException(503, "LIMITER_UNAVAILABLE", "系统繁忙，请稍后再试");
    }
  }

  /** IPv6 按 /64 计数（11.7：换地址绕不过去） */
  static String ipKey(String ip) {
    if (ip == null) return "unknown";
    if (ip.contains(":") && ip.split(":").length > 1) {
      String[] parts = ip.split(":");
      StringBuilder b = new StringBuilder();
      int taken = 0;
      for (String p : parts) {
        if (taken >= 4) break;
        if (b.length() > 0) b.append(':');
        b.append(p);
        taken++;
      }
      return b.toString();
    }
    return ip;
  }

  private static BizException tooFrequent(long seconds) {
    long minutes = Math.max(1, (seconds + 59) / 60);
    return new BizException(429, "TOO_FREQUENT", "操作太频繁，请 " + minutes + " 分钟后再试", Map.of("retryAfter", seconds));
  }

  /**
   * 校验：取这个邮箱这种用途最近一条没用掉的码；没有 → 400；过期 → 400（AC-01-57）；错 5 次 → 作废（AC-01-56）；
   * 对不上 → 次数 +1，第 5 次时作废并提示"已失效"。
   */
  public void verify(String emailLc, String purpose, String code) {
    List<Row> rows = jdbc.query("SELECT id, code_hash, expires_at, tries, used_at FROM customer_email_code WHERE email_lc = ? AND purpose = ?"
        + " ORDER BY id DESC LIMIT 1", (rs, i) -> new Row(rs.getLong(1), rs.getString(2), rs.getObject(3, LocalDateTime.class), rs.getInt(4),
        rs.getObject(5, LocalDateTime.class)), emailLc, purpose);
    if (rows.isEmpty() || rows.get(0).usedAt() != null) throw invalid("验证码已失效，请重新发送");
    Row r = rows.get(0);
    LocalDateTime now = ClockConfig.utc(clock);
    if (!r.expiresAt().isAfter(now)) throw invalid("验证码已过期");
    if (r.tries() >= MAX_TRIES) throw invalid("验证码已失效，请重新发送");
    String hash = DocCrypto.sha256((code == null ? "" : code.strip()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    if (!hash.equals(r.codeHash())) {
      int tries = r.tries() + 1;
      jdbc.update("UPDATE customer_email_code SET tries = ?, used_at = CASE WHEN ? >= ? THEN ? ELSE used_at END WHERE id = ?", tries, tries, MAX_TRIES, now, r.id());
      throw invalid(tries >= MAX_TRIES ? "验证码已失效，请重新发送" : "验证码不对");
    }
    jdbc.update("UPDATE customer_email_code SET used_at = ? WHERE id = ?", now, r.id());
  }

  /** 作废这个邮箱这种用途还没用掉的码（注册成功后） */
  public void consumeAll(String emailLc, String purpose) {
    jdbc.update("UPDATE customer_email_code SET used_at = ? WHERE email_lc = ? AND purpose = ? AND used_at IS NULL", ClockConfig.utc(clock), emailLc, purpose);
  }

  private static BizException invalid(String message) {
    return new BizException(400, "CODE_INVALID", message);
  }

  record Row(long id, String codeHash, LocalDateTime expiresAt, int tries, LocalDateTime usedAt) {}
}
