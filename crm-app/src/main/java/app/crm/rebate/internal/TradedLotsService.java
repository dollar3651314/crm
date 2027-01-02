package app.crm.rebate.internal;

import app.crm.common.time.ServerTime;
import app.crm.rebate.api.TradedLots;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** {@link TradedLots} 的实现：按服务器日筛本月（1 号到今天）、按账号分批取（{@code idx_deal_copy_day (server_day, login)}） */
@Service
class TradedLotsService implements TradedLots {
  private static final BigDecimal LOT = BigDecimal.valueOf(10_000);
  /** 一次 IN (...) 最多几个账号（名下账号再多分批查） */
  static final int BATCH = 500;

  private final JdbcTemplate jdbc;
  private final Clock clock;

  TradedLotsService(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  @Override
  public Map<Long, String> thisMonth(Collection<Long> logins) {
    LocalDate today = ServerTime.serverDay(clock.instant());
    return between(logins, today.withDayOfMonth(1), today);
  }

  @Override
  public Map<Long, String> between(Collection<Long> logins, LocalDate first, LocalDate today) {
    Map<Long, String> out = new HashMap<>();
    if (logins == null || logins.isEmpty()) return out;
    List<Long> all = logins.stream().distinct().toList();
    for (int i = 0; i < all.size(); i += BATCH) {
      List<Long> part = all.subList(i, Math.min(all.size(), i + BATCH));
      Object[] args = new Object[part.size() + 2];
      for (int k = 0; k < part.size(); k++) args[k] = part.get(k);
      args[part.size()] = java.sql.Date.valueOf(first);
      args[part.size() + 1] = java.sql.Date.valueOf(today);
      jdbc.query("SELECT d.login, SUM(CASE WHEN d.entry = 2 THEN d.volume_closed_raw ELSE d.volume_raw END) AS vol FROM deal_copy d"
          + " WHERE d.login IN (" + String.join(",", part.stream().map(x -> "?").toList()) + ") AND d.server_day BETWEEN ? AND ?"
          + " AND d.action IN (0, 1) AND d.entry IN (1, 2, 3) GROUP BY d.login", rs -> {
            out.put(rs.getLong("login"), new BigDecimal(rs.getLong("vol")).divide(LOT).setScale(2, RoundingMode.HALF_UP).toPlainString());
          }, args);
    }
    return out;
  }
}
