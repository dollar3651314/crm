package app.crm.recon.api;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 对账差异（{@code recon_diff}，技术方案 7.3"幂等"、7.4、5.8 补漏；说明书 13 的 R-13-01、R-13-03；第 3 批 B3-4 我方登记）。
 * 表归 recon（技术方案 1.4"recon：对账批次、差异、调账"），别的模块（B3-4 补漏扫描、冲正回调；以后的日对账）只经这里写，不直接 INSERT。
 * 表由外包 B3-4 的 V25 建（列见 {@link NewDiff}，DDL 写在派工说明里）。
 *
 * <p><b>唯一</b>：{@code (server_day, party, diff_type, ref_no)}，"重跑只更新不新增"——同一条差异第二轮再发现，不多一行，
 * 只把 {@code last_seen_at_utc} 改成这一次、{@code seen_count + 1}；状态、金额、说明都不动（财务已经在处理的不会被重新打开）。
 *
 * <p><b>锁</b>：{@code INSERT … ON DUPLICATE KEY UPDATE} 只给差异这一行加锁，不是加锁读，全局锁顺序不加层。
 * 可以在调用方事务里调（冲正回调：同一事务里"标已冲正 → 记差异 → 写负的业绩事件"），也可以不在事务里调（补漏扫描每发现一条记一条）。
 */
public interface ReconDiffs {
  /** 对账方：TopUP */
  String PARTY_TOPUP = "TOPUP";
  /** 对账方：MT5（日对账，下一批） */
  String PARTY_MT5 = "MT5";

  /** TopUP 有到账、crm 没入账（回调丢了，R-04-11、R-13-03 第一类）：ref_no = TopUP 事件号，server_day = 到账时刻的服务器日 */
  String TOPUP_MISSING = "TOPUP_MISSING";
  /** TopUP 冲正（入账后收到 {@code deposit.reversed}，R-04-13、R-13-03）：ref_no = 被冲正的入金单号，server_day = 那张入金单的服务器日 */
  String TOPUP_REVERSED = "TOPUP_REVERSED";
  /** TopUP 和 crm 都有这笔到账、取到分不相等（第 6 批 B6-4 入金对账，R-13-03；实付 100.123456 对 crm 100.12 算相等，AC-13-57）：
   * ref_no = TopUP 到账编号，server_day = 到账时刻的服务器日，crm_amount = crm 入账、party_amount = TopUP 实付到分、party_amount_raw = 实付原文 */
  String TOPUP_AMOUNT_MISMATCH = "TOPUP_AMOUNT_MISMATCH";
  /**
   * 出金付款状态不一致（第 6 批 B6-5，R-13-03 付款状态、AC-13-55）：crm 是付款状态不明 / 失败，TopUP 已付款。ref_no = 出金单号，
   * server_day = 出金单建单的服务器日（日对账和以后再见到同一单只更新），crm_amount = 出金金额。没处理完之前这张单不能退回钱包（R-13-07）。
   */
  String PAYOUT_STATUS_MISMATCH = "PAYOUT_STATUS_MISMATCH";
  /**
   * 出金已退回钱包后 TopUP 又付了（第 6 批 B6-5，R-05-16、AC-05-60）：回调 / 查询 / 日对账见到都记这一条（同一唯一键只更新），单子不自动变。
   * 处理：领取 → 改判已完成（{@link #markRejudged}）→ 发起扣回调账（主钱包，扣到 0 记欠款）→ 调账通过自动已处理。ref_no、server_day 同上。
   */
  String PAYOUT_PAID_AFTER_REFUND = "PAYOUT_PAID_AFTER_REFUND";

