package app.crm.ib.internal;

import app.crm.common.crypto.DocCrypto;
import app.crm.common.time.ClockConfig;
import app.crm.ib.api.PromoCodes;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 推广码、推广链接落地（说明书 01；AC-01-51、52、54）。码一律大写比较；链接令牌是 32 字节随机数的十六进制，
 * 库里只存 SHA-256（和会话令牌一样：库被看到也不能拿去当 Cookie）。
 */
@Component
public class PromoRepo implements PromoCodes {
  /** 链接记多久（AC-01-52：30 天） */
  public static final Duration REMEMBER = Duration.ofDays(30);
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final HexFormat HEX = HexFormat.of();

  private final JdbcTemplate jdbc;
  private final Clock clock;

  public PromoRepo(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  @Override
  public Optional<Resolved> resolve(String code) {
    if (code == null || code.isBlank()) return Optional.empty();
    List<Resolved> l = jdbc.query("SELECT n.id, n.promo_code, c.sales_id FROM ib_node n JOIN customer c ON c.id = n.customer_id"
        + " WHERE n.promo_code = ? AND n.status = 'ACTIVE'", (rs, i) -> new Resolved(rs.getLong(1), rs.getString(2), rs.getObject(3, Long.class)),
        code.strip().toUpperCase(java.util.Locale.ROOT));
    return l.isEmpty() ? Optional.empty() : Optional.of(l.get(0));
  }

  @Override
  public String remember(String code, String ip) {
    String token = HEX.formatHex(random());
    LocalDateTime now = ClockConfig.utc(clock);
    // 码无效也记：注册时解析会按"没这个码"处理，但"最后一次点击"的顺序不能乱（AC-01-51）
    Long ibId = resolve(code).map(Resolved::ibId).orElse(0L);
    jdbc.update("INSERT INTO promo_link (token_hash, promo_code, ib_id, first_seen, expires_at) VALUES (?,?,?,?,?)",
        DocCrypto.sha256(token.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
        code == null ? "" : code.strip().toUpperCase(java.util.Locale.ROOT), ibId, now, now.plus(REMEMBER));
    return token;
  }

  @Override
  public Optional<Resolved> fromToken(String token) {
    if (token == null || token.isBlank()) return Optional.empty();
    List<String> codes = jdbc.query("SELECT promo_code FROM promo_link WHERE token_hash = ? AND expires_at > ?",
        (rs, i) -> rs.getString(1), DocCrypto.sha256(token.getBytes(java.nio.charset.StandardCharsets.UTF_8)), ClockConfig.utc(clock));
    return codes.isEmpty() ? Optional.empty() : resolve(codes.get(0));
  }

  @Override
  public String codeFor(long ibId) {
    List<String> has = jdbc.query("SELECT promo_code FROM ib_node WHERE id = ?", (rs, i) -> rs.getString(1), ibId);
    // 没有码时这一列是 NULL（不是没有行）：要当"还没有码"再生成，不能把 null 当成已有码返回
    if (!has.isEmpty() && has.get(0) != null) return has.get(0);
    for (int attempt = 0; attempt < 20; attempt++) {
      String code = "IB" + String.format("%04d", Math.abs(RANDOM.nextInt(9999)) + 1);
      try {
        jdbc.update("UPDATE ib_node SET promo_code = ? WHERE id = ? AND promo_code IS NULL", code, ibId);
        return code;
      } catch (DuplicateKeyException e) {
        // 撞了别人的码，换一个
      }
    }
    throw new IllegalStateException("生成推广码失败（连续撞码）");
  }

  private static byte[] random() {
    byte[] b = new byte[32];
    RANDOM.nextBytes(b);
    return b;
  }
}
