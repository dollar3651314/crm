package app.crm.funds.api;

import java.math.BigDecimal;

/**
 * 契约 B（第 3 批 B3-6 账号互转）：同一客户的账号 A → 账号 B，拆成两段子单 A → 钱包、钱包 → B（说明书 06 的 R-06-11、R-06-12、6.3；
 * 技术方案 05-资金与钱包-1.md 5.4 第 3 点；99-待Amos决定-2.md P10）。外包实现、我方写契约测试 {@code app.crm.funds.contract.AccountTransfer*}；
 * 本文件原样放进仓库，一个字都不能改（改了整块退回）。
 *
 * <p>共同规矩（契约测试逐条测）：
 * <ol>
 *   <li><b>单子</b>：父单 {@link FundTxType#TRANSFER_PARENT}（金额 x、请求编号挂在父单上），子单 {@link FundTxType#TRANSFER_CHILD}，
 *       {@code parent_tx_id} = 父单；第一段子单 {@code login} = 转出账号 A，第二段子单 {@code login} = 转入账号 B，金额都是 x。
 *       每张子单一个自己的单号，发 MT5 时备注 {@code CRM#子单单号}（{@code DocNo.mt5Comment}，R-06-01）。</li>
 *   <li><b>提交</b>（5.4 第 3 点第 1 步）：只建父单（{@link FundTxStatus#PROCESSING}）和第一段子单，<b>不建第二段</b>；钱包不动。
 *       下面任何一条被拒：不建任何单、不调网关、钱包不变——
 *       两个账号有一个不是本人名下（别人的、不存在的）→ 404 {@link #NOT_OWN_ACCOUNT}"只能在自己的账号之间互转"（AC-06-52，两种不区分，不泄露存在与否）；
 *       钱包欠款 &gt; 0 → 409 {@link #DEBT_OUTSTANDING}"请先处理欠款"（R-06-12、S-Q29、AC-06-57）。</li>
 *   <li><b>第一段</b>走 MT5 → 钱包（{@code MtGatewayClient.tradeBalance(A, −x, …)}）。明确拒绝 → 父单 {@link FundTxStatus#FAILED}，钱没动、第二段不建（AC-06-10）；
 *       状态不明 → 父单保持处理中、第二段不建，只按单号查不重发（5.4 第 3 点第 4 步）。</li>
 *   <li><b>第一段完成</b>（5.4 第 3 点第 2 步）：<b>同一个事务</b>里 {@link WalletOps#credit}(x)（先还欠款），再看能不能冻结 x：
 *       能（欠款为 0 且可用 ≥ x）→ {@link WalletOps#freeze}(x)、建第二段子单；
 *       不能（提交后到第一段完成之间来了扣回、产生欠款，credit 已先还了欠款）→ <b>不调 freeze</b>，第二段子单建成
 *       {@link FundTxStatus#FAILED}"失败·未发"（从没发过：{@code sent_at_utc}、{@code mt5_deal} 为空），父单 {@link FundTxStatus#PARTIAL_DEBT_REPAID}，
 *       客户收到站内信 E-42"账号 A 转出的 x 已到钱包，其中 y 用来归还欠款，没有转入账号 B"（说明书 06 的 6.6、32 的 E-42；P10，测试 🔴4，AC-06-63）。</li>
 *   <li><b>第二段</b>走钱包 → MT5（{@code tradeBalance(B, +x, …)}）：完成 → {@link WalletOps#settleFrozen}(x)、父单 {@link FundTxStatus#DONE}（AC-06-05）；
 *       明确拒绝 → {@link WalletOps#unfreeze}(x)、钱留在钱包、父单 {@link FundTxStatus#PARTIAL}（AC-06-11）；
 *       状态不明 → 父单保持处理中、钱冻结着，查到完成后父单完成（AC-06-54）。</li>
 *   <li>同一请求编号再提交（内容一致）→ 返回同一张父单，不再建单、不再调网关（R-06-04）。</li>
 *   <li>父单状态只由两张子单决定（6.3）；互转完成 / 部分完成 / 失败给客户发站内信 E-16（32 的 E-16）；互转不写业绩事件（R-06-13、5.4 末尾）。</li>
 *   <li>钱只经 {@link WalletOps}；加锁顺序按 {@code LockOrder}（客户行 → 资金单 → 钱包：先锁单、再调 WalletOps）；网络调用不在事务里。</li>
 * </ol>
 */
public interface AccountTransferOps {
  /** 钱包欠款 &gt; 0，不让提交（409，"请先处理欠款"） */
  String DEBT_OUTSTANDING = "DEBT_OUTSTANDING";
  /** 转出或转入账号不是本人名下（别人的、不存在的，不区分；404，"只能在自己的账号之间互转"） */
  String NOT_OWN_ACCOUNT = "NOT_OWN_ACCOUNT";

  /**
   * 一张互转的当前样子：父单、转出 / 转入账号、两张子单（按单库里的最新值）。
   *
   * @param first  第一段子单（A → 钱包）；提交成功后一定有
   * @param second 第二段子单（钱包 → B）；第一段完成之前为 null
   */
  record View(FundTx parent, long fromLogin, long toLogin, FundTx first, FundTx second) {}

  /**
   * 门户提交互转。被拒抛 {@link app.crm.common.error.BizException}（规矩第 2 条）。
   * 返回前把网关已经回了结果的步骤在本次调用里推进完（第一段完成 → 第 2 步 → 第二段发出并按回包处理）；遇到状态不明就停在那里，交给 {@link #resolveRound}。
   *
   * @param amount    x：&gt; 0、最多两位小数（否则 400 {@code AMOUNT_INVALID}）
   * @param requestId 前端打开表单时生成的请求编号（R-06-04）
   */
  View submit(long customerId, long fromLogin, long toLogin, BigDecimal amount, String requestId);

  /** 读一张互转（按父单）；不是这个客户的、或不是互转父单 → 404 {@code FUND_TX_NOT_FOUND}。 */
  View get(long customerId, long parentId);

  /**
   * 跑一轮"状态不明只按单号查"（定时任务每 5 分钟调的就是它）：对状态不明的互转子单按 {@code CRM#单号} 去 MT5 找，
   * 找到且金额一致按完成处理并接着推进（第一段完成 → 第 2 步、第二段发出；第二段完成 → 父单完成），没找到保持不明；不重发任何一笔。
   * 可以重复调；返回这一轮改了状态的单数。
   */
  int resolveRound();
}
