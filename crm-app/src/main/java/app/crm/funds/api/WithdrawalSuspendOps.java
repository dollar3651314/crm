package app.crm.funds.api;

import app.crm.common.audit.Audit;
import java.util.List;

/**
 * 契约 D（第 4 批 B4-6 挂起·欠款·撤回并发）：出金单的挂起原因只经这里加、撤；待付款挂起中客户能撤回；撤回和"解除挂起后的自动再发"只能有一个成功。
 * 依据：说明书 05 的 R-05-10（第 39 行）、R-05-20（第 49 行）、04 的 R-04-13（第 41 行）；技术方案 {@code 05-资金与钱包-5.md} 5.5 续
 * 第 18 行（发前查欠款）、第 20～23 行（{@code payout_suspend}、{@code suspend.add / remove}）、第 25～30 行（客户看到什么、撤回）、
 * 第 32～36 行（加锁顺序，Amos 2026-12-18 定 Q1 A）、第 45～50 行（测试）；AC-05-61、71、77、78、79。
 * v2（Amos 2026-12-20 定）：Q-D1 A 挂起不改出金单状态；Q-D2 A 撤欠款写在 WalletOps 实现里；Q-D3 A 撤欠款只锁挂起原因行；
 * Q-D4 A 自动再发前也查限制出金；Q-D5 C、Q-D6 B 冲正原因在这个客户的冲正差异全部扣回执行完、提交后另开事务撤。
 * 外包实现、我方写契约测试 {@code app.crm.funds.contract.WithdrawalSuspend*}；本文件原样放进仓库，一个字都不能改（改了整块退回）。
 *
 * <p>共同规矩（契约测试逐条测）：
 * <ol>
 *   <li><b>原因</b>只有 {@link #RISK}、{@link #REVERSAL}、{@link #DEBT}、{@link #RESTORE_DIFF}（"恢复后差异"，第 7 批 B7-5 加）四种；别的值 → 400 {@code REASON_INVALID}。
 *       一个单子可以同时挂几个原因，每个单独加、单独撤；"还挂着" = 有没撤的原因。</li>
 *   <li><b>按单子当前阶段选表</b>（技术方案第 21～22 行）：待审批（审批单待领取 / 审核中 / 已挂起）→ 审批中心现成的 {@code approval_suspend}
 *       （审核中的被释放领取，审批单变"已挂起"，不能领取、不能通过）；待付款（{@link #WAIT_PAYMENT}）→ {@code payout_suspend}
 *       （{@code fund_tx_id}、{@code reason}、{@code added_at_utc}、{@code removed_at_utc}，撤 = 写上 {@code removed_at_utc}，不删行）。
 *       付款中、付款状态不明、已完成、已撤回等其余状态<b>不挂起</b>（R-05-10"已经交给 TopUP，照常走完"）：{@link #add} 返回 false、什么都不写。
 *       {@link #remove} <b>两张表都撤</b>这一个原因。</li>
 *   <li><b>待付款挂起时出金单的状态不变</b>，仍是 {@link #WAIT_PAYMENT}（和审批阶段一样：挂起记在原因表里，出金单状态不动）；
 *       原因<b>全部撤完</b>就是"回到挂起前那一步"：仍是待付款、不用再审批，由 {@link #resendRound} 用同一单号自动再发。</li>
 *   <li><b>加、撤原因</b>（{@link #add}、{@link #remove}、{@link #addForCustomer}、{@link #removeForCustomer}）必须在调用方的事务里调
 *       （同 {@link WalletOps} 规矩 1）：没有事务时抛 {@link org.springframework.transaction.IllegalTransactionStateException}，什么都不写；
 *       调用方回滚，加、撤一起回滚。</li>
 *   <li><b>欠款还到 0 的同一事务撤"欠款"</b>（R-05-20、技术方案第 22 行）：主钱包欠款从 &gt; 0 变成 0 的那一次 {@link WalletOps} 调用
 *       （{@code credit}、{@code unfreeze} 的 REPAY）里，同一事务撤这个客户全部出金单的 {@link #DEBT}。
 *       写在 {@link WalletOps} 的实现里（接口不改），所以入金回调、划转、互转、调账、出金驳回 / 撤回 / 退回……所有入口自动覆盖；
 *       还了一部分、欠款没到 0 的不撤。调用方回滚，撤的也回滚。</li>
 *   <li><b>自动再发</b>（{@link #resendRound}）：只发<b>待付款、没有没撤的原因</b>的单。每张单在一个事务里按"钱包行 → 出金单"加锁、锁里重查：
 *       仍是待付款、没有原因 → 客户还被限制出金 → 加 {@link #RISK}、不发（Q-D4 A：付款中时加的限制，被白名单挡回成待付款后补挂）；
       再查欠款，&gt; 0 → 加 {@link #DEBT}、不发；= 0 → 条件更新（{@code WHERE status = 'WAIT_PAYMENT'}）认领成付款中，
 *       事务提交后发 TopUP：同一个 {@code merchant_ref}（单号，Q5 A）、新的 {@code Idempotency-Key}。同一张单不管几个线程同时跑，TopUP 只受理一次。
 *       定时任务仍是 {@code WithdrawalPayoutJob} 的重发任务（配置项 {@code crm.withdraw.payout-retry-ms} 不变），它调的就是这个函数；
 *       <b>B4-6 不新加定时任务</b>（契约测试的上下文只关了现有的几个）。</li>
 *   <li><b>客户撤回</b>（{@link #withdrawByCustomer}）：待付款<b>挂起中</b>才能撤（没挂起的待付款、付款中、付款状态不明都不能撤）。
 *       一个事务里按"钱包行 → 出金单 → 挂起原因行"加锁、锁里重查，然后 {@link WalletOps#unfreeze}(金额)、单子改 {@link #WITHDRAWN}、
 *       这张单的全部挂起原因一起撤掉；单号作废，之后不管原因怎么变都不再发 TopUP（AC-05-61）。
 *       待审批 / 审核中的照旧交给审批中心的撤回（行为不变）。</li>
 *   <li><b>撤回和自动再发只成功一个</b>（R-05-10、AC-05-79）：两边按同一加锁顺序锁同一张出金单、按锁里的当前状态判。
 *       后到的撤回 → 409 {@link #STATE_CHANGED}"状态已变化，请刷新"，钱、单、原因都不变；后到的撤原因 → 返回 false；后到的再发 → 什么都不做。
 *       不会既解冻又付款；任何一边都不许把死锁、锁超时漏成别的异常（技术方案第 36 行：死锁自动重试，最多 3 次）。</li>
 *   <li><b>锁</b>：凡是加锁的路径都先锁同一客户的主钱包行（已经在本事务锁过的是同一行重锁），再按"出金单（同一客户几张按单号从小到大）→
 *       审批单 → 挂起原因行"；规矩第 5 条的撤欠款只锁挂起原因行、不锁出金单（Q-D3 A：调用方已持有钱包行锁，审批单若已锁也在前面）；方法名按我方登记的 {@code LockOrder} 写（第 4 批任务书 B4-6"登记需求"），名单外的加锁读先报我方登记。</li>
 * </ol>
 * TG-1 上线后撤回前先查 TopUP（AC-05-80）、恢复数据期间不能撤回（R-05-19，第 7 批）不在本契约里测，按任务书写 AC 用例。
 */
