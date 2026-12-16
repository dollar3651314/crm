package app.crm.funds.api;

import java.math.BigDecimal;

/**
 * 契约 A（第 3 批 B3-2，技术方案 5.3）：改钱包只经这六个函数。外包实现、我方写契约测试
 * {@code app.crm.funds.contract}；本文件原样放进仓库，一个字都不能改（改了整块退回）。
 *
 * <p>共同规矩（契约测试逐条测）：
 * <ol>
 *   <li><b>必须在调用方的事务里调</b>（同一事务里建单 + 动钱）：没有事务时抛 {@link org.springframework.transaction.IllegalTransactionStateException}，钱包不变。</li>
 *   <li>每次调用：{@code SELECT … FOR UPDATE} 锁这一行钱包 → 算 → 写流水 {@code wallet_ledger} → 更新钱包，都在调用方的那个事务里；
 *       调用方回滚，钱包和流水一起回滚。</li>
 *   <li><b>业务拒绝（{@link app.crm.common.error.BizException}）不把调用方事务标成"只能回滚"</b>：调用方接住异常后照样能提交已做的事
 *       （技术方案 5.4 互转第 2 步、测试 🔴4）。被拒的那次调用不改钱包、不写流水。</li>
 *   <li>金额：非空、&gt; 0、最多两位小数，否则 {@link #AMOUNT_INVALID}（400）。</li>
 *   <li>钱包不存在（客户没建钱包或 kind 不是 {@link Wallets#MAIN} / {@link Wallets#COMMISSION}）→ {@link #WALLET_NOT_FOUND}（404）。</li>
 *   <li>流水：每条 {@code before_* / after_*} 如实记余额、冻结、欠款，{@code delta = after_balance − before_balance}；
 *       同一钱包的流水按 id 排，后一条的 before 等于前一条的 after，最后一条的 after 等于钱包当前值；{@code fund_tx_id} 记传入的 fundTxId（可空）。
 *       种类：CREDIT 入账、REPAY 还欠款、FREEZE 冻结、UNFREEZE 解冻、SETTLE 结算、CLAWBACK 扣回、DEBIT 扣钱。</li>
 *   <li>可用 = balance − frozen，不存。数据库约束（V9）照旧：balance ≥ 0、0 ≤ frozen ≤ balance、debt ≥ 0、debt = 0 或 balance = frozen。</li>
 * </ol>
 */
public interface WalletOps {
  String AMOUNT_INVALID = "AMOUNT_INVALID";
  String WALLET_NOT_FOUND = "WALLET_NOT_FOUND";
  /** freeze / debit：可用 &lt; x（400） */
  String AVAILABLE_INSUFFICIENT = "AVAILABLE_INSUFFICIENT";
  /** unfreeze / settleFrozen：冻结 &lt; x（409，说明调用方的单子和钱包对不上） */
  String FROZEN_INSUFFICIENT = "FROZEN_INSUFFICIENT";

  /** 调用后钱包的值；repaid = 这次拿去还欠款的钱，debtAdded = 这次新记的欠款（只有 claw 会 &gt; 0），都没有时是 0.00 */
  record State(BigDecimal balance, BigDecimal frozen, BigDecimal debt, BigDecimal repaid, BigDecimal debtAdded) {
    public BigDecimal available() {
      return balance.subtract(frozen);
    }
  }

  /** 进钱：先还欠款 还 = min(debt, x)，debt −= 还；balance += x − 还。还了钱写一条 REPAY，余下进余额写一条 CREDIT（余下为 0 不写）。 */
  State credit(long customerId, String kind, BigDecimal amount, Long fundTxId);

  /** 可用 ≥ x 才冻结：frozen += x，写 FREEZE；否则 {@link #AVAILABLE_INSUFFICIENT}。 */
  State freeze(long customerId, String kind, BigDecimal amount, Long fundTxId);

  /** 冻结 ≥ x 才解冻：frozen −= x，写 UNFREEZE；有欠款时这 x 先还欠款（balance −= 还、debt −= 还），还了写 REPAY；否则 {@link #FROZEN_INSUFFICIENT}。 */
  State unfreeze(long customerId, String kind, BigDecimal amount, Long fundTxId);

  /** 冻结 ≥ x 才结算：frozen −= x、balance −= x，写 SETTLE；否则 {@link #FROZEN_INSUFFICIENT}。 */
  State settleFrozen(long customerId, String kind, BigDecimal amount, Long fundTxId);

  /** 扣回：扣 = min(可用, x)，balance −= 扣；debt += x − 扣；冻结不动。写 CLAWBACK（扣为 0 时也写，记欠款变化）。不会因可用不足拒绝。 */
  State claw(long customerId, String kind, BigDecimal amount, Long fundTxId);

  /** 普通减钱：可用 ≥ x 才扣，balance −= x，写 DEBIT；否则 {@link #AVAILABLE_INSUFFICIENT}（R-13-09）。 */
  State debit(long customerId, String kind, BigDecimal amount, Long fundTxId);

  /** 读当前值（不加锁、不写流水；事务里先调过上面的函数时读到的是本事务内的最新值）。repaid、debtAdded 为 0.00。 */
  State read(long customerId, String kind);
}
