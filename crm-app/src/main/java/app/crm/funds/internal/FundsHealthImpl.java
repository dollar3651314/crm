package app.crm.funds.internal;

import app.crm.funds.api.FundTxStatus;
import app.crm.funds.api.FundsHealth;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** {@link FundsHealth} 的实现（第 6 批 B6-7）：只普通读，不加锁、不写。 */
@Component
class FundsHealthImpl implements FundsHealth {
  private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2);
  private final JdbcTemplate jdbc;

  FundsHealthImpl(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /** 出金付款异常的条件（和 WithdrawalFinanceTodoSource 同一口径）、从什么时候起算 */
  static final String PAYOUT_ISSUE = "type='WITHDRAW' AND (status='PAYOUT_UNKNOWN' OR (status='PAYING' AND payout_state='REJECTED_UNCONFIRMED'))";
  static final String PAYOUT_SINCE = "CASE WHEN status='PAYOUT_UNKNOWN' THEN COALESCE(unknown_at_utc, updated_at) ELSE updated_at END";

  @Override
  public PayoutBacklog payoutBacklog() {
    Long n = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE " + PAYOUT_ISSUE, Long.class);
    long count = n == null ? 0 : n;
    if (count == 0) return new PayoutBacklog(0, Optional.empty(), Optional.empty());
    record Oldest(LocalDateTime since, String txNo) {}
    List<Oldest> o = jdbc.query("SELECT " + PAYOUT_SINCE + " AS since, tx_no FROM fund_tx WHERE " + PAYOUT_ISSUE + " ORDER BY since, id LIMIT 1",
        (rs, i) -> new Oldest(rs.getObject(1, LocalDateTime.class), rs.getString(2)));
    if (o.isEmpty()) return new PayoutBacklog(count, Optional.empty(), Optional.empty());
    return new PayoutBacklog(count, Optional.ofNullable(o.get(0).since()), Optional.ofNullable(o.get(0).txNo()));
  }

  private record Key(long customerId, String kind) {}

  @Override
  public WalletCheck checkWallets() {
    return check(null);
  }

  @Override
  public WalletCheck checkCustomer(long customerId) {
    return check(customerId);
  }

  private WalletCheck check(Long customerId) {
    String only = customerId == null ? "" : " AND customer_id = " + customerId;
    Map<Key, BigDecimal> frozen = new HashMap<>();
    for (FrozenRule r : FROZEN) {
      String in = r.statuses().stream().map(FundTxStatus::name).sorted().map(x -> "'" + x + "'").collect(Collectors.joining(","));
      String sql = "SELECT customer_id, COALESCE(SUM(amount), 0) FROM fund_tx WHERE type = ? AND status IN (" + in + ")"
          + (r.leg() == null ? "" : " AND leg = " + r.leg()) + " AND customer_id IS NOT NULL" + only + " GROUP BY customer_id";
      jdbc.query(sql, rs -> {
        frozen.merge(new Key(rs.getLong(1), r.walletKind()), rs.getBigDecimal(2), BigDecimal::add);
      }, r.type().name());
    }
    List<WalletMismatch> out = new ArrayList<>();
    int[] wallets = {0};
    int[] mismatches = {0};
    jdbc.query("SELECT w.id, w.customer_id, w.kind, w.balance, w.frozen, w.debt,"
        + " (SELECT COALESCE(SUM(l.delta), 0) FROM wallet_ledger l WHERE l.wallet_id = w.id),"
        + " (SELECT l.after_debt FROM wallet_ledger l WHERE l.wallet_id = w.id ORDER BY l.id DESC LIMIT 1)"
        + " FROM wallet w" + (customerId == null ? "" : " WHERE w.customer_id = " + customerId) + " ORDER BY w.id", rs -> {
          wallets[0]++;
          long id = rs.getLong(1);
          long customer = rs.getLong(2);
          String kind = rs.getString(3);
          BigDecimal lastDebt = rs.getBigDecimal(8);
          BigDecimal[][] items = {
              {rs.getBigDecimal(4), rs.getBigDecimal(7)},
              {rs.getBigDecimal(6), lastDebt == null ? ZERO : lastDebt},
              {rs.getBigDecimal(5), frozen.getOrDefault(new Key(customer, kind), ZERO)}};
          String[] names = {"BALANCE", "DEBT", "FROZEN"};
          for (int i = 0; i < 3; i++) {
            if (items[i][0].compareTo(items[i][1]) != 0) {
              mismatches[0]++;
              if (out.size() < MISMATCH_MAX) out.add(new WalletMismatch(id, customer, kind, names[i], items[i][0], items[i][1]));
            }
          }
        });
    return new WalletCheck(wallets[0], mismatches[0], List.copyOf(out));
  }
}