  // ---- crm ↔ MT5 日对账（第 6 批 B6-2，技术方案 7.3、R-13-02、F17、F19、R-08-07；party = MT5，server_day = 对账的那个服务器日）
  /** 余额类成交备注不是 CRM#（MT5 后台直接改余额，4.8）：ref_no = deal 号 */
  String MT5_NON_CRM_BALANCE = "MT5_NON_CRM_BALANCE";
  /** crm 完成、MT5 没有这个 CRM#单号的成交：ref_no = crm 单号 */
  String MT5_MISSING = "MT5_MISSING";
  /** MT5 有这个 CRM#单号的成交、crm 失败或不明（不是完成）：ref_no = crm 单号 */
  String CRM_NOT_DONE = "CRM_NOT_DONE";
  /** 两边都有、金额不一致（两边金额都记，按到分比）：ref_no = crm 单号 */
  String AMOUNT_MISMATCH = "AMOUNT_MISMATCH";
  /** 交易成交 crm 有、整天补拉没有（MT5 删了，F17）：有佣金明细的每个拿过钱的 IB 一条（ref_no = deal号:IB号，Q3），没有明细的整笔一条（ref_no = deal 号） */
  String DEAL_MISSING = "DEAL_MISSING";
  /** 交易成交量和副本不一致（副本不改，3.11、F17）：同上按 IB 拆 */
  String VOLUME_MISMATCH = "VOLUME_MISMATCH";
  /** crm 没有这个账号（F19、R-08-07；只在对账、账号同步写）：ref_no = 登录号；没处理完之前同一个账号只一条（open_login 唯一） */
  String UNKNOWN_LOGIN = "UNKNOWN_LOGIN";
  /**
   * 同一 deal 号内容不同（crm-deal-conflict#1；拉成交时写，不等日对账）：MT5 这次给的 deal 和 crm 副本的登录号、时间、类型、成交量有不同。
   * 副本不改、这次的不入库不算佣。ref_no = deal 号（同一个号后来又给了另一份内容：deal号#2、#3…，见 {@link #recordContentConflict}），
   * server_day = 副本那笔的服务器日，login / crm_volume_raw = 副本的，party_volume_raw = 这次的，detail 写两边的内容。
   * <b>可能影响佣金</b>（登录号、类型、时间变了没有自动扣回或补算的路径，#228 审查 🟡3），核实后处理，处理完标已处理。
   */
  String DEAL_CONFLICT = "DEAL_CONFLICT";
  /**
   * MT5 同单号多笔、财务选了其中一笔记完成后剩下的那几笔（资金第 4 条，Amos 01-01 定；crm-batch-b#1）：复核通过时每笔记一条，
   * ref_no = 这笔的 deal 号，server_day = 通过那一刻的服务器日，fund_tx_id = 那张划转单，party_amount = 这笔按 crm 方向的金额，detail 写选中的是哪一笔。
   * <b>不自动退款</b>：多出来的钱在 MT5 上，人工核实处理。涉及钱，<b>不能</b>"核实后标已处理"（#342 审查 crm-review#69 🔴3，主会话定）；关闭路径等扣回（B7-5 ②）一起设计。
   */
  String MT5_DUP_DEAL = "MT5_DUP_DEAL";

  // ---- 恢复点之后的孤儿差异（第 7 批 B7-5，R-43-08；server_day = 对方记录时刻的服务器日；对方有、库里没有对应单子）
  /** TopUP 付款库里没有（财务导入 TopUP 后台导出的付款清单比出来；处理中、审核中的也算）：ref_no = TopUP 提现号，crm_amount = 付款金额（多拿的钱） */
  String RESTORE_ORPHAN_PAYOUT = "RESTORE_ORPHAN_PAYOUT";
  /** TopUP 到账库里没有（按天拉到账比出来）：ref_no = TopUP 到账编号，party_amount = 实付到分（少拿的钱，补单入账了结） */
  String RESTORE_ORPHAN_DEPOSIT = "RESTORE_ORPHAN_DEPOSIT";
  /** MT5 带 CRM# 的余额 deal 库里没有对应单子：ref_no = deal 号 */
  String RESTORE_ORPHAN_DEAL = "RESTORE_ORPHAN_DEAL";
  /** 三种孤儿差异 */
/**
   * B7-5（#161 审查 🔴3）：TopUP 付款的这几种状态是钱没付出去（孤儿付款比对不算；已有的孤儿付款最新状态变成这几种才能附记录标已处理）。
   * 存在 {@code recon_diff.party_status}（小写，TopUP 原文）。
   */
  java.util.List<String> PAYOUT_NOT_PAID = java.util.List.of("failed", "rejected", "closed", "cancelled", "canceled");
    java.util.List<String> RESTORE_ORPHAN_TYPES = java.util.List.of(RESTORE_ORPHAN_PAYOUT, RESTORE_ORPHAN_DEPOSIT, RESTORE_ORPHAN_DEAL);

