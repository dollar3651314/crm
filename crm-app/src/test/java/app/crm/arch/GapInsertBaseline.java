package app.crm.arch;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 规则 18（{@link LockOrder#R_GAP_INSERT}）的存量名单：检查上线时（staging b887f64）生产代码上已有的命中，键 = "规则18 | 锁 加锁的方法（表）→ 插 插行的方法"，
 * 不带行号、不带入口，逐条完全相等才算。照 {@link PlainReadFirstBaseline} 的先例（主会话 12-23 定 A）：只减不增——不在名单里的新命中报红；
 * 名单里已经不再命中的报红（修掉一处必须同时删登记）；条数不超过冻结时的 {@value #FROZEN} 条。值是"#编号 分类"，编号对应 PR 正文和项目索引第 9 节的命中表；
 * 分类：真问题 / 待定（要两会话 SQL 实测定性）/ 低风险。修复排期：存量①（资金：#1、#4、#6～#10）、存量②（IB / 返佣：#5、#11～#16）。
 * 存量①（crm-gap-insert-legacy#1，SQL 两会话实测、主会话定）：#4 / #7 / #8 / #9 已修、删掉；#1 降待定（只在钱包 id 较大的那位客户一条流水都没有时 12/20（#200 审查 🟡2 订正），出金提交必写
 * FREEZE 流水，实际不出现）；#6 降低风险（#177 已先插后查，交错单号 0/140）；#10 待定（id 大的 IB 一张资金单都没有时 12/20，已有重试兜底：
 * {@code RiskRestrictionService#retryOnDeadlockOnce}）。
 * 存量②（crm-gap-insert-legacy#2 实测、#3 修，主会话定）：#5、#13 真会死锁（#13 没选上级的 IB 申请通过、账号交错 20/20；#5 发起登记 vs 撤回 / 驳回释放 7/20），
 * 按"补拿闸门行"修（IbApplyHandler 不管选没选上级都拿闸门，撤回 / 驳回同走 lockSubject；归属变更也拿），写法没变、规则 18 照样命中，降"低风险·闸门兜底"；
 * #12、#14、#15、#16 有闸门时 0/20、去掉闸门跨段交错 20/20（#12 两种都 0/20），同降"低风险·闸门兜底"；#11 主键等值走 eq_ref、不锁间隙，0/20，降"低风险"。
 * "闸门兜底"由规则 19（{@link GateFirstTest}）机器守住：碰这几张表的间隙之前必须已经拿了闸门行。
 */
final class GapInsertBaseline {
  private GapInsertBaseline() {}

  /** 冻结时的条数：只减不增 */
  static final int FROZEN = 16;

  static final Pattern KIND = Pattern.compile("#(\\d+) (真问题|待定|低风险|低风险·闸门兜底)");

  /**
   * 冻结时（staging b887f64）的 16 个键：名单里的键只能是这里的（#196 审查 🟡6：修掉一条后不能换一个新键顶上）。只减——修掉的从 ENTRIES 删，这里不动。
   * 分类（值）的改动不在这里管，靠审查和 PR 正文附实测数据
   */
  static final Set<String> FROZEN_KEYS = Set.of(
      "规则18 | 锁 app.crm.funds.withdraw.WithdrawalRepo#lockMakeupCredits（wallet_ledger）→ 插 app.crm.funds.internal.WalletOpsImpl#ledger",
      "规则18 | 锁 app.crm.admin.auth.StaffAuthRepo#lockActiveSuperAdmins（staff）→ 插 app.crm.admin.auth.StaffAuthRepo#insertStaff",
      "规则18 | 锁 app.crm.alert.internal.AlertRecipientRepo#lockCategory（alert_recipient）→ 插 app.crm.alert.internal.AlertRecipientRepo#doInsert",
      "规则18 | 锁 app.crm.funds.withdraw.WithdrawalSuspendRepo#lockActive（payout_suspend）→ 插 app.crm.funds.withdraw.WithdrawalSuspendRepo#add",
      "规则18 | 锁 app.crm.ib.internal.ReviewScopeService#overlapping（review_scope）→ 插 app.crm.ib.internal.ReviewScopeService#insert",
      "规则18 | 锁 app.crm.approval.internal.ApprovalRepo#activeSuspendsForUpdate（approval_suspend）→ 插 app.crm.approval.internal.ApprovalRepo#insertSuspend",
      "规则18 | 锁 app.crm.funds.withdraw.WithdrawalSuspendRepo#lockActive（payout_suspend）→ 插 app.crm.funds.withdraw.WithdrawalSuspendRepo#addReversalIfAbsent",
      "规则18 | 锁 app.crm.risk.internal.RiskRestrictionService#addBySystem（restriction）→ 插 app.crm.risk.internal.RiskRestrictionService#addBySystem",
      "规则18 | 锁 app.crm.risk.internal.RiskRestrictionService#insertLocked（restriction）→ 插 app.crm.risk.internal.RiskRestrictionService#insertLocked",
      "规则18 | 锁 app.crm.rebate.internal.CommissionWithdrawalRepo#lockPendingByCustomer（fund_tx）→ 插 app.crm.funds.internal.FundTxServiceImpl#insert",
      "规则18 | 锁 app.crm.ib.internal.IbTreeRepo#lockTops（ib_node）→ 插 app.crm.ib.internal.IbApplyHandler#insertNode",
      "规则18 | 锁 app.crm.rebate.internal.ReviewRepo#lockOpenBindings（ib_plan_binding）→ 插 app.crm.rebate.internal.NewIbQuotaService#activate",
      "规则18 | 锁 app.crm.ib.internal.IbApplyRepo#lockAccountsNow（account_attr_log）→ 插 app.crm.ib.internal.AccountAttrService#reassignAt",
      "规则18 | 锁 app.crm.rebate.internal.ReviewRepo#lockAllChainVersions（chain_quota_version）→ 插 app.crm.rebate.internal.MoveQuotaService#activate",
      "规则18 | 锁 app.crm.rebate.internal.ReviewRepo#lockOpenBindings（ib_plan_binding）→ 插 app.crm.rebate.internal.ReviewRepo#switchBindings",
      "规则18 | 锁 app.crm.rebate.internal.ReviewRepo#lockBindingsOfPlan（ib_plan_binding）→ 插 app.crm.rebate.internal.ReviewRepo#switchBindings");

  static final Map<String, String> ENTRIES = Map.ofEntries(
      Map.entry("规则18 | 锁 app.crm.funds.withdraw.WithdrawalRepo#lockMakeupCredits（wallet_ledger）→ 插 app.crm.funds.internal.WalletOpsImpl#ledger", "#1 待定"),
      Map.entry("规则18 | 锁 app.crm.admin.auth.StaffAuthRepo#lockActiveSuperAdmins（staff）→ 插 app.crm.admin.auth.StaffAuthRepo#insertStaff", "#2 低风险"),
      Map.entry("规则18 | 锁 app.crm.alert.internal.AlertRecipientRepo#lockCategory（alert_recipient）→ 插 app.crm.alert.internal.AlertRecipientRepo#doInsert", "#3 低风险"),
      Map.entry("规则18 | 锁 app.crm.ib.internal.ReviewScopeService#overlapping（review_scope）→ 插 app.crm.ib.internal.ReviewScopeService#insert", "#5 低风险·闸门兜底"),
      Map.entry("规则18 | 锁 app.crm.approval.internal.ApprovalRepo#activeSuspendsForUpdate（approval_suspend）→ 插 app.crm.approval.internal.ApprovalRepo#insertSuspend", "#6 低风险"),
      Map.entry("规则18 | 锁 app.crm.rebate.internal.CommissionWithdrawalRepo#lockPendingByCustomer（fund_tx）→ 插 app.crm.funds.internal.FundTxServiceImpl#insert", "#10 待定"),
      Map.entry("规则18 | 锁 app.crm.ib.internal.IbTreeRepo#lockTops（ib_node）→ 插 app.crm.ib.internal.IbApplyHandler#insertNode", "#11 低风险"),
      Map.entry("规则18 | 锁 app.crm.rebate.internal.ReviewRepo#lockOpenBindings（ib_plan_binding）→ 插 app.crm.rebate.internal.NewIbQuotaService#activate", "#12 低风险·闸门兜底"),
      Map.entry("规则18 | 锁 app.crm.ib.internal.IbApplyRepo#lockAccountsNow（account_attr_log）→ 插 app.crm.ib.internal.AccountAttrService#reassignAt", "#13 低风险·闸门兜底"),
      Map.entry("规则18 | 锁 app.crm.rebate.internal.ReviewRepo#lockAllChainVersions（chain_quota_version）→ 插 app.crm.rebate.internal.MoveQuotaService#activate", "#14 低风险·闸门兜底"),
      Map.entry("规则18 | 锁 app.crm.rebate.internal.ReviewRepo#lockOpenBindings（ib_plan_binding）→ 插 app.crm.rebate.internal.ReviewRepo#switchBindings", "#15 低风险·闸门兜底"),
      Map.entry("规则18 | 锁 app.crm.rebate.internal.ReviewRepo#lockBindingsOfPlan（ib_plan_binding）→ 插 app.crm.rebate.internal.ReviewRepo#switchBindings", "#16 低风险·闸门兜底"));

  private static final Pattern KEY = Pattern.compile("（键：(规则18 \\| [^）]*）[^）]*)）$");

  /** 一条规则 18 报错里的键 */
  static String key(String message) {
    Matcher m = KEY.matcher(message);
    if (!m.find()) throw new IllegalArgumentException("规则 18 报错里没有键：" + message);
    return m.group(1);
  }

  /** 对照存量名单：新增的命中、已经不再命中的登记、分类写错的登记，各报一条（空 = 没问题） */
  static List<String> problems(List<String> gapInsert, Map<String, String> entries) {
    List<String> out = new ArrayList<>();
    Set<String> hit = new TreeSet<>();
    for (String m : gapInsert) {
      String k = key(m);
      hit.add(k);
      if (!entries.containsKey(k)) out.add("规则 18 新增命中（不在存量名单里，只减不增，按报错里的改法改，不许往名单里加）：" + m);
    }
    for (Map.Entry<String, String> e : new java.util.TreeMap<>(entries).entrySet()) {
      if (!hit.contains(e.getKey())) out.add("规则 18 存量名单里的「" + e.getKey() + "」已经不再命中：修掉一处要同时从 GapInsertBaseline 删掉这一条");
      if (e.getValue() == null || !KIND.matcher(e.getValue()).matches()) {
        out.add("规则 18 存量名单里的「" + e.getKey() + "」分类「" + e.getValue() + "」不是 \"#编号 真问题 / 待定 / 低风险 / 低风险·闸门兜底\"");
      }
    }
    return out;
  }
}
