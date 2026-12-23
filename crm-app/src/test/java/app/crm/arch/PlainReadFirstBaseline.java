package app.crm.arch;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 规则 15（{@link LockOrder#R_SNAP_FIRST}）的存量名单：crm-arch-plainread#2 修掉 #1（审批操作 lockReviewer 先 peek 员工行）、#2（客户撤回先按 ref 找审批单）之后，
 * 生产代码上还剩的命中（键 = "规则15 | 读 定快照的方法 → 锁 加锁的方法"，不带行号、不带入口）。照 {@link PlainReadBaseline} 的先例（Amos 2026-12-23 定 B 方案）：
 * 只减不增——不在名单里的新命中报红；名单里已经不再命中的报红（修掉一处必须同时删登记）；条数不超过冻结时的 {@value #FROZEN} 条。
 * 值是"#编号 分类"：编号对应 PR #165 正文的命中表（#29、#30 是修掉 #1 后才露出来的审批处理器 lockSubject 里的普通读；#31、#32 是合 staging 4298ac5 带进来的 B7-5 恢复后孤儿差异：
 * 导入清单、撤限制的事务锁客户行后普通读数差异，再一路锁钱包 / 出金单 / 审批单，和 #6 同型），
 * 分类：真问题 / 待定（上线前必须处理，项目索引第 9 节"上线前必须处理（规则 15 存量）"）、低风险（上线后处理）、
 * 误报（要有两会话 SQL 并发复现证据，理由在 {@link #FALSE_POSITIVE}；留在名单里照样只减不增；#183 审查 🟡3 起现在没有误报）。
 */
final class PlainReadFirstBaseline {
  private PlainReadFirstBaseline() {}

  /** 冻结时的条数：只减不增（75 → rule15-fix 第 1 个 PR 修掉 #31、#32、#6、#7、#21、#9 和 #3 的入金冲正一处后 51 → #177 方向 B（B-1）出金审批通过后的付款改到提交后、#29 少一对，50） */
  static final int FROZEN = 50;

  static final Pattern KIND = Pattern.compile("#(\\d+) (真问题|待定|低风险|误报)");

  /**
   * 判成"误报"的编号 → 理由。只收有并发复现证据（两会话 SQL 实测）的；分类写"误报"的编号必须在这里有理由，这里的编号也必须真有"误报"登记（problems 查）。
   * #183 审查 🟡3（crm-b1-review#1）：rule15-fix 判的 6 处（#5、#11、#13、#19、#23、#28）只有代码走查、没有并发复现，改回"待定"，
   * 留在项目索引第 9 节"上线前必须处理"（走查时的理由也记在那里），现在为空。
   */
  static final Map<String, String> FALSE_POSITIVE = Map.of();

  static final Map<String, String> ENTRIES = Map.ofEntries(
      Map.entry("规则15 | 读 app.crm.admin.auth.StaffAuthRepo#byEmail → 锁 app.crm.admin.auth.StaffAuthRepo#byIdForUpdate", "#16 低风险"),
      Map.entry("规则15 | 读 app.crm.admin.auth.StaffAuthRepo#byId → 锁 app.crm.admin.auth.StaffAuthRepo#byIdForUpdate", "#17 低风险"),
      Map.entry("规则15 | 读 app.crm.admin.auth.StaffAuthRepo#ipAllow → 锁 app.crm.admin.auth.StaffAuthRepo#byIdForUpdate", "#10 真问题"),
      Map.entry("规则15 | 读 app.crm.admin.auth.StaffAuthRepo#ipAllow → 锁 app.crm.admin.auth.StaffAuthRepo#lockSuperAdminRows", "#10 真问题"),
      Map.entry("规则15 | 读 app.crm.admin.auth.StaffAuthRepo#rolePerms → 锁 app.crm.approval.internal.ApprovalRepo#claimedByForUpdate", "#18 低风险"),
      Map.entry("规则15 | 读 app.crm.admin.auth.StaffAuthRepo#staffRow → 锁 app.crm.admin.auth.StaffAuthRepo#byIdForUpdate", "#4 真问题"),
      Map.entry("规则15 | 读 app.crm.admin.auth.StaffAuthRepo#staffRow → 锁 app.crm.admin.auth.StaffAuthRepo#lockActiveSuperAdmins", "#4 真问题"),
      Map.entry("规则15 | 读 app.crm.admin.auth.StaffAuthRepo#staffRow → 锁 app.crm.admin.auth.StaffAuthRepo#roleForUpdate", "#4 真问题"),
      Map.entry("规则15 | 读 app.crm.admin.auth.StaffAuthRepo#staffRow → 锁 app.crm.admin.auth.StaffAuthRepo#rolePermsForShare", "#4 真问题"),
      Map.entry("规则15 | 读 app.crm.admin.auth.StaffAuthRepo#staffRow → 锁 app.crm.approval.internal.ApprovalRepo#claimedByForUpdate", "#4 真问题"),
      Map.entry("规则15 | 读 app.crm.admin.auth.StaffAuthRepo#ticket → 锁 app.crm.admin.auth.StaffAuthRepo#byIdForUpdate", "#19 待定"),
      Map.entry("规则15 | 读 app.crm.alert.internal.AlertRecipientRepo#byId → 锁 app.crm.alert.internal.AlertRecipientRepo#lockCategory", "#20 低风险"),
      Map.entry("规则15 | 读 app.crm.common.email.EmailOwners#staffUses → 锁 app.crm.admin.auth.StaffAuthRepo#lockActiveSuperAdmins", "#5 待定"),
      Map.entry("规则15 | 读 app.crm.common.email.EmailOwners#staffUses → 锁 app.crm.admin.auth.StaffAuthRepo#roleForUpdate", "#5 待定"),
      Map.entry("规则15 | 读 app.crm.common.email.EmailOwners#staffUses → 锁 app.crm.admin.auth.StaffAuthRepo#rolePermsForShare", "#5 待定"),
      Map.entry("规则15 | 读 app.crm.common.email.EmailOwners#staffUses → 锁 app.crm.customer.internal.CustomerRepo#clashedOnCustomerNo", "#5 待定"),
      Map.entry("规则15 | 读 app.crm.customer.internal.CustomerProfileService#assign → 锁 app.crm.customer.internal.CustomerProfileService#assign", "#22 真问题"),
      Map.entry("规则15 | 读 app.crm.customer.internal.CustomerProfileService#handover → 锁 app.crm.customer.internal.CustomerProfileService#handover", "#23 待定"),
      Map.entry("规则15 | 读 app.crm.customer.internal.CustomerRepo#addNotice → 锁 app.crm.funds.internal.WalletOpsImpl#lock", "#11 待定"),
      Map.entry("规则15 | 读 app.crm.customer.internal.CustomerRepo#addNotice → 锁 app.crm.funds.withdraw.WithdrawalSuspendRepo#lockActiveByCustomer", "#11 待定"),
      Map.entry("规则15 | 读 app.crm.customer.internal.CustomerRepo#get → 锁 app.crm.kyc.internal.KycService#resetRejectCount", "#24 低风险"),
      Map.entry("规则15 | 读 app.crm.customer.internal.MtOwnerApprovalHandler#lockSubject → 锁 app.crm.approval.internal.ApprovalRepo#activeSuspendsForUpdate", "#29 真问题"),
      Map.entry("规则15 | 读 app.crm.customer.internal.MtOwnerApprovalHandler#lockSubject → 锁 app.crm.approval.internal.ApprovalRepo#lockForUpdate", "#29 真问题"),
      Map.entry("规则15 | 读 app.crm.customer.internal.MtOwnerApprovalHandler#lockSubject → 锁 app.crm.customer.internal.MtOwnerApprovalHandler#lockSubject", "#29 真问题"),
      Map.entry("规则15 | 读 app.crm.customer.internal.MtOwnerApprovalHandler#lockSubject → 锁 app.crm.funds.internal.WalletOpsImpl#lock", "#29 真问题"),
      Map.entry("规则15 | 读 app.crm.customer.internal.MtOwnerApprovalHandler#lockSubject → 锁 app.crm.funds.withdraw.WithdrawalRepo#lockWallet", "#29 真问题"),
      Map.entry("规则15 | 读 app.crm.customer.internal.MtOwnerApprovalHandler#lockSubject → 锁 app.crm.funds.withdraw.WithdrawalSuspendRepo#lockActiveByCustomer", "#29 真问题"),
      Map.entry("规则15 | 读 app.crm.funds.internal.FundTxServiceImpl#byId → 锁 app.crm.funds.internal.WalletOpsImpl#lock", "#3 真问题"),
      Map.entry("规则15 | 读 app.crm.funds.internal.FundTxServiceImpl#byId → 锁 app.crm.funds.transfer.AccountTransferService#lock", "#3 真问题"),
      Map.entry("规则15 | 读 app.crm.funds.internal.FundTxServiceImpl#byId → 锁 app.crm.funds.withdraw.WithdrawalSuspendRepo#lockActiveByCustomer", "#3 真问题"),
      Map.entry("规则15 | 读 app.crm.funds.withdraw.WithdrawalRepo#byId → 锁 app.crm.funds.withdraw.WithdrawalRepo#lockForUpdate", "#25 真问题"),
      Map.entry("规则15 | 读 app.crm.funds.withdraw.WithdrawalRepo#byId → 锁 app.crm.funds.withdraw.WithdrawalRepo#lockMakeupCredits", "#25 真问题"),
      Map.entry("规则15 | 读 app.crm.funds.withdraw.WithdrawalRepo#byId → 锁 app.crm.funds.withdraw.WithdrawalRepo#lockWallet", "#25 真问题"),
      Map.entry("规则15 | 读 app.crm.funds.withdraw.WithdrawalRepo#byId → 锁 app.crm.funds.withdraw.WithdrawalSuspendRepo#lockActive", "#25 真问题"),
      Map.entry("规则15 | 读 app.crm.kyc.internal.KycService#lockForReview → 锁 app.crm.kyc.internal.KycService#lockCustomer", "#30 真问题"),
      Map.entry("规则15 | 读 app.crm.kyc.internal.KycService#lockForReview → 锁 app.crm.kyc.internal.KycService#lockForReview", "#30 真问题"),
      Map.entry("规则15 | 读 app.crm.kyc.internal.KycService#purgeByAdmin → 锁 app.crm.kyc.internal.KycService#lockCustomer", "#26 真问题"),
      Map.entry("规则15 | 读 app.crm.payment.deposit.PayoutCallbacksImpl#since → 锁 app.crm.funds.internal.WalletOpsImpl#lock", "#12 真问题"),
      Map.entry("规则15 | 读 app.crm.payment.deposit.PayoutCallbacksImpl#since → 锁 app.crm.funds.withdraw.WithdrawalSuspendRepo#lockActiveByCustomer", "#12 真问题"),
      Map.entry("规则15 | 读 app.crm.payment.deposit.TopUpCallbackService#bookedFund → 锁 app.crm.customer.internal.CustomerRepo#lockForUpdate", "#8 真问题"),
      Map.entry("规则15 | 读 app.crm.payment.deposit.TopUpCallbackService#bookedFund → 锁 app.crm.funds.internal.WalletOpsImpl#lock", "#8 真问题"),
      Map.entry("规则15 | 读 app.crm.payment.deposit.TopUpCallbackService#bookedFund → 锁 app.crm.funds.withdraw.WithdrawalSuspendRepo#lockActiveByCustomer", "#8 真问题"),
      Map.entry("规则15 | 读 app.crm.rebate.internal.CommissionCalcService#lockCustomers → 锁 app.crm.rebate.internal.CommissionCalcService#lockCustomers", "#13 待定"),
      Map.entry("规则15 | 读 app.crm.rebate.internal.CommissionCalcService#lockCustomers → 锁 app.crm.rebate.internal.CommissionCalcService#settleDay", "#13 待定"),
      Map.entry("规则15 | 读 app.crm.rebate.internal.SettlementService#settleIbInTx → 锁 app.crm.funds.internal.WalletOpsImpl#lock", "#14 真问题"),
      Map.entry("规则15 | 读 app.crm.rebate.internal.SettlementService#settleIbInTx → 锁 app.crm.funds.withdraw.WithdrawalSuspendRepo#lockActiveByCustomer", "#14 真问题"),
      Map.entry("规则15 | 读 app.crm.recon.internal.ReconDiffRepo#openDiff → 锁 app.crm.funds.internal.WalletOpsImpl#lock", "#15 真问题"),
      Map.entry("规则15 | 读 app.crm.recon.internal.ReconDiffRepo#openDiff → 锁 app.crm.funds.withdraw.WithdrawalSuspendRepo#lockActiveByCustomer", "#15 真问题"),
      Map.entry("规则15 | 读 app.crm.risk.internal.RiskRestrictionService#active → 锁 app.crm.funds.withdraw.WithdrawalSuspendRepo#lockActive", "#27 真问题"),
      Map.entry("规则15 | 读 app.crm.tradeacct.internal.MtOpenService#accountsInUse → 锁 app.crm.tradeacct.internal.LoginPoolRepo#claimReserved", "#28 待定"));

  private static final Pattern KEY = Pattern.compile("（键：(规则15 \\| [^）]*)）$");

  /** 一条规则 15 报错里的键 */
  static String key(String message) {
    Matcher m = KEY.matcher(message);
    if (!m.find()) throw new IllegalArgumentException("规则 15 报错里没有键：" + message);
    return m.group(1);
  }

  /** 对照存量名单：新增的命中、已经不再命中的登记、分类写错的登记，各报一条（空 = 没问题） */
  static List<String> problems(List<String> snapFirst, Map<String, String> entries) {
    return problems(snapFirst, entries, FALSE_POSITIVE);
  }

  static List<String> problems(List<String> snapFirst, Map<String, String> entries, Map<String, String> falsePositive) {
    List<String> out = new ArrayList<>();
    Set<String> hit = new TreeSet<>();
    for (String m : snapFirst) {
      String k = key(m);
      hit.add(k);
      if (!entries.containsKey(k)) out.add("规则 15 新增命中（不在存量名单里，只减不增，按报错里的改法改，不许往名单里加）：" + m);
    }
    for (Map.Entry<String, String> e : new java.util.TreeMap<>(entries).entrySet()) {
      if (!hit.contains(e.getKey())) out.add("规则 15 存量名单里的「" + e.getKey() + "」已经不再命中：修掉一处要同时从 PlainReadFirstBaseline 删掉这一条");
      Matcher m = e.getValue() == null ? null : KIND.matcher(e.getValue());
      if (m == null || !m.matches()) {
        out.add("规则 15 存量名单里的「" + e.getKey() + "」分类「" + e.getValue() + "」不是 \"#编号 真问题 / 待定 / 低风险 / 误报\"");
      } else if (m.group(2).equals("误报") && !falsePositive.containsKey(m.group(1))) {
        out.add("规则 15 存量名单里的「" + e.getKey() + "」判了误报，但 FALSE_POSITIVE 里没有 #" + m.group(1) + " 的理由");
      }
    }
    return out;
  }

  /** FALSE_POSITIVE 里每个编号在名单里都还有"误报"登记（修掉了要把理由一起删） */
  static List<String> staleReasons(Map<String, String> entries) {
    return staleReasons(entries, FALSE_POSITIVE);
  }

  static List<String> staleReasons(Map<String, String> entries, Map<String, String> falsePositive) {
    List<String> out = new ArrayList<>();
    for (String n : new TreeSet<>(falsePositive.keySet())) {
      if (entries.values().stream().noneMatch(v -> v.equals("#" + n + " 误报"))) {
        out.add("规则 15 FALSE_POSITIVE 里的 #" + n + " 在存量名单里没有\"误报\"登记：修掉了就把理由一起删");
      }
    }
    return out;
  }
}