  /**
   * 同一 deal 号内容不同专用（crm-deal-conflict#2，#228 审查 🟡2）：{@code d.refNo()} 给 deal 号。和这个 deal 号最近记的那条（按 id）说明相同——
   * 同一份冲突重复出现——只加次数、回 null；不同了（或还没记过）就新记一条待处理的：第 1 份关联号 = deal 号，以后 deal号#2、#3…
   * （已标已处理的那条不重新打开，处理记录留着）。回新记的那条的关联号；并发两边都想新记同一个号时只有一边回它。
   * 不加锁读（读最近一条是普通读），在调用方事务里调。
   */
  String recordContentConflict(NewDiff d);

  /** 新差异的状态：待处理（第 6 批 B6-3 差异处理页领取） */
  String OPEN = "OPEN";
  /** 处理中：有人领取了（B6-3；{@code claimed_by} = 领取人），30 分钟不动自动放回 {@link #OPEN} */
  String PROCESSING = "PROCESSING";
  /** 已从这条差异发起调账，等调账审批（B4-3）；不参加 30 分钟释放 */
  String WAITING_ADJUSTMENT = "WAITING_ADJUSTMENT";
  /** 已处理：认领、核实后标已处理、扣回调账通过（B6-3） */
  String DONE = "DONE";
  /** 处理中·等复核（第 7 批 B7-5 #161 复审：认不出客户的孤儿付款，一人提交"核实后标已处理"、另一人复核通过才 {@link #DONE}） */
  String WAITING_REVIEW = "WAITING_REVIEW";

  /** 处理方式（{@code handle_method}，B6-3）：认领（MT5 后台改余额，另记一张 MT5_BALANCE 资金单） */
  String METHOD_ACKNOWLEDGE = "ACKNOWLEDGE";
  /** 处理方式：核实后标已处理（不涉及钱，任务书 Q4 A） */
  String METHOD_CLOSE = "CLOSE";
  /** 处理方式：扣回调账审批通过 */
  String METHOD_CLAWBACK = "CLAWBACK";
  /** 处理方式：补单入账（第 6 批 B6-4，{@link #TOPUP_MISSING} 按 TopUP 实付建入金单入账；handle_fund_tx_id = 那张入金单） */
  String METHOD_MAKEUP = "MAKEUP";
  /**
   * 已改判（第 6 批 B6-5）：{@link #PAYOUT_PAID_AFTER_REFUND} 的出金单已经从已退回改判已完成，差异<b>仍在处理中</b>，等扣回调账；
   * 调账通过时处理方式改成 {@link #METHOD_CLAWBACK}。没改判的这类差异不能发起扣回（{@link #beginAdjustment} 条件里挡）。
   */
  String METHOD_REJUDGE = "REJUDGE";
  /** 处理方式：补加调账审批通过（第 6 批 B6-6，{@link #CRM_NOT_DONE} 的 MT5 → 钱包单改判完成后补加进钱包，AC-06-53） */
  String METHOD_ADD_BACK = "ADD_BACK";

  /**
   * 一条差异里调账要用的几样（{@link #find}）。{@code ibId} 是佣金类差异的扣回对象（#114 审查 🟡3）：按 IB 拆的 = 这个 IB，整笔一条为空；
   * 扣回只看它，不看 {@code customerId}（整笔一条的 customerId 是交易员，交易员本人也是 IB 时不能从他的佣金钱包扣）。
   */
  record Diff(long id, String party, String type, String refNo, Long customerId, BigDecimal crmAmount, String status, Long claimedBy, Long ibId,
      Long crmVolumeRaw, Long partyVolumeRaw) {}

