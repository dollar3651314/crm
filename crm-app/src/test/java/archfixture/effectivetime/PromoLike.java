package archfixture.effectivetime;

import java.time.Clock;
import java.time.LocalDateTime;

/** B152 正例：不写段的类（像 PromoRepo 算推广链接 30 天过期）可以用时钟 */
public class PromoLike {
  static final String SQL = "INSERT INTO promo_link (token, expires_at) VALUES (?, ?)";
  private final Clock clock;

  public PromoLike(Clock clock) {
    this.clock = clock;
  }

  public String remember(String token) {
    return SQL + token + LocalDateTime.now(clock).plusDays(30);
  }
}
