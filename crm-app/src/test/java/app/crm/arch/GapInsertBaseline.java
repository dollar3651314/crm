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
 */
final class GapInsertBaseline {
  private GapInsertBaseline() {}

  /** 冻结时的条数：只减不增 */
  static final int FROZEN = 16;

  static final Pattern KIND = Pattern.compile("#(\\d+) (真问题|待定|低风险)");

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
      Map.entry("规则18 | 锁 app.crm.funds.withdraw.WithdrawalRepo#lockMakeupCredits（wallet_ledger）→ 插 app.crm.funds.internal.WalletOpsImpl#ledger", "#1 真问题"),
      Map.entry("规则18 | 锁 app.crm.admin.auth.StaffAuthRepo#lockActiveSuperAdmins（staff）→ 插 app.crm.admin.auth.StaffAuthRepo#insertStaff", "#2 低风险"),
      Map.entry("规则18 | 锁 app.crm.alert.internal.AlertRecipientRepo#lockCategory（alert_recipient）→ 插 app.crm.alert.internal.AlertRecipientRepo#doInsert", "#3 低风险"),
      Map.entry("规则18 | 锁 app.crm.funds.withdraw.WithdrawalSuspendRepo#lockActive（payout_suspend）→ 插 app.crm.funds.withdraw.WithdrawalSuspendRepo#add", "#4 待定"),
      Map.entry("规则18 | 锁 app.crm.ib.internal.ReviewScopeService#overlapping（review_scope）→ 插 app.crm.ib.internal.ReviewScopeService#insert", "#5 真问题"),
      Map.entry("规则18 | 锁 app.crm.approval.internal.ApprovalRepo#activeSuspendsForUpdate（approval_suspend）→ 插 app.crm.approval.internal.ApprovalRepo#insertSuspend", "#6 待定"),
      Map.entry("规则18 | 锁 app.crm.funds.withdraw.WithdrawalSuspendRepo#lockActive（payout_suspend）→ 插 app.crm.funds.withdraw.WithdrawalSuspendRepo#addReversalIfAbsent", "#7 待定"),
      Map.entry("规则18 | 锁 app.crm.risk.internal.RiskRestrictionService#addBySystem（restriction）→ 插 app.crm.risk.internal.RiskRestrictionService#addBySystem", "#8 真问题"),
      Map.entry("规则18 | 锁 app.crm.risk.internal.RiskRestrictionService#insertLocked（restriction）→ 插 app.crm.risk.internal.RiskRestrictionService#insertLocked", "#9 真问题"),
      Map.entry("规则18 | 锁 app.crm.rebate.internal.CommissionWithdrawalRepo#lockPendingByCustomer（fund_tx）→ 插 app.crm.funds.internal.FundTxServiceImpl#insert", "#10 真问题"),
      Map.entry("规则18 | 锁 app.crm.ib.internal.IbTreeRepo#lockTops（ib_node）→ 插 app.crm.ib.internal.IbApplyHandler#insertNode", "#11 待定"),
      Map.entry("规则18 | 锁 app.crm.rebate.internal.ReviewRepo#lockOpenBindings（ib_plan_binding）→ 插 app.crm.rebate.internal.NewIbQuotaService#activate", "#12 真问题"),
      Map.entry("规则18 | 锁 app.crm.ib.internal.IbApplyRepo#lockAccountsNow（account_attr_log）→ 插 app.crm.ib.internal.AccountAttrService#reassignAt", "#13 真问题"),
      Map.entry("规则18 | 锁 app.crm.rebate.internal.ReviewRepo#lockAllChainVersions（chain_quota_version）→ 插 app.crm.rebate.internal.MoveQuotaService#activate", "#14 真问题"),
      Map.entry("规则18 | 锁 app.crm.rebate.internal.ReviewRepo#lockOpenBindings（ib_plan_binding）→ 插 app.crm.rebate.internal.ReviewRepo#switchBindings", "#15 真问题"),
      Map.entry("规则18 | 锁 app.crm.rebate.internal.ReviewRepo#lockBindingsOfPlan（ib_plan_binding）→ 插 app.crm.rebate.internal.ReviewRepo#switchBindings", "#16 真问题"));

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
        out.add("规则 18 存量名单里的「" + e.getKey() + "」分类「" + e.getValue() + "」不是 \"#编号 真问题 / 待定 / 低风险\"");
      }
    }
    return out;
  }
}
