package app.crm.funds.api;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 资金模块给运行监控的只读口子（第 6 批 B6-7）：出金付款异常积压（13.7）、钱包核对（7.5，夜间任务链第 5 步）。只普通读，不写不锁、不发提醒、不改钱包。
 */
public interface FundsHealth {
  /** 出金付款异常积压：几张、最老一张从什么时候起（UTC；没有为空） */
  record PayoutBacklog(long count, Optional<LocalDateTime> oldestSinceUtc, Optional<String> oldestTxNo) {}

  /**
   * 出金付款异常积压：和财务首页待办"出金付款待核对"同一个口径——付款状态不明（{@code PAYOUT_UNKNOWN}，从第一次进状态不明起算），
   * 以及付款中但 TopUP 说拒绝、还没确认（{@code PAYING} + {@code REJECTED_UNCONFIRMED}，从最后一次更新起算）。
   */
  PayoutBacklog payoutBacklog();

  /**
   * 一类还冻着钱的单子：资金单类型、段号（只有互转子单分段，别的为空）、这些状态下单子的金额还冻在 walletKind 钱包里；
   * {@code andSql} 不为空时再加这条 SQL 条件（对 fund_tx 的列，不带表别名）才算冻着。
   */
  record FrozenRule(FundTxType type, Integer leg, Set<FundTxStatus> statuses, String walletKind, String andSql) {
    public FrozenRule(FundTxType type, Integer leg, Set<FundTxStatus> statuses, String walletKind) {
      this(type, leg, statuses, walletKind, null);
    }
  }

  /**
   * 钱包 → MT5 已标失败、<b>钱还冻着</b>等日对账的单（N12 ⑤）：日对账在 MT5 查不到就解冻，只记 {@code unfrozen_at_utc}、状态仍是 FAILED，
   * 所以"还冻着"= FAILED 且没记解冻时刻。代码里只此一处定义，钱包核对（{@link #FROZEN}）、日对账取单（{@code TransferReconService}）共用
   * （第 6 批缺陷：钱包核对原来只看 FAILED，解冻后仍算冻着，夜间链每晚报"钱包核对不一致"；派工 crm-frozen-rule#1）。
   */
  String W2M_FAILED_FROZEN = "type = 'WALLET_TO_MT5' AND status = 'FAILED' AND unfrozen_at_utc IS NULL";

  /**
   * 互转第 2 段（钱包 → B）财务标失败、<b>钱还冻着</b>等日对账的子单（crm-transfer-child-manual#1，R-06-07 / N12 ⑤，同 {@link #W2M_FAILED_FROZEN}）：
   * 第 2 段 FAILED 有三种来历——MT5 明确拒绝（当场解冻、父单部分完成）、第一段完成时已还欠款没发（没冻过、父单部分完成·已归还欠款）、财务标失败（钱还冻着、
   * <b>父单还是处理中</b>）。前两种都不记 {@code unfrozen_at_utc}（已有数据也没有），所以按"父单还在处理中"认出第三种；日对账解冻后记解冻时刻、父单改部分完成，
   * 查到成交改判完成、父单完成，都不再算冻着。钱包核对（{@link #FROZEN}）、日对账取单共用。
   */
  String CHILD2_FAILED_FROZEN = "type = 'TRANSFER_CHILD' AND leg = 2 AND status = 'FAILED' AND unfrozen_at_utc IS NULL"
      + " AND parent_tx_id IN (SELECT p.id FROM fund_tx p WHERE p.type = 'TRANSFER_PARENT' AND p.status = 'PROCESSING')";

  /**
   * 还冻着钱的单子（技术方案 7.5，代码里只此一处定义；新增会冻钱的状态必须加进来，{@code FundsHealthDbTest} 核对每一处 {@code freeze} 调用都有对应的规则）：
   * <ul>
   *   <li>出金（主钱包）：待审批（审核中、已挂起都还是 PENDING）、付款中、付款状态不明、待付款、待财务确认（第 7 批 B7-2，恢复数据后）；</li>
   *   <li>钱包 → MT5（主钱包）：待发、处理中、状态不明、待人工；已标失败等日对账、还没解冻的（{@link #W2M_FAILED_FROZEN}；日对账解冻后、FAILED_VOID 都已不冻）；</li>
   *   <li>互转子单第 2 段（钱包 → B，主钱包）：待发、处理中、状态不明、待人工；已标失败等日对账的（{@link #CHILD2_FAILED_FROZEN}，crm-transfer-child-manual#1）。第 1 段（A → 钱包）不冻钱：第 1 段完成时入账再冻结，
   *       冻的是第 2 段要发出去的钱（{@code AccountTransferService.applyFirst}），技术方案 7.5 写的"互转第一段"按代码对应到第 2 段【推断】；</li>
   *   <li>提佣（佣金钱包）：待审核（PENDING）、已通过·等执行（APPROVED_WAITING，第 7 批 B7-2：恢复数据期间通过，钱还冻着）。</li>
   * </ul>
   */
  List<FrozenRule> FROZEN = List.of(
      new FrozenRule(FundTxType.WITHDRAW, null, Set.of(FundTxStatus.PENDING, FundTxStatus.PAYING, FundTxStatus.PAYOUT_UNKNOWN, FundTxStatus.WAIT_PAYMENT,
          FundTxStatus.PENDING_FIN_CONFIRM), "MAIN"),
      new FrozenRule(FundTxType.WALLET_TO_MT5, null, Set.of(FundTxStatus.PENDING, FundTxStatus.PROCESSING, FundTxStatus.UNKNOWN, FundTxStatus.MANUAL), "MAIN"),
      new FrozenRule(FundTxType.WALLET_TO_MT5, null, Set.of(FundTxStatus.FAILED), "MAIN", W2M_FAILED_FROZEN),
      new FrozenRule(FundTxType.TRANSFER_CHILD, 2, Set.of(FundTxStatus.PENDING, FundTxStatus.PROCESSING, FundTxStatus.UNKNOWN, FundTxStatus.MANUAL), "MAIN"),
      new FrozenRule(FundTxType.TRANSFER_CHILD, 2, Set.of(FundTxStatus.FAILED), "MAIN", CHILD2_FAILED_FROZEN),
      new FrozenRule(FundTxType.COMMISSION_WITHDRAW, null, Set.of(FundTxStatus.PENDING, FundTxStatus.APPROVED_WAITING), "COMMISSION"));

  /** 一个对不上的钱包：哪一项（BALANCE / DEBT / FROZEN）、钱包里是多少、按流水 / 单子算出来是多少 */
  record WalletMismatch(long walletId, long customerId, String kind, String item, BigDecimal wallet, BigDecimal expected) {}

  /** 钱包核对结果：核了几个钱包、几处对不上（最多带 {@link #MISMATCH_MAX} 条明细） */
  record WalletCheck(int wallets, int mismatchCount, List<WalletMismatch> mismatches) {}

  int MISMATCH_MAX = 20;

  /**
   * 钱包核对（7.5）：每个钱包（主钱包、佣金钱包）核三项，不等就算一处对不上，<b>不自动修</b>：
   * 余额 = 流水 {@code delta} 合计；欠款 = 最后一条流水的 {@code after_debt}（没有流水为 0）；冻结 = {@link #FROZEN} 里的单子金额按钱包合计。
   */
  WalletCheck checkWallets();

  /** 同 {@link #checkWallets}，只核这一个客户的钱包（用例按真实流程造的数据核对时用） */
  WalletCheck checkCustomer(long customerId);
}