  /**
   * 佣金类差异的扣回（第 6 批 B6-3）：扣回对象 {@code ibId}、能扣的上限 {@code max}、页面预填 {@code suggested}、{@code exact} = 金额必须正好是 max。
   * <ul>
   *   <li>{@link #DEAL_MISSING}（成交被删）：这个 IB 在这笔成交上的佣金全部扣回，金额必须 = crmAmount。</li>
   *   <li>{@link #VOLUME_MISMATCH}（成交量变了）：crmAmount 是这个 IB 按 crm 成交量拿的<b>整笔</b>佣金，不是差额。成交量变小才扣回，
   *       预填 crmAmount ×（crm 量 − MT5 量）÷ crm 量、往下取到分（推断：按量线性，明细是"量 × 每手额度"再到分）；财务可以改，但不能超过 crmAmount。
   *       成交量变大（IB 少拿了）不是扣回，返回 null（补发不在本批）。</li>
   * </ul>
   * 别的类型、没有扣回对象（整笔一条）、没有佣金金额的返回 null。
   */
  record Clawback(long ibId, BigDecimal max, BigDecimal suggested, boolean exact) {}

  static Clawback clawbackOf(String type, Long ibId, BigDecimal crmAmount, Long crmVolumeRaw, Long partyVolumeRaw) {
    if (ibId == null || crmAmount == null || crmAmount.signum() <= 0) return null;
    if (DEAL_MISSING.equals(type)) return new Clawback(ibId, crmAmount, crmAmount, true);
    if (!VOLUME_MISMATCH.equals(type)) return null;
    if (crmVolumeRaw == null || partyVolumeRaw == null || crmVolumeRaw <= 0 || partyVolumeRaw < 0 || partyVolumeRaw >= crmVolumeRaw) return null;
    BigDecimal s = crmAmount.multiply(BigDecimal.valueOf(crmVolumeRaw - partyVolumeRaw)).divide(BigDecimal.valueOf(crmVolumeRaw), 2, java.math.RoundingMode.DOWN);
    return s.signum() > 0 ? new Clawback(ibId, crmAmount, s, false) : null;
  }

  /**
   * 一条差异。
   *
   * @param serverDay 归属的服务器日（唯一键的一部分；同一条差异每轮扫描必须算出同一天，所以用到账时刻 / 原单的日子，不用"扫描那天"）
   * @param party 对账方 {@link #PARTY_TOPUP} / {@link #PARTY_MT5}
   * @param type 差异类型（{@link #TOPUP_MISSING}、{@link #TOPUP_REVERSED} …，最多 32 字）
   * @param refNo 关联号（入金单号 / deal 号 / 事件号，最多 128 字）
   * @param customerId 涉及的客户（查不到为 null）
   * @param fundTxId crm 这边的资金单（crm 没有的为 null）
   * @param crmAmount crm 这边的金额（到分；crm 没有为 null）
   * @param partyAmount 对方的金额（取到分，R-13-03；对方没有为 null）
   * @param partyAmountRaw 对方金额原文（TopUP 实付原文；没有为 null，最多 64 字）
   * @param detail 给财务看的说明（最多 500 字，超了截短）
   * @param login MT5 登录号（MT5 对账的差异；别的为 null）
   * @param crmVolumeRaw crm 成交副本的成交量原值（{@link #VOLUME_MISMATCH}；别的为 null）
   * @param partyVolumeRaw 整天补拉的成交量原值（同上）
   * @param ibId <b>扣回对象</b>（#114 审查 🟡3）：{@link #DEAL_MISSING} / {@link #VOLUME_MISMATCH} 按 IB 拆的那几条 = 这个 IB 的 {@code ib_node.id}
   *     （此时 customerId = 这个 IB 的客户、crmAmount = 它在这笔成交上的佣金合计，关联号 "deal:ib"）；这笔没有佣金明细的整笔一条、别的类型都为 null——
   *     那时 customerId 是交易员（或对方单据的客户），<b>不能拿来扣回佣金</b>。差异处理页按 ibId 判断能不能从佣金钱包扣回，不按类型、不按关联号里有没有冒号
   */
  record NewDiff(LocalDate serverDay, String party, String type, String refNo, Long customerId, Long fundTxId, BigDecimal crmAmount,
      BigDecimal partyAmount, String partyAmountRaw, String detail, Long login, Long crmVolumeRaw, Long partyVolumeRaw, Long ibId) {
    /** 不是按 IB 拆的（ibId 空） */
    public NewDiff(LocalDate serverDay, String party, String type, String refNo, Long customerId, Long fundTxId, BigDecimal crmAmount,
        BigDecimal partyAmount, String partyAmountRaw, String detail, Long login, Long crmVolumeRaw, Long partyVolumeRaw) {
      this(serverDay, party, type, refNo, customerId, fundTxId, crmAmount, partyAmount, partyAmountRaw, detail, login, crmVolumeRaw, partyVolumeRaw, null);
    }

    /** 不带登录号、成交量的（TopUP 的差异） */
    public NewDiff(LocalDate serverDay, String party, String type, String refNo, Long customerId, Long fundTxId, BigDecimal crmAmount,
        BigDecimal partyAmount, String partyAmountRaw, String detail) {
      this(serverDay, party, type, refNo, customerId, fundTxId, crmAmount, partyAmount, partyAmountRaw, detail, null, null, null);
    }
  }

