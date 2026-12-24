package app.crm.funds.internal;

import app.crm.common.time.ClockConfig;
import app.crm.funds.api.Wallets;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 钱包表（3.10）。只建、只读；改余额留给第 4 批的五个函数。 */
@Component
public class WalletRepo implements Wallets {
  private final JdbcTemplate jdbc;
  private final Clock clock;

  public WalletRepo(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  @Override
  public void createBoth(long customerId) {
    LocalDateTime now = ClockConfig.utc(clock);
    for (String kind : List.of(MAIN, COMMISSION)) {
      jdbc.update("INSERT INTO wallet (customer_id, kind, balance, frozen, debt, version, created_at, updated_at) VALUES (?,?,0.00,0.00,0.00,0,?,?)"
          + " ON DUPLICATE KEY UPDATE kind = kind", customerId, kind, now, now);
    }
  }

  @Override
  public void ensureBoth(long customerId) {
    if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("ensureBoth 要在事务外调（事务里建钱包会在钱包主键 supremum 上留锁）");
    }
    // 事务外的普通读：只看两个钱包在不在（钱包只建不删），不定任何事务的快照
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM wallet WHERE customer_id = ? AND kind IN (?, ?)", Integer.class, customerId, MAIN, COMMISSION);
    if (n == null || n < 2) createBoth(customerId);
  }

  @Override
  public BigDecimal balance(long customerId, String kind) {
    List<BigDecimal> l = jdbc.query("SELECT balance FROM wallet WHERE customer_id = ? AND kind = ?",
        (rs, n) -> rs.getBigDecimal("balance"), customerId, kind);
    return l.isEmpty() ? new BigDecimal("0.00") : l.get(0);
  }
}
