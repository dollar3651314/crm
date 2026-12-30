package app.crm.funds.internal;

import app.crm.common.money.Amounts;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.customer.api.Customers;
import app.crm.funds.api.WalletOps;
import app.crm.funds.withdraw.WithdrawalSuspendRepo;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 契约 A 的实现（技术方案 5.3）：六个函数都加入调用方事务，不自己开事务、不自己捕获回滚。
 * <p>业务拒绝（{@link BizException}）只是一个普通运行时异常，没有经过事务代理，所以不会把调用方事务标成只能回滚；
 * 被拒前没有写任何行，调用方接住后照样能提交。
 */
@Service
public class WalletOpsImpl implements WalletOps {
  private final JdbcTemplate jdbc;
  private final Customers customers;
  private final Clock clock;
  private final WithdrawalSuspendRepo suspendRepo;

  public WalletOpsImpl(JdbcTemplate jdbc, Customers customers, Clock clock, WithdrawalSuspendRepo suspendRepo) {
    this.jdbc = jdbc;
    this.customers = customers;
    this.clock = clock;
    this.suspendRepo = suspendRepo;
  }

  private record Row(long id, BigDecimal balance, BigDecimal frozen, BigDecimal debt) {}

  private void requireTx() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalTransactionStateException("WalletOps 必须在调用方事务里调用");
    }
  }

  private static void amount(BigDecimal x) {
    if (x == null || x.signum() <= 0 || x.scale() > 2) throw new BizException(400, AMOUNT_INVALID, "金额必须大于 0、最多两位小数");
    Amounts.requireNotTooLarge(x);
  }

  private Row lock(long customerId, String kind) {
    if (!"MAIN".equals(kind) && !"COMMISSION".equals(kind)) throw new BizException(404, WALLET_NOT_FOUND, "钱包不存在");
    List<Row> rows = jdbc.query("SELECT w.id, w.balance, w.frozen, w.debt FROM wallet w WHERE w.customer_id=? AND w.kind=? FOR UPDATE OF w",
        (rs, i) -> new Row(rs.getLong(1), rs.getBigDecimal(2), rs.getBigDecimal(3), rs.getBigDecimal(4)), customerId, kind);
    if (rows.isEmpty()) throw new BizException(404, WALLET_NOT_FOUND, "钱包不存在");
    return rows.get(0);
  }

  private void ledger(Row w, Long fundTxId, String kind, BigDecimal beforeBal, BigDecimal afterBal, BigDecimal beforeFrozen,
      BigDecimal afterFrozen, BigDecimal beforeDebt, BigDecimal afterDebt) {
    jdbc.update("INSERT INTO wallet_ledger (wallet_id, fund_tx_id, kind, before_balance, delta, after_balance, before_frozen, after_frozen,"
        + " before_debt, after_debt, at_utc) VALUES (?,?,?,?,?,?,?,?,?,?,?)", w.id(), fundTxId, kind, beforeBal,
        afterBal.subtract(beforeBal), afterBal, beforeFrozen, afterFrozen, beforeDebt, afterDebt, ClockConfig.utc(clock));
  }

  private void update(Row w, BigDecimal balance, BigDecimal frozen, BigDecimal debt) {
    jdbc.update("UPDATE wallet SET balance=?, frozen=?, debt=?, version=version+1, updated_at=? WHERE id=?",
        balance, frozen, debt, ClockConfig.utc(clock), w.id());
  }

  /** Q-D2 / Q-D3：欠款从 > 0 变成 0 的同一事务里，只锁 payout_suspend 撤 DEBT，不锁出金单。 */
  private void clearDebt(long customerId, BigDecimal before, BigDecimal after) {
    if (before.signum() > 0 && after.signum() == 0) {
      suspendRepo.removeByCustomerReason(customerId, "DEBT", ClockConfig.utc(clock));
    }
  }

  private void repayNotice(long customerId, BigDecimal repaid) {
    if (repaid.signum() <= 0) return;
    // 已禁用的客户不发站内信（TZ-7），由 Customers.addNotice 统一判断；这里不再直接写表
    customers.addNotice(customerId, "DEBT_REPAID", "已归还欠款", "Debt repaid", "已用入账归还欠款 " + repaid.toPlainString(),
        "Repaid " + repaid.toPlainString() + " from your deposit.");
  }

  @Override
  public State credit(long customerId, String kind, BigDecimal amount, Long fundTxId) {
    requireTx();
    amount(amount);
    Row w = lock(customerId, kind);
    BigDecimal repaid = w.debt().min(amount);
    BigDecimal balance = w.balance().add(amount).subtract(repaid);
    BigDecimal debt = w.debt().subtract(repaid);
    if (repaid.signum() > 0) {
      ledger(w, fundTxId, "REPAY", w.balance(), w.balance(), w.frozen(), w.frozen(), w.debt(), debt);
    }
    BigDecimal rest = amount.subtract(repaid);
    if (rest.signum() > 0) {
      ledger(w, fundTxId, "CREDIT", w.balance(), balance, w.frozen(), w.frozen(), debt, debt);
    }
    update(w, balance, w.frozen(), debt);
    clearDebt(customerId, w.debt(), debt);
    repayNotice(customerId, repaid);
    return new State(balance, w.frozen(), debt, repaid, BigDecimal.ZERO);
  }

  @Override
  public State freeze(long customerId, String kind, BigDecimal amount, Long fundTxId) {
    requireTx();
    amount(amount);
    Row w = lock(customerId, kind);
    if (w.balance().subtract(w.frozen()).compareTo(amount) < 0) throw new BizException(400, AVAILABLE_INSUFFICIENT, "可用余额不足");
    BigDecimal frozen = w.frozen().add(amount);
    ledger(w, fundTxId, "FREEZE", w.balance(), w.balance(), w.frozen(), frozen, w.debt(), w.debt());
    update(w, w.balance(), frozen, w.debt());
    return new State(w.balance(), frozen, w.debt(), BigDecimal.ZERO, BigDecimal.ZERO);
  }

  @Override
  public State unfreeze(long customerId, String kind, BigDecimal amount, Long fundTxId) {
    requireTx();
    amount(amount);
    Row w = lock(customerId, kind);
    if (w.frozen().compareTo(amount) < 0) throw new BizException(409, FROZEN_INSUFFICIENT, "冻结金额不足");
    BigDecimal frozen = w.frozen().subtract(amount);
    BigDecimal repaid = w.debt().min(amount);
    BigDecimal balance = w.balance().subtract(repaid);
    BigDecimal debt = w.debt().subtract(repaid);
    // UNFREEZE 先把冻结放回可用；有欠款时 REPAY 再把放回的钱拿去还（两步流水，钱最终不会留在可用）
    ledger(w, fundTxId, "UNFREEZE", w.balance(), w.balance(), w.frozen(), frozen, w.debt(), w.debt());
    if (repaid.signum() > 0) {
      ledger(w, fundTxId, "REPAY", w.balance(), balance, frozen, frozen, w.debt(), debt);
    }
    update(w, balance, frozen, debt);
    clearDebt(customerId, w.debt(), debt);
    repayNotice(customerId, repaid);
    return new State(balance, frozen, debt, repaid, BigDecimal.ZERO);
  }

  @Override
  public State settleFrozen(long customerId, String kind, BigDecimal amount, Long fundTxId) {
    requireTx();
    amount(amount);
    Row w = lock(customerId, kind);
    if (w.frozen().compareTo(amount) < 0) throw new BizException(409, FROZEN_INSUFFICIENT, "冻结金额不足");
    BigDecimal frozen = w.frozen().subtract(amount);
    BigDecimal balance = w.balance().subtract(amount);
    ledger(w, fundTxId, "SETTLE", w.balance(), balance, w.frozen(), frozen, w.debt(), w.debt());
    update(w, balance, frozen, w.debt());
    return new State(balance, frozen, w.debt(), BigDecimal.ZERO, BigDecimal.ZERO);
  }

  @Override
  public State claw(long customerId, String kind, BigDecimal amount, Long fundTxId) {
    requireTx();
    amount(amount);
    Row w = lock(customerId, kind);
    BigDecimal take = w.balance().subtract(w.frozen()).min(amount);
    BigDecimal balance = w.balance().subtract(take);
    BigDecimal debt = w.debt().add(amount).subtract(take);
    ledger(w, fundTxId, "CLAWBACK", w.balance(), balance, w.frozen(), w.frozen(), w.debt(), debt);
    update(w, balance, w.frozen(), debt);
    return new State(balance, w.frozen(), debt, BigDecimal.ZERO, amount.subtract(take));
  }

  @Override
  public State debit(long customerId, String kind, BigDecimal amount, Long fundTxId) {
    requireTx();
    amount(amount);
    Row w = lock(customerId, kind);
    if (w.balance().subtract(w.frozen()).compareTo(amount) < 0) throw new BizException(400, AVAILABLE_INSUFFICIENT, "可用余额不足");
    BigDecimal balance = w.balance().subtract(amount);
    ledger(w, fundTxId, "DEBIT", w.balance(), balance, w.frozen(), w.frozen(), w.debt(), w.debt());
    update(w, balance, w.frozen(), w.debt());
    return new State(balance, w.frozen(), w.debt(), BigDecimal.ZERO, BigDecimal.ZERO);
  }

  @Override
  public State read(long customerId, String kind) {
    if (!"MAIN".equals(kind) && !"COMMISSION".equals(kind)) throw new BizException(404, WALLET_NOT_FOUND, "钱包不存在");
    List<Row> rows = jdbc.query("SELECT id, balance, frozen, debt FROM wallet WHERE customer_id=? AND kind=?",
        (rs, i) -> new Row(rs.getLong(1), rs.getBigDecimal(2), rs.getBigDecimal(3), rs.getBigDecimal(4)), customerId, kind);
    if (rows.isEmpty()) throw new BizException(404, WALLET_NOT_FOUND, "钱包不存在");
    Row w = rows.get(0);
    return new State(w.balance(), w.frozen(), w.debt(), BigDecimal.ZERO, BigDecimal.ZERO);
  }

  /** 只给同包服务用：当前事务里锁钱包后做互转第二步判断，不重复锁（锁可重入） */
  Map<String, BigDecimal> snapshot(long customerId, String kind) {
    Row w = lock(customerId, kind);
    return Map.of("balance", w.balance(), "frozen", w.frozen(), "debt", w.debt());
  }
}