public interface WithdrawalSuspendOps {
  /** 风控限制出金（R-17-02、R-05-10） */
  String RISK = "RISK";
  /** 入金冲正（R-04-13）：这个客户的冲正差异全部扣回执行完后撤；扣回调账提交后另开事务撤（Q-D5 C、Q-D6 B），不改表结构 */
  String REVERSAL = "REVERSAL";
  /** 欠款（R-05-20）：欠款还到 0 的同一事务由系统撤 */
  String DEBT = "DEBT";
  /** 恢复后差异（第 7 批 B7-5，R-43-08）：这个客户恢复点之后多拿了钱；孤儿差异全部已处理后由系统撤（差异标已处理提交后另开事务撤，同 {@link #REVERSAL}） */
  String RESTORE_DIFF = "RESTORE_DIFF";

  /** 待付款（= {@link FundTxStatus#WAIT_PAYMENT}）；挂起中也是这个状态 */
  String WAIT_PAYMENT = "WAIT_PAYMENT";
  /** 已撤回（= {@link FundTxStatus#WITHDRAWN}） */
  String WITHDRAWN = "WITHDRAWN";
  /** 撤回时单子已经不是"待付款挂起中"：409，提示"状态已变化，请刷新"（= {@link FundTxService#STATE_CHANGED}） */
  String STATE_CHANGED = "STATE_CHANGED";

  /**
   * {@code suspend.add}：给一张出金单加一个原因（规矩第 2 条按阶段选表）。必须在调用方事务里调。
   *
   * @return true = 加上了；false = 这张单现在不挂起（付款中、付款状态不明、终态）或这个原因已经挂着
   */
  boolean add(long withdrawalId, String reason, Audit.Actor actor);

  /**
   * {@code suspend.remove}：撤一张出金单的一个原因，两张表都撤。必须在调用方事务里调。全部撤完时：审批阶段回待领取（要重新领取），待付款阶段仍是待付款、等自动再发。
   *
   * @return true = 撤掉了；false = 这个原因没挂着（从没加过、已撤、单子已撤回）——不抛异常
   */
  boolean remove(long withdrawalId, String reason, Audit.Actor actor);

  /** 这个客户所有能挂起的出金单（待审批、待付款）都加这个原因（风控加限制、入金冲正用）；必须在调用方事务里调。返回加上了几张 */
  int addForCustomer(long customerId, String reason, Audit.Actor actor);

  /** 这个客户所有出金单都撤这个原因（风控解除、扣回调账执行、还清欠款用），两张表都撤；必须在调用方事务里调。返回撤掉了几张 */
  int removeForCustomer(long customerId, String reason, Audit.Actor actor);

  /** 这张单现在还挂着的原因（两张表合起来，{@link #RISK} / {@link #REVERSAL} / {@link #DEBT}，不分先后）；没有 → 空。不加锁，在事务里调读本事务看得到的值 */
  List<String> activeReasons(long withdrawalId);

  /**
   * 客户撤回（规矩第 7、8 条）。自己开事务；在调用方事务里调时并进去。
   * 不是这个客户的单 → 404 {@code WITHDRAWAL_NOT_FOUND}；不是"待付款挂起中"（也不在审批阶段）→ 409 {@link #STATE_CHANGED}。
   *
   * @return 撤回后的样子（{@link #WITHDRAWN}）
   */
  WithdrawalPayoutOps.View withdrawByCustomer(long customerId, long withdrawalId, String ip);

  /** 自动再发跑一轮（规矩第 6 条）。不许在事务里调（要发 HTTP）。可以重复调、可以和撤回 / 撤原因并发调；返回这一轮发出去（TopUP 受理或没受理都算）的单数 */
  int resendRound();
}