  /**
   * 记一条差异。新的返回 true；同一 {@code (serverDay, party, type, refNo)} 已经有了返回 false（只更新最后发现时间和次数，不算错）。
   * {@link #UNKNOWN_LOGIN} 另有"没处理完之前同一个登录号只一条"（{@code open_login} 唯一键，B6-2）：别的天再发现也只更新那一条。
   * 参数不合法（日子 / 对账方 / 类型 / 关联号为空，对账方不认识，超长）抛 {@link IllegalArgumentException}、不写。
   */
  boolean record(NewDiff diff);

  /**
   * 同 {@link #record}，给认不出客户的差异（{@code customerId} 必须为空，否则 {@link IllegalArgumentException}）：SQL 里客户号写死 NULL，
   * 不经外键锁客户行，调用方不用先锁客户行（#177 方向 B：账号同步"crm 没有这个账号"）。锁顺序检查（LockOrder 规则 17）按字面 NULL 认。
   */
  boolean recordWithoutCustomer(NewDiff diff);

  /** 按 id 读一条差异（普通读，在事务外用来校验和报错；没有返回 null） */
  Diff find(long diffId);

  /** 范围外和不存在回的同一个 404（{@link #findVisible}）：码和文案都一样，不能按响应分出单子在不在 */
  String NOT_FOUND_CODE = "NOT_FOUND";
  String NOT_FOUND_TEXT = "没有这条差异";

  /**
   * 按 id 读一条看的人数据范围内的差异（普通读，事务外；crm-batch-b#1，#278 审查 🔴1 同类第 2 次）：按单号的写接口第一步调它，之后才做跟这条差异有关的检查。
   * 范围和差异页的领取、认领同一口径（客户归属 {@code customer.sales_id}；不是全部范围的看不到没有客户的差异）。
   * 不在范围或不存在都抛 404 {@link #NOT_FOUND_CODE}；存在但不在范围的另记一条"越权访问"（单独提交，{@code api} 写进审计）
   */
  Diff findVisible(app.crm.admin.api.AdminContext ctx, long diffId, String api);

  /**
   * 调账发起的第一句（第 6 批 B6-3 改：只能由领取人发起，"没领取、别人领取的不能处理"）：条件更新把<b>本人领取</b>的差异从处理中改成等调账审批、
   * 记下进入等调账的时刻。返回 false 表示没领取、别人领取、已经处理或在等别的调账。锁顺序：差异 → 调账资金单 → 审批单。
   */
  default boolean beginAdjustment(long diffId, long customerId, long staffId) {
    return beginAdjustment(diffId, customerId, staffId, false);
  }

