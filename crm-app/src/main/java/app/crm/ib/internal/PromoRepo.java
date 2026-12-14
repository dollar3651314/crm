package app.crm.ib.internal;

import app.crm.common.crypto.DocCrypto;
import app.crm.common.time.ClockConfig;
import app.crm.ib.api.PromoCodes;
import java.security.SecureRandom;
import java.time.Clock;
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
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final HexFormat HEX = HexFormat.of();

  private final JdbcTemplate jdbc;
  private final Clock clock;

  public PromoRepo(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  /** 码不存在、节点停用、<b>IB 的客户账号被禁用</b>（AC-01-04，B1）都当无效 */
  @Override
  public Optional<Resolved> resolve(String code) {
    Optional<String> c = PromoCodes.normalize(code);
    if (c.isEmpty()) return Optional.empty();
    List<Resolved> l = jdbc.query("SELECT n.customer_id, n.promo_code, c.sales_id, c.name, c.email FROM ib_node n JOIN customer c ON c.id = n.customer_id"
        + " WHERE n.promo_code = ? AND n.status = 'ACTIVE' AND c.status <> 'DISABLED'", (rs, i) -> new Resolved(rs.getLong(1), rs.getString(2),
        rs.getObject(3, Long.class), rs.getString(4), rs.getString(5)), c.get());
    return l.isEmpty() ? Optional.empty() : Optional.of(l.get(0));
  }

  @Override
  public Optional<String> remember(String code, String ip) {
    // 码无效不落库（第 2 轮 🟡7）：格式不对、不存在、IB 停用都返回空，调用方不改 Cookie
    Optional<Resolved> r = resolve(code);
    if (r.isEmpty()) return Optional.empty();
    String token = HEX.formatHex(random());
    LocalDateTime now = ClockConfig.utc(clock);
    jdbc.update("INSERT INTO promo_link (token_hash, promo_code, ib_id, first_seen, expires_at) VALUES (?,?,?,?,?)",
        DocCrypto.sha256(token.getBytes(java.nio.charset.StandardCharsets.UTF_8)), r.get().code(), r.get().customerId(), now,
        now.plus(PromoCodes.REMEMBER));
    return Optional.of(token);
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
      // IB + 8 位十六进制（32 位随机数）：4 位数字只有 9999 个，能枚举（PR-③ 返工 🟡8）
      String code = "IB" + String.format("%08X", RANDOM.nextInt());
      try {
        int n = jdbc.update("UPDATE ib_node SET promo_code = ? WHERE id = ? AND promo_code IS NULL", code, ibId);
        // 并发：另一个请求先写上了，返回数据库里那一行（不是这里没入库的码，PR-③ 返工 🟢）
        if (n == 0) {
          List<String> cur = jdbc.query("SELECT promo_code FROM ib_node WHERE id = ?", (rs, i) -> rs.getString(1), ibId);
          if (!cur.isEmpty() && cur.get(0) != null) return cur.get(0);
        }
        if (n == 1) return code;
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
