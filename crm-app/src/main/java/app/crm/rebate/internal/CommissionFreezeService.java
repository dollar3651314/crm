package app.crm.rebate.internal;

import app.crm.approval.api.ApprovalCenter;
import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.docno.DocNoAllocator;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxType;
import app.crm.funds.api.NewFundTx;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import app.crm.rebate.api.CommissionFreezeOps;
import app.crm.rebate.api.SettlementOps;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 冻结佣金对返佣这边的影响（第 5 批 B5-8，契约见 {@link CommissionFreezeOps}）。
 *
 * <p>锁：调用方（风控）已锁 IB 的客户行。冻结：读这位 IB 待审的提佣单号（客户行锁住后，提交 / 审批都排在后面，单号不会再变）→ 审批中心逐张加挂起原因（锁审批单 → 原因行）。
 * 解冻：{@link CommissionWithdrawalRepo#lockWallets} 锁钱包 → {@link #lockFrozen} 锁"已冻结"的日结单（「日结单」层）→ 撤提佣单挂起（审批单）→ 每张 credit（同一钱包行重锁；
 * 还欠款时会撤出金单的"欠款"挂起原因，挂起原因层在审批单之后，所以入账放最后）。
 */
@Service
public class CommissionFreezeService implements CommissionFreezeOps {
  private final JdbcTemplate jdbc;
  private final CommissionWithdrawalRepo repo;
  private final FundTxService funds;
  private final WalletOps walletOps;
  private final ApprovalCenter approvals;
  private final Clock clock;
  private final DocNoAllocator docNo;

  CommissionFreezeService(JdbcTemplate jdbc, CommissionWithdrawalRepo repo, FundTxService funds, WalletOps walletOps, @Lazy ApprovalCenter approvals, Clock clock,
      DocNoAllocator docNo) {
    this.docNo = docNo;
    this.jdbc = jdbc;
    this.repo = repo;
    this.funds = funds;
    this.walletOps = walletOps;
    this.approvals = approvals;
    this.clock = clock;
  }

  @Override
  public int suspendForFreeze(long customerId, String reason, Audit.Actor actor) {
    requireTx();
    int n = 0;
    for (long id : pendingWithdrawals(customerId)) {
      if (approvals.addSuspendCoded(CommissionWithdrawalApprovalHandler.TYPE, String.valueOf(id), SUSPEND_CODE, "风控冻结佣金：" + reason, actor)) n++;
    }
    return n;
  }

  @Override
  public boolean isIb(long customerId) {
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM ib_node WHERE customer_id = ?", Integer.class, customerId);
    return n != null && n > 0;
  }

  @Override
  public List<String> reserveTxNos(long customerId) {
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM settlement WHERE customer_id = ? AND status = ? AND amount > 0", Integer.class, customerId,
        SettlementOps.FROZEN);
    LocalDate day = ServerTime.serverDay(clock.instant());
    List<String> out = new ArrayList<>();
    for (int i = 0; i <= (n == null ? 0 : n); i++) out.add(docNo.next(FundTxType.COMMISSION_IN.docNoType(), day));
    return out;
  }

  @Override
  public Released releaseFreeze(long customerId, List<String> txNos, Audit.Actor actor) {
    requireTx();
    repo.lockWallets(customerId);
    List<Frozen> frozen = lockFrozen(customerId);
    // 先撤提佣单挂起（审批单层），再逐张入账：credit 还欠款时会撤出金单的"欠款"挂起原因（挂起原因层，在审批单之后），反过来就逆了锁顺序
    int unsuspended = 0;
    for (long id : pendingWithdrawals(customerId)) {
      if (approvals.removeSuspendCoded(CommissionWithdrawalApprovalHandler.TYPE, String.valueOf(id), SUSPEND_CODE, actor)) unsuspended++;
    }
    LocalDateTime at = ClockConfig.utc(clock);
    int used = 0;
    BigDecimal total = BigDecimal.ZERO.setScale(2);
    for (Frozen s : frozen) {
      Long fundTx = null;
      BigDecimal repaid = BigDecimal.ZERO.setScale(2);
      if (s.amount().signum() > 0) {
        if (used >= txNos.size()) throw new BizException(409, "STATE_CHANGED", "解冻时又有新的已冻结日结单，请重试");
        FundTx f = funds.createInTx(NewFundTx.of(FundTxType.COMMISSION_IN).customer(customerId).amount(s.amount()).walletKind(Wallets.COMMISSION).actor(actor)
            .reason("解冻佣金：日结 " + s.day() + " 佣金入账").source("SETTLEMENT").txNo(txNos.get(used++)));
        fundTx = f.id();
        repaid = walletOps.credit(customerId, Wallets.COMMISSION, s.amount(), f.id()).repaid();
        total = total.add(s.amount());
      }
      jdbc.update("UPDATE settlement SET status = ?, fund_tx_id = ?, repaid = ?, credited_at_utc = ? WHERE id = ? AND status = ?", SettlementOps.CREDITED, fundTx, repaid,
          at, s.id(), SettlementOps.FROZEN);
    }
    return new Released(frozen.size(), total, unsuspended);
  }

  /** 一张已冻结的日结单 */
  record Frozen(long id, LocalDate day, BigDecimal amount) {}

  /** 「日结单」层：锁这位 IB 全部已冻结的日结单（按 id 从小到大；调用方已锁客户行、钱包） */
  List<Frozen> lockFrozen(long customerId) {
    return jdbc.query("SELECT s.id, s.server_day, s.amount FROM settlement s WHERE s.customer_id = ? AND s.status = ? ORDER BY s.id FOR UPDATE OF s",
        (rs, i) -> new Frozen(rs.getLong(1), rs.getObject(2, LocalDate.class), rs.getBigDecimal(3)), customerId, SettlementOps.FROZEN);
  }

  /** 这位 IB 还在审批中的提佣单（资金单 PENDING；客户行已锁，提交 / 审批 / 撤回都排在后面） */
  private List<Long> pendingWithdrawals(long customerId) {
    return jdbc.queryForList("SELECT id FROM fund_tx WHERE customer_id = ? AND type = ? AND status = 'PENDING' ORDER BY id", Long.class, customerId,
        CommissionWithdrawalRepo.TYPE);
  }

  private static void requireTx() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("要在调用方事务里调（先锁客户行）");
  }
}
