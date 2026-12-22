package app.crm.arch;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@link LeftoverRowsGuard} 的存量名单：类名（完整类名）→ 表名 / {@link LeftoverRowsGuard#ACTIVE_KEY} → 这个类最多还能留几行。
 * <b>只许变短</b>：删条目、调小行数可以，加条目、调大不行（{@link LeftoverRowsGuardTest} 核条目数和总行数不超过冻结时的数）。
 *
 * <p>冻结自 PR #145 第 1 步只报告模式的 CI 全量（run 51024014846，staging 0fd9e8a，196 个测试类里 107 个留行）；
 * 量完到冻结之间 #135 合进 staging、给 ListRangeDbTest、ListRangeParamsTest 加了用例，这两个类按 PR #145 第 2 步 CI 的实测改过一次
 * （customer 11 → 15、staff 7 → 16；staff 1 → 2），之后只许变短。
 * {@code FundListPermTest}（#131 新加，一个类留 261 张待审批出金）没进名单，直接加了清理（主会话 12-22 定）。
 * 留进行中资金单的 23 个类（{@code ACTIVE}）超过 10 个，按主会话定先进名单、排进项目索引待统一修复清单，逐个加清理后删条目。
 * 名单里某一项这次一行都没留（"不再命中"）也让这个类红：删掉那一项（{@link LeftoverRowsGuard#problems}）。
 */
final class LeftoverRowsBaseline {
  private LeftoverRowsBaseline() {}

  private static final String ACTIVE = LeftoverRowsGuard.ACTIVE_KEY;

  /** 冻结时的条目数、总行数（只许变小，LeftoverRowsGuardTest 核） */
  static final int FROZEN_ENTRIES = 106;
  static final int FROZEN_TOTAL = 4152;

  static final Map<String, Map<String, Integer>> ROWS = Map.ofEntries(
      e("app.crm.admin.auth.AdminDepositSwitchHttpTest", "staff", 2),
      e("app.crm.admin.auth.AdminKycTest", "customer", 53, "staff", 62),
      e("app.crm.admin.auth.AdminLoginTest", "staff", 20),
      e("app.crm.admin.auth.AdminMtPagesTest", "staff", 11),
      e("app.crm.admin.auth.AdminSessionCheckTest", "staff", 4),
      e("app.crm.admin.auth.AlertMailFailsTest", "staff", 1),
      e("app.crm.admin.auth.AlertRecipientTest", "staff", 16),
      e("app.crm.admin.auth.ApprovalCenterTest", "staff", 53),
      e("app.crm.admin.auth.ApprovalConcurrencyTest", "staff", 42),
      e("app.crm.admin.auth.ApproveTxTimeoutTest", "staff", 2),
      e("app.crm.admin.auth.AuditCategoriesTest", "customer", 3, "staff", 5, "fund_tx", 1, ACTIVE, 1),
      e("app.crm.admin.auth.AuditOptionsPlanTest", "staff", 1),
      e("app.crm.admin.auth.AuditPageTest", "staff", 25),
      e("app.crm.admin.auth.CustomerBlocksTest", "customer", 9, "staff", 16),
      e("app.crm.admin.auth.CustomerParentIbScopeTest", "customer", 4, "staff", 4),
      e("app.crm.admin.auth.DailyReportTest", "customer", 15, "staff", 12, "fund_tx", 2),
      e("app.crm.admin.auth.HomeTodoTest", "staff", 25),
      e("app.crm.admin.auth.IbApplyTeamScopeTest", "customer", 5, "staff", 7),
      e("app.crm.admin.auth.ListRangeDbTest", "customer", 15, "staff", 16, "fund_tx", 5, ACTIVE, 1),
      e("app.crm.admin.auth.ListRangeParamsTest", "staff", 2),
      e("app.crm.admin.auth.LockOrderConcurrencyTest", "staff", 28),
      e("app.crm.admin.auth.MailEscapeTest", "staff", 12),
      e("app.crm.admin.auth.MtOpenPauseTest", "customer", 1, "staff", 3),
      e("app.crm.admin.auth.NoticeCenterTest", "staff", 23),
      e("app.crm.admin.auth.NoticeWriteFailsTest", "staff", 2),
      e("app.crm.admin.auth.PerfBoardTest", "customer", 6, "staff", 14),
      e("app.crm.admin.auth.PermFieldGapsTest", "customer", 4, "staff", 10, "fund_tx", 6, ACTIVE, 2),
      e("app.crm.admin.auth.PresetRolesTest", "staff", 7),
      e("app.crm.admin.auth.RebatePermissionTest", "staff", 9),
      e("app.crm.admin.auth.ReconDiffPageTest", "customer", 15, "staff", 25, "fund_tx", 7, ACTIVE, 2),
      e("app.crm.admin.auth.RedisDownTest", "staff", 2),
      e("app.crm.admin.auth.Reset2faTest", "staff", 16),
      e("app.crm.admin.auth.RoleAdminTest", "staff", 30),
      e("app.crm.admin.auth.SensitiveExitScanTest", "customer", 3, "staff", 8, "fund_tx", 2, ACTIVE, 1),
      e("app.crm.admin.auth.StaffConcurrencyTest", "staff", 71),
      e("app.crm.admin.auth.StaffDataScopeTest", "staff", 9),
      e("app.crm.admin.auth.StaffPageTest", "staff", 28),
      e("app.crm.admin.auth.StaffRulesTest", "staff", 32),
      e("app.crm.admin.auth.StarRefusalAuditTest", "staff", 13),
      e("app.crm.admin.auth.TeamScopeTest", "customer", 3, "staff", 9),
      e("app.crm.admin.auth.TemplateAdminTest", "staff", 21),
      e("app.crm.admin.auth.TopUpMakeupTest", "customer", 18, "staff", 9, "fund_tx", 19),
      e("app.crm.admin.auth.TopUpPayoutReconTest", "customer", 10, "staff", 15, "fund_tx", 26, ACTIVE, 3),
      e("app.crm.admin.auth.TransferRejudgeTest", "customer", 4, "staff", 6, "fund_tx", 5),
      e("app.crm.customer.FirstDepositDbTest", "customer", 9, "fund_tx", 47),
      e("app.crm.customer.internal.CustomerNoClashTest", "customer", 10),
      e("app.crm.funds.DepositReversedDbTest", "customer", 7, "fund_tx", 8, ACTIVE, 1),
      e("app.crm.funds.FundTxDbTest", "customer", 13, "fund_tx", 17, ACTIVE, 1),
      e("app.crm.funds.WalletDebtNoticeDbTest", "customer", 2),
      e("app.crm.funds.adjustment.AdjustmentDbTest", "customer", 13, "staff", 17, "fund_tx", 13, ACTIVE, 7),
      e("app.crm.funds.contract.AccountTransferContractTest", "customer", 12, "fund_tx", 23),
      e("app.crm.funds.contract.AccountTransferDbTest", "customer", 19, "staff", 4, "fund_tx", 44, ACTIVE, 12),
      e("app.crm.funds.contract.FundsListRangeDbTest", "customer", 5, "staff", 5, "fund_tx", 30),
      e("app.crm.funds.contract.TransferReconDbTest", "customer", 11, "fund_tx", 11),
      e("app.crm.funds.contract.WalletOpsConcurrencyContractTest", "customer", 15),
      e("app.crm.funds.contract.WalletOpsContractTest", "customer", 15),
      e("app.crm.funds.contract.WalletOpsTxContractTest", "customer", 4),
      e("app.crm.funds.contract.WithdrawalB4DbTest", "customer", 8, "staff", 7, "fund_tx", 10, ACTIVE, 7),
      e("app.crm.funds.contract.WithdrawalLimiterDownTest", "customer", 1),
      e("app.crm.funds.contract.WithdrawalPayoutContractTest", "customer", 12, "staff", 12, "fund_tx", 12, ACTIVE, 6),
      e("app.crm.funds.contract.WithdrawalPayoutErrorsDbTest", "customer", 7, "staff", 7, "fund_tx", 7, ACTIVE, 1),
      e("app.crm.funds.contract.WithdrawalPayoutTg1DbTest", "customer", 5, "staff", 5, "fund_tx", 5, ACTIVE, 4),
      e("app.crm.funds.contract.WithdrawalSubmitChecksDbTest", "customer", 13, "staff", 16, "fund_tx", 23, ACTIVE, 17),
      e("app.crm.funds.contract.WithdrawalSuspendAcDbTest", "customer", 7, "staff", 7, "fund_tx", 7, ACTIVE, 2),
      e("app.crm.funds.contract.WithdrawalSuspendContractTest", "customer", 22, "staff", 24, "fund_tx", 24, ACTIVE, 17),
      e("app.crm.funds.contract.WithdrawalSuspendQdDbTest", "customer", 2, "staff", 2, "fund_tx", 2),
      e("app.crm.funds.contract.WithdrawalSuspendTg1AcDbTest", "customer", 1, "staff", 1, "fund_tx", 1, ACTIVE, 1),
      e("app.crm.funds.internal.FundsHealthSnapshotDbTest", "customer", 1, "fund_tx", 2, ACTIVE, 1),
      e("app.crm.funds.transfer.TransferDbTest", "customer", 18, "fund_tx", 22, ACTIVE, 11),
      e("app.crm.ib.contract.ReviewScopeContractTest", "customer", 414),
      e("app.crm.kyc.internal.KycFileWriteFailsTest", "customer", 1),
      e("app.crm.kyc.internal.PortalKycB2Test", "customer", 16, "staff", 2),
      e("app.crm.kyc.internal.PortalKycTest", "customer", 8, "staff", 1),
      e("app.crm.notify.StaffNoticeAddDbTest", "staff", 3),
      e("app.crm.payment.deposit.TopUpCallbackDbTest", "customer", 14, "staff", 3, "fund_tx", 11),
      e("app.crm.payment.deposit.TopUpReversalRollbackDbTest", "customer", 1, "fund_tx", 1),
      e("app.crm.portal.EmailUniqueTest", "customer", 5, "staff", 10),
      e("app.crm.portal.ExternalIdLeakContractTest", "customer", 3, "fund_tx", 5),
      e("app.crm.portal.PortalAuthB1Test", "customer", 26, "staff", 1),
      e("app.crm.portal.PortalHttpTest", "customer", 26, "staff", 1),
      e("app.crm.portal.PortalRegisterTest", "customer", 9),
      e("app.crm.portal.PortalReworkTest", "customer", 12, "staff", 1),
      e("app.crm.rebate.IbApplyConcurrencyDbTest", "customer", 139, "staff", 145),
      e("app.crm.rebate.IbMoveDbTest", "customer", 67, "staff", 42),
      e("app.crm.rebate.RebateConcurrencyDbTest", "customer", 40, "staff", 100),
      e("app.crm.rebate.RebateMainPathDbTest", "customer", 8, "staff", 4),
      e("app.crm.rebate.RebateReviewLockDbTest", "customer", 104, "staff", 102),
      e("app.crm.rebate.RebateRulesDbTest", "customer", 80, "staff", 41),
      e("app.crm.rebate.RebateSymbolGoneDbTest", "customer", 4, "staff", 2),
      e("app.crm.rebate.contract.BalanceDealAlertTest", "customer", 6),
      e("app.crm.rebate.contract.CommissionCalcContractTest", "customer", 54),
      e("app.crm.rebate.contract.CommissionCustomerLockTest", "customer", 6, "staff", 1),
      e("app.crm.rebate.contract.CommissionEdgesTest", "customer", 76),
      e("app.crm.rebate.contract.CommissionFreezeDbTest", "customer", 43, "staff", 16, "fund_tx", 42, ACTIVE, 3),
      e("app.crm.rebate.contract.CommissionMainPathTest", "customer", 12),
      e("app.crm.rebate.contract.CommissionWithdrawalDbTest", "customer", 144, "staff", 39, "fund_tx", 85, ACTIVE, 9),
      e("app.crm.rebate.contract.IbApplyMainPathTest", "customer", 54, "staff", 15),
      e("app.crm.rebate.contract.NightlyChainTest", "customer", 36, "fund_tx", 21),
      e("app.crm.rebate.contract.ReconMt5Test", "customer", 42, "fund_tx", 14),
      e("app.crm.rebate.contract.SettlementContractTest", "customer", 96, "staff", 3, "fund_tx", 98),
      e("app.crm.rebate.internal.CalcLookupsTest", "customer", 7),
      e("app.crm.recon.ReconDiffsDbTest", "customer", 4),
      e("app.crm.risk.internal.RiskRestrictionDbTest", "customer", 6, "staff", 5, "fund_tx", 2, ACTIVE, 2),
      e("app.crm.tradeacct.MtLeverageDbTest", "customer", 18),
      e("app.crm.tradeacct.MtOpenDbTest", "customer", 22),
      e("app.crm.tradeacct.MtTradeGapsDbTest", "customer", 5));

  private static Map.Entry<String, Map<String, Integer>> e(String cls, Object... kv) {
    Map<String, Integer> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], (Integer) kv[i + 1]);
    return Map.entry(cls, Map.copyOf(m));
  }
}
