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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@link FundsHealth} 的实现（第 6 批 B6-7）：只普通读，不加锁、不写。
 *
 * <p><b>同一个快照</b>（#113 第三轮 B283）：钱包核对先按规则读冻着钱的单子、再读钱包，两段之间有出金冻结 / 解冻提交的话，
 * 两段看到的不是同一时刻，会报假的"钱包对不上"（高级提醒发安全类收件人，还占掉当天的名额、盖住同一天真的对不上）。
 * 所以 {@link #check} 整个包在一个只读、可重复读的事务里：MySQL 在第一次一致性读时定快照，后面几句都看同一个快照。
 * 全是普通读，没有加锁读，不进锁顺序。
 */
@Component
class FundsHealthImpl implements FundsHealth {
  private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2);
  private final JdbcTemplate jdbc;
  private final TransactionTemplate snapshot;
  /** 测试用：读完冻着钱的单子、读钱包之前调一下（FundsHealthSnapshotDbTest 在这里让别的连接提交一笔冻结）；生产什么都不做 */
  volatile Runnable betweenReads = () -> {};

  FundsHealthImpl(JdbcTemplate jdbc, PlatformTransactionManager txm) {
    this.jdbc = jdbc;
    this.snapshot = new TransactionTemplate(txm);
    snapshot.setReadOnly(true);
    snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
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
    return snapshot.execute(st -> read(customerId));
  }

  private WalletCheck read(Long customerId) {
    String only = customerId == null ? "" : " AND customer_id = " + customerId;
    Map<Key, BigDecimal> frozen = new HashMap<>();
    for (FrozenRule r : FROZEN) {
      String in = r.statuses().stream().map(FundTxStatus::name).sorted().map(x -> "'" + x + "'").collect(Collectors.joining(","));
      String sql = "SELECT customer_id, COALESCE(SUM(amount), 0) FROM fund_tx WHERE type = ? AND status IN (" + in + ")"
          + (r.leg() == null ? "" : " AND leg = " + r.leg()) + (r.andSql() == null ? "" : " AND (" + r.andSql() + ")")
          + " AND customer_id IS NOT NULL" + only + " GROUP BY customer_id";
      jdbc.query(sql, rs -> {
        frozen.merge(new Key(rs.getLong(1), r.walletKind()), rs.getBigDecimal(2), BigDecimal::add);
      }, r.type().name());
    }
    betweenReads.run();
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