  /** 同上；admin = 发起人是管理员（超管）：孤儿付款"导入人不能发起扣回"对管理员不适用（Amos 12-23 定"管理员一个人就可以做所有事情"） */
  boolean beginAdjustment(long diffId, long customerId, long staffId, boolean admin);

  /** 调账资金单建好后，把单号记到上一步改成等调账的差异上（同一事务，差异行已经被上一步锁住） */
  void attachAdjustment(long diffId, long fundTxId);

  /** 调账通过：把这条调账关联的、仍在等审批的差异标成已处理（处理方式 = 扣回 / 补加（B6-6），处理人 = 领取人）。在动钱的事务里放最后一句。 */
  void finishAdjustment(long diffId, long fundTxId, String method);

  /** 调账驳回 / 撤回：把这条调账单关联的、仍在等审批的差异退回待处理，清空调账单号和领取人（可以再领取）。 */
  void reopenAdjustment(long fundTxId);

  /**
   * 补单入账做完（B6-4）：把"本人领取、处理中、TopUP 缺单"的这条差异标已处理、处理方式补单、记入金单。条件更新，改到 0 行返回 false
   * （别人领的、已处理的、类型不对）——调用方要抛错让整个补单事务回滚。<b>必须是补单事务的最后一句</b>（任务书 -6：钱的事务里差异更新放最后）。
   */
  boolean finishMakeup(long diffId, long staffId, long fundTxId);

  /**
   * 改判已完成做完（B6-5）：把"本人领取、处理中、还没改判"的 {@link #PAYOUT_PAID_AFTER_REFUND} 标成已改判（处理方式 {@link #METHOD_REJUDGE}，
   * 状态仍是处理中，等扣回调账）。条件更新，改到 0 行返回 false，调用方抛错回滚。<b>改判事务的最后一句</b>。
   * 第 6 批 B6-6：MT5 一方的 {@link #CRM_NOT_DONE}（划转单改判完成，钱包 → MT5 之后扣回、MT5 → 钱包之后补加）同样走这里。
   */
  boolean markRejudged(long diffId, long staffId);

  /**
   * 按主键锁一条差异（「对账差异」层，只锁这一行）：事务里之后要改这条差异、又要先锁资金单 / 出金单 / 审批单的（孤儿付款复核），
   * 先锁它（#177 审查 🔴1，LockOrder 规则 16 的守护层）；顺带用这句加锁读带回导入这条孤儿付款的人（首次记下的、最后改 TopUP 状态的）、比对记下这条孤儿成交的人（crm-batch-b#7）；别的类型返回空集。
   * 孤儿付款复核、孤儿付款 / 孤儿成交的扣回 / 补加调账审批（crm-batch-b#7）在审批事务里判"导入人 / 记录人不能审"用它，不再普通读（规则 15：crm-rule15-legacy#1 修 #29 后露出；原来只锁不读的 lockForUpdate 随之没有调用方，删掉）
   */
  java.util.Set<Long> lockImporters(long diffId);

  /**
   * 这位员工是不是导入这条孤儿付款的人（首次记下它的、或最后改它 TopUP 状态的；第 7 批 B7-5 #161 复审，主会话默认）：是的话不能标已处理、不能发起扣回。
   * 普通读，事务外报错用；真正把关在 {@link #beginAdjustment} 和标已处理的条件更新里。别的类型一律 false。
   */
  boolean importedBy(long diffId, long staffId);

  /** 这个客户、这个类型、这个关联号有没有没处理完（不是已处理）的差异：有返回最早那条的 id，没有返回 null。普通读：调用方要在锁住出金单之后读（B6-5 退回钱包"锁后再查"）；带客户号是为了走客户索引 */
  Long openDiff(long customerId, String type, String refNo);

  /**
   * 同 {@link #openDiff}，加锁读（{@code FOR SHARE}，「对账差异」层；调用方已锁这位客户的客户行，沿 idx_recon_diff_customer 锁这位客户的差异行）：
   * 快照还没定、之后还要锁钱包 / 挂起的事务用（规则 15 #15，crm-rule15-legacy#1 PR②）
   */
  Long openDiffLocked(long customerId, String type, String refNo);
}
