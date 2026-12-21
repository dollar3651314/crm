package app.crm.rebate.api;

import app.crm.common.audit.Audit;
import java.math.BigDecimal;
import java.util.List;

/**
 * 冻结佣金对返佣这边的影响（第 5 批 B5-8；说明书 R-17-03、R-17-05、R-11-16，38 的 F18，技术方案 7.1 第 7 步）。风控加 / 解除"冻结佣金"时在自己的事务里调。
 *
 * <p>锁顺序：调用方先锁 IB 的客户行（客户行 → 客户限制 → 钱包 → 提佣单 → 日结单 → … → 审批单），这里只往后锁。
 * 日结（{@code SettlementOps}）、提佣提交 / 审批也先锁同一客户行，所以和冻结 / 解冻排队：解冻和 00:20 日结同时 → 每张日结单只入账一次。
 */
public interface CommissionFreezeOps {
  /** 审批单挂起原因代码：风控冻结佣金 */
  String SUSPEND_CODE = "COMM_FREEZE";

  /** 冻结：这位 IB 待审核、审核中的提佣单挂起（领取人被释放）。返回挂起了几张 */
  int suspendForFreeze(long customerId, String reason, Audit.Actor actor);

  /** 这位客户是不是 IB（冻结佣金只对 IB，R-17-01） */
  boolean isIb(long customerId);

  /** 事务外：按这位 IB 现在"已冻结"且金额 &gt; 0 的日结单张数多取一个，预先取好"佣金入账"单号（单号在事务外取，技术方案 3.6；号可以有空洞） */
  List<String> reserveTxNos(long customerId);

  /**
   * 解冻：锁钱包 → 锁这位 IB 全部"已冻结"的日结单 → 撤提佣单的"冻结佣金"挂起原因（没有别的原因就回待领取，要重新领取）→
   * 金额 &gt; 0 的每张一条"佣金入账"资金单（{@code txNos} 依次用）+ {@code WalletOps.credit}（有欠款先还），改"已入账"。单号不够（解冻前又冻出了新的日结单）→ 409 STATE_CHANGED，调用方事务回滚、重试。
   */
  Released releaseFreeze(long customerId, List<String> txNos, Audit.Actor actor);

  /** 解冻结果：入账了几张日结单、合计金额、撤了几张提佣单的挂起 */
  record Released(int settlements, BigDecimal amount, int unsuspended) {}
}
