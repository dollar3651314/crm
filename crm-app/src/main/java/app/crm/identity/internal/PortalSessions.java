package app.crm.identity.internal;

import app.crm.common.crypto.DocCrypto;
import app.crm.common.time.ClockConfig;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 门户会话（{@code customer_session}）。令牌 32 字节随机数，Cookie 里放原值、库里只存 SHA-256（和后台会话同一套）。
 *
 * <p><b>有效期</b>：绝对 7 天（{@link #TTL}）+ 12 小时空闲超时（{@link #IDLE}）。每次识别到会话把最后活动时刻推到当前，但绝对到期时间不改；
 * 空闲超过 12 小时就撤销、要求重新登录。以前注释写"滑动过期"、实际只有绝对到期（PR-③ 返工 🟡2）。
 *
 * <p><b>客户被禁用</b>：识别会话时查客户状态，DISABLED 就撤销这个客户的<b>全部</b>会话并当没登录（以前禁用后原 Cookie 仍然 200）。
 */
@Component
public class PortalSessions {
  public static final String COOKIE = "crm_portal";
  static final Duration TTL = Duration.ofDays(7);
  static final Duration IDLE = Duration.ofHours(12);
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final HexFormat HEX = HexFormat.of();

  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final boolean secure;

  public PortalSessions(JdbcTemplate jdbc, Clock clock, @Value("${crm.portal.cookie-secure:true}") boolean secure) {
    this.jdbc = jdbc;
    this.clock = clock;
    this.secure = secure;
  }

  public boolean secure() {
    return secure;
  }

  public String issue(long customerId, String ip) {
    String token = HEX.formatHex(random());
    LocalDateTime now = ClockConfig.utc(clock);
    jdbc.update("INSERT INTO customer_session (token_hash, customer_id, issued_at, last_seen_at, expires_at, ip) VALUES (?,?,?,?,?,?)", hash(token),
        customerId, now, now, now.plus(TTL), ip);
    return token;
  }

  public Optional<Long> customerOf(String token) {
    if (token == null || token.isBlank()) return Optional.empty();
    LocalDateTime now = ClockConfig.utc(clock);
    List<Row> l = jdbc.query("SELECT s.customer_id, s.last_seen_at, c.status FROM customer_session s JOIN customer c ON c.id = s.customer_id"
        + " WHERE s.token_hash = ? AND s.revoked_at IS NULL AND s.expires_at > ?", (rs, i) -> new Row(rs.getLong(1),
        rs.getObject(2, LocalDateTime.class), rs.getString(3)), hash(token), now);
    if (l.isEmpty()) return Optional.empty();
    Row r = l.get(0);
    if ("DISABLED".equals(r.status())) {
      revokeAll(r.customerId());
      return Optional.empty();
    }
    if (r.lastSeenAt().isBefore(now.minus(IDLE))) {
      revoke(token);
      return Optional.empty();
    }
    jdbc.update("UPDATE customer_session SET last_seen_at = ? WHERE token_hash = ?", now, hash(token));
    return Optional.of(r.customerId());
  }

  public void revoke(String token) {
    if (token == null || token.isBlank()) return;
    jdbc.update("UPDATE customer_session SET revoked_at = ? WHERE token_hash = ? AND revoked_at IS NULL", ClockConfig.utc(clock), hash(token));
  }

  public void revokeAll(long customerId) {
    jdbc.update("UPDATE customer_session SET revoked_at = ? WHERE customer_id = ? AND revoked_at IS NULL", ClockConfig.utc(clock), customerId);
  }

  static String hash(String token) {
    return DocCrypto.sha256(token.getBytes(StandardCharsets.UTF_8));
  }

  private static byte[] random() {
    byte[] b = new byte[32];
    RANDOM.nextBytes(b);
    return b;
  }

  record Row(long customerId, LocalDateTime lastSeenAt, String status) {}
}
