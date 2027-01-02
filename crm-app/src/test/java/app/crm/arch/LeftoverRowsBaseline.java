package app.crm.arch;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@link LeftoverRowsGuard} 的存量名单：类名（完整类名）→ 表名 / {@link LeftoverRowsGuard#ACTIVE_KEY} → 这个类最多还能留几行。
 * <b>只许变短</b>：删条目、调小行数可以，加条目、调大不行（{@link LeftoverRowsGuardTest} 核条目数和总行数不超过冻结时的数）。
 *
 * <p>重新冻结自 crm-leftover-rows#2 的 CI 全量（run 51327604204，提交 d927d91 = staging b2f7219 + 本 PR）：测试类改成按名字字母序跑、
 * 库还没迁移时按 0 记（以前排第一的类不核）、加了 {@code review_scope}（#130 ②）。125 个类、总 6317 行（第一次冻结是 106 个类、4152 行；
 * 多出来的：review_scope 1432 行 / 8 个返佣类，PR #145 之后 staging 新加的 19 个类，PerfEventsDbTest 以前排第一没量到）。之后只许变短。
 * {@code FundListPermTest}（#131 新加，一个类留 261 张待审批出金）没进名单，直接加了清理（主会话 12-22 定）。
 * 之后 8 个返佣类加了 review_scope 清理（RebateTestSupport、ReviewScopeContractSupport、IbApplyTeamScopeTest 类结束删掉本类写的行），
 * 名单去掉这 8 项 review_scope（1432 行），总数改成 4885（并发类每次留的行数不一样：CI 两次 70 / 72、233 / 237、469 / 471）。
 * 合 staging 8bc3616（#172）带进来两个新类 WithdrawalNamelessContractTest、PortalNamelessWithdrawTest，留 1 客户、1 张已撤回的出金、
 * WithdrawalNamelessContractTest 另留 1 员工（本机实测；客户有钱包流水删不掉。PortalNamelessWithdrawTest 的审核员
 * 后来改成本类自建自删，#145 复审 🟡2），按实测加进名单：127 个类、4890 行（之后 LockWaitsDbTest 随 staging 改成不留客户、移出；上限常量不动，只许变小）。
 * 留进行中资金单的 27 个类（{@code ACTIVE}；CommissionFreezeDbTest 已改成用例收尾撤回 / 驳回自己的提佣单、移出）先进名单，排进项目索引待统一修复清单；客户有只增的钱包流水（wallet_ledger）的删不掉，要另想办法。
 * 名单里某一项这次一行都没留（"不再命中"）也让这个类红：删掉那一项（{@link LeftoverRowsGuard#problems}）。
 */
final class LeftoverRowsBaseline {
  private LeftoverRowsBaseline() {}

  private static final String ACTIVE = LeftoverRowsGuard.ACTIVE_KEY;

  /** 冻结时的条目数、总行数（只许变小，LeftoverRowsGuardTest 核） */
  /** 127 → 128：Amos 2026-12-24 同意第二批 3 条（新增 2 个类，IbPromoDbTest 已删），见 #145 PR 正文"第二批"一节；之后照旧只许变小 */
  /** 128 → 129：crm-transfer-child-manual#1 新类 TransferChildManualDbTest（主会话 2026-12-29 批准，依据 Amos 2026-12-24 授权） */
  /** 129 → 130：资金第 4 条新类 TransferDupPickTest（主会话 2027-01-01 批准，依据 Amos 2026-12-24 授权：复核通过结算写只增表 wallet_ledger，全类共用 1 个客户） */
  /** 130 → 131：crm-batch-b#1 资金 1 / 通知 1 第二步新类 NoticeInTxRebateDbTest（主会话 2027-01-01 依 Amos 2026-12-24 授权批准） */
  /** 131 → 132：crm-batch-b#6（遗留 B7-4 ①）新类 TransferChildRestoreDbTest（主会话 2027-01-01 依 Amos 2026-12-24 授权批准：钱包动账写只增表 wallet_ledger，全类共用 1 个客户） */
  /** 132 → 133：B7-5 ② 新类 RestoreOrphanDealTest（真扣一次钱，客户有只增的钱包流水删不掉；主会话依 Amos 12-24 授权批准） */
  static final int FROZEN_ENTRIES = 133;
  /** 4890 → 4926：Amos 2026-12-24 同意 6 个类的初次量值（名单合计 4885 → 4926，+41 行，见 #145 PR 正文"初次量值"一节）；之后照旧只许变小 */
  static final int FROZEN_TOTAL = 4887; // #145 复审 🟡A：收紧到冻结文件合计（4926 → 4843），检查要求正好相等；#200 Amos 2026-12-24 批准 5 项调高（+18 → 4861）；crm-transfer-child-manual#1 主会话批准 +8（→ 4869）；crm-a-batch#2 主会话批准 +3（→ 4872）；crm-batch-b#1 #337 复审 🟡1 主会话批准 TransferChildManualDbTest customer +1（#340，→ 4873）；资金第 4 条 TransferDupPickTest customer +1 主会话批准（#342，→ 4874）；crm-batch-b#1 通知第二步主会话 2027-01-01 依 Amos 12-24 授权批准新类 NoticeInTxRebateDbTest customer 5（→ 4879）；crm-batch-b#6 主会话 2027-01-01 依 Amos 12-24 授权批准新类 TransferChildRestoreDbTest customer 1（→ 4880）；B7-5 ② 主会话依 Amos 12-24 授权批准新类 RestoreOrphanDealTest customer 1（→ 4881）；crm-ops#2 主会话 2027-01-02 依 Amos 12-24 授权批准 CommissionMainPathTest customer 12 → 18（加补算用例，→ 4887）

  static final Map<String, Map<String, Integer>> ROWS = Map.ofEntries(
      e("app.crm.admin.auth.AdminDepositSwitchHttpTest", "staff", 2),
      e("app.crm.admin.auth.AdminKycTest", "customer", 53, "staff", 62),
      e("app.crm.admin.auth.AdminLoginTest", "staff", 20),
      e("app.crm.admin.auth.AdminMtPagesTest", "staff", 11),
      e("app.crm.admin.auth.AdminSessionCheckTest", "staff", 4),
      e("app.crm.admin.auth.AlertMailFailsTest", "staff", 1),
      e("app.crm.admin.auth.AlertRecipientTest", "staff", 16),
      e("app.crm.admin.auth.ApprovalCenterTest", "staff", 54),
      e("app.crm.admin.auth.ApprovalConcurrencyTest", "staff", 42),
      e("app.crm.admin.auth.ApprovalSnapshotGateTest", "staff", 6),
      e("app.crm.admin.auth.ApproveTxTimeoutTest", "staff", 2),
      e("app.crm.admin.auth.AuditCategoriesTest", "customer", 3, "staff", 5, "fund_tx", 1, ACTIVE, 1),
      e("app.crm.admin.auth.AuditOptionsPlanTest", "staff", 1),
      e("app.crm.admin.auth.AuditPageTest", "staff", 25),
      e("app.crm.admin.auth.CustomerActionsTest", "customer", 12, "staff", 15),
      e("app.crm.admin.auth.CustomerBlocksTest", "customer", 8, "staff", 16),
      e("app.crm.admin.auth.CustomerParentIbScopeTest", "customer", 4, "staff", 4),
      e("app.crm.admin.auth.CustomerTransfersTest", "customer", 11, "staff", 18),
      e("app.crm.admin.auth.DailyReportTest", "customer", 15, "staff", 12, "fund_tx", 2),
      e("app.crm.admin.auth.HomeTodoTest", "staff", 25),
      e("app.crm.admin.auth.IbApplyTeamScopeTest", "customer", 5, "staff", 7),
      e("app.crm.admin.auth.ListRangeDbTest", "customer", 30, "staff", 20, "fund_tx", 5, ACTIVE, 1),
      e("app.crm.admin.auth.ListRangeParamsTest", "staff", 2),
      e("app.crm.admin.auth.LockOrderConcurrencyTest", "staff", 28),
      e("app.crm.admin.auth.MailEscapeTest", "staff", 12),
      e("app.crm.admin.auth.MtOpenPauseTest", "customer", 1, "staff", 3),
      e("app.crm.admin.auth.NoticeCenterTest", "staff", 23),
      e("app.crm.admin.auth.NoticeWriteFailsTest", "staff", 2),
      e("app.crm.admin.auth.NotifyGapsTest", "customer", 19, "staff", 25, "fund_tx", 7),
      e("app.crm.admin.auth.PerfBoardTest", "customer", 6, "staff", 14),
      e("app.crm.admin.auth.PermFieldGapsTest", "customer", 4, "staff", 10, "fund_tx", 6, ACTIVE, 2),
      e("app.crm.admin.auth.PresetRolesTest", "staff", 7),
      e("app.crm.admin.auth.RebatePermissionTest", "staff", 9),
      e("app.crm.admin.auth.ReconDiffPageTest", "customer", 15, "staff", 25, "fund_tx", 7, ACTIVE, 2),
      e("app.crm.admin.auth.RedisDownTest", "staff", 2),
      e("app.crm.admin.auth.Reset2faTest", "staff", 16),
      e("app.crm.admin.auth.RestoreCheckTest", "customer", 19, "staff", 19, "fund_tx", 21),
      e("app.crm.admin.auth.RestoreGateAdminHttpTest", "customer", 1, "staff", 1),
      e("app.crm.admin.auth.RestoreOrphanDealTest", "customer", 1),
      e("app.crm.admin.auth.RestoreOrphanTest", "customer", 19, "staff", 50, "fund_tx", 22, ACTIVE, 3),
      e("app.crm.admin.auth.RestoreStateTest", "staff", 2),
      e("app.crm.admin.auth.RoleAdminTest", "staff", 30),
      e("app.crm.admin.auth.SensitiveExitScanTest", "customer", 3, "staff", 8, "fund_tx", 2, ACTIVE, 1),
      e("app.crm.admin.auth.StaffConcurrencyTest", "staff", 71),
      e("app.crm.admin.auth.StaffDataScopeTest", "staff", 9),
      e("app.crm.admin.auth.StaffPageTest", "staff", 28),
      e("app.crm.admin.auth.StaffRulesTest", "staff", 32),
      e("app.crm.admin.auth.StarRefusalAuditTest", "staff", 13),
      e("app.crm.admin.auth.TeamScopeTest", "customer", 3, "staff", 9),
      e("app.crm.admin.auth.TemplateAdminTest", "staff", 21),
      // 初次量值（Amos 2026-12-24 同意，#145 PR 正文"第二批"一节）：只增表删不掉，能删的类结束已删；数取 CI 全量的 leftover-rows.tsv
      e("app.crm.admin.auth.TopUpMakeupTest", "customer", 21, "staff", 1),
      // 初次量值（Amos 2026-12-24 同意，#145 PR 正文"初次量值"一节）：只增表删不掉 + 断言要独立数据，已共用到最少；数取 CI 全量的 leftover-rows.tsv
      e("app.crm.admin.auth.TopUpPayoutReconTest", "customer", 11, "staff", 16, "fund_tx", 33, ACTIVE, 3),
      // 资金第 4 条（主会话 2027-01-01 批准，依据 Amos 2026-12-24 授权）：复核通过结算写只增的 wallet_ledger，全类共用的 1 个客户删不掉
      e("app.crm.admin.auth.TransferDupPickTest", "customer", 1),
      e("app.crm.admin.auth.TransferRejudgeTest", "customer", 4, "staff", 6, "fund_tx", 5),
      e("app.crm.customer.FirstDepositDbTest", "customer", 9, "fund_tx", 47),
      e("app.crm.customer.internal.CustomerNoClashTest", "customer", 10),
      e("app.crm.funds.DepositReversedDbTest", "customer", 7, "fund_tx", 8, ACTIVE, 1),
      e("app.crm.funds.FundTxDbTest", "customer", 13, "fund_tx", 17, ACTIVE, 1),
      e("app.crm.funds.WalletDebtNoticeDbTest", "customer", 2),
      e("app.crm.funds.adjustment.AdjustmentDbTest", "customer", 15, "staff", 19, "fund_tx", 15, ACTIVE, 8),
      e("app.crm.funds.contract.AccountTransferContractTest", "customer", 12, "fund_tx", 23),
      // 初次量值（Amos 2026-12-24 同意，#145 PR 正文"第二批"一节）：只增表删不掉，能删的类结束已删；数取 CI 全量的 leftover-rows.tsv
      e("app.crm.funds.contract.AccountTransferRule15DbTest", "customer", 1),
      e("app.crm.funds.contract.AccountTransferDbTest", "customer", 20, "staff", 4, "fund_tx", 47, ACTIVE, 14),
      e("app.crm.funds.contract.FundsListRangeDbTest", "customer", 5, "staff", 5, "fund_tx", 30),
      e("app.crm.funds.contract.RestoreConfirmDbTest", "customer", 17, "staff", 38, "fund_tx", 21),
      e("app.crm.funds.contract.RestoreGateTransferDbTest", "customer", 8, "staff", 3, "fund_tx", 17, ACTIVE, 7),
      e("app.crm.funds.contract.RestoreGateWithdrawDbTest", "customer", 15, "staff", 16, "fund_tx", 17, ACTIVE, 15),
      // crm-transfer-child-manual#1 新类（主会话 2026-12-29 批准，依据 Amos 2026-12-24 授权，PR 正文"名单调高"一节）：8 个场景各一个客户；
      // crm-batch-b#1 #337 复审 🟡1 加了"按轮复查待人工子单"一个场景（主会话批准 8 → 9，#340 正文"名单调高"一节），
      // 钱包流水只增删不掉；资金单、员工类结束已删（TestRows.CleanupAfterClass），进行中 0 张
      e("app.crm.funds.contract.TransferChildManualDbTest", "customer", 9),
      // 初次量值（Amos 2026-12-24 同意，#145 PR 正文"初次量值"一节）：只增表删不掉 + 断言要独立数据，已共用到最少；数取 CI 全量的 leftover-rows.tsv
      e("app.crm.funds.contract.TransferReconDbTest", "customer", 12, "fund_tx", 12),
      // 初次量值（Amos 2026-12-24 同意，#145 PR 正文"初次量值"一节）：只增表删不掉 + 断言要独立数据，已共用到最少；数取 CI 全量的 leftover-rows.tsv
      e("app.crm.funds.contract.WalletClawConcurrencyDbTest", "customer", 5),
      e("app.crm.funds.contract.WalletOpsConcurrencyContractTest", "customer", 15),
      e("app.crm.funds.contract.WalletOpsContractTest", "customer", 15),
      e("app.crm.funds.contract.WalletOpsTxContractTest", "customer", 4),
      e("app.crm.funds.contract.WithdrawalB4DbTest", "customer", 8, "staff", 7, "fund_tx", 10, ACTIVE, 7),
      e("app.crm.funds.contract.WithdrawalLimiterDownTest", "customer", 1),
      e("app.crm.funds.contract.WithdrawalN13DbTest", "customer", 27, "staff", 12, "fund_tx", 27, ACTIVE, 24),
      e("app.crm.funds.contract.WithdrawalNamelessContractTest", "customer", 1, "staff", 1, "fund_tx", 1),
      e("app.crm.funds.contract.WithdrawalPayoutContractTest", "customer", 12, "staff", 12, "fund_tx", 12, ACTIVE, 6),
      e("app.crm.funds.contract.WithdrawalPayoutErrorsDbTest", "customer", 7, "staff", 7, "fund_tx", 7, ACTIVE, 1),
      e("app.crm.funds.contract.WithdrawalPayoutTg1DbTest", "customer", 5, "staff", 5, "fund_tx", 5, ACTIVE, 4),
      e("app.crm.funds.contract.WithdrawalSubmitChecksDbTest", "customer", 18, "staff", 16, "fund_tx", 25, ACTIVE, 19),
      e("app.crm.funds.contract.WithdrawalSuspendAcDbTest", "customer", 7, "staff", 7, "fund_tx", 7, ACTIVE, 2),
      e("app.crm.funds.contract.WithdrawalSuspendContractTest", "customer", 23, "staff", 24, "fund_tx", 25, ACTIVE, 17),
      // 初次量值（Amos 2026-12-24 同意，#145 PR 正文"初次量值"一节）：只增表删不掉 + 断言要独立数据，已共用到最少；数取 CI 全量的 leftover-rows.tsv
      e("app.crm.funds.contract.WithdrawalSuspendQdDbTest", "customer", 7, "staff", 5, "fund_tx", 13), // Amos 2026-12-24 批准（#200）：员工 4→5、资金单 10→13
      e("app.crm.funds.contract.WithdrawalSuspendTg1AcDbTest", "customer", 1, "staff", 1, "fund_tx", 1, ACTIVE, 1),
      e("app.crm.funds.internal.FundsHealthSnapshotDbTest", "customer", 1, "fund_tx", 2, ACTIVE, 1),
      e("app.crm.funds.transfer.TransferChildRestoreDbTest", "customer", 1),
      e("app.crm.funds.transfer.TransferDbTest", "customer", 19, "fund_tx", 24, ACTIVE, 11),
      e("app.crm.ib.contract.ReviewScopeContractTest", "customer", 414),
      e("app.crm.kyc.internal.KycFileWriteFailsTest", "customer", 1),
      e("app.crm.kyc.internal.PortalKycB2Test", "customer", 16, "staff", 2),
      e("app.crm.kyc.internal.PortalKycTest", "customer", 8, "staff", 1),
      e("app.crm.notify.StaffNoticeAddDbTest", "staff", 3),
      e("app.crm.payment.deposit.TopUpCallbackDbTest", "customer", 14, "staff", 3, "fund_tx", 11),
      e("app.crm.payment.deposit.TopUpReversalRollbackDbTest", "customer", 1, "fund_tx", 1),
      e("app.crm.portal.EmailUniqueTest", "customer", 5, "staff", 10),
      e("app.crm.portal.ExternalIdLeakContractTest", "customer", 3, "fund_tx", 6),
      e("app.crm.portal.PortalAuthB1Test", "customer", 26, "staff", 1),
      e("app.crm.portal.PortalHttpTest", "customer", 26, "staff", 1),
      e("app.crm.portal.PortalListRangeParamsTest", "customer", 1),
      e("app.crm.portal.PortalNamelessWithdrawTest", "customer", 1, "fund_tx", 1),
      e("app.crm.portal.PortalRegisterTest", "customer", 9),
      e("app.crm.portal.PortalReworkTest", "customer", 12, "staff", 1),
      e("app.crm.portal.PortalWithdrawEmailHoldTest", "customer", 1),
      e("app.crm.portal.RestoreGatePortalHttpTest", "customer", 1),
      // 初次量值（Amos 2026-12-24 同意，#145 PR 正文"初次量值"一节）：只增表删不掉 + 断言要独立数据，已共用到最少；数取 CI 全量的 leftover-rows.tsv
      e("app.crm.rebate.IbApplyConcurrencyDbTest", "customer", 146, "staff", 149),
      e("app.crm.rebate.IbMoveDbTest", "customer", 71, "staff", 47),
      e("app.crm.rebate.RebateConcurrencyDbTest", "customer", 40, "staff", 100),
      e("app.crm.rebate.RebateMainPathDbTest", "customer", 8, "staff", 4),
      e("app.crm.rebate.RebateReviewLockDbTest", "customer", 104, "staff", 102),
      e("app.crm.rebate.RebateRulesDbTest", "customer", 88, "staff", 47),
      e("app.crm.rebate.RebateSymbolGoneDbTest", "customer", 4, "staff", 2),
      e("app.crm.rebate.contract.BalanceDealAlertTest", "customer", 6),
      e("app.crm.rebate.contract.CommissionCalcContractTest", "customer", 54),
      e("app.crm.rebate.contract.CommissionCustomerLockTest", "customer", 6, "staff", 1),
      e("app.crm.rebate.contract.CommissionEdgesTest", "customer", 76),
      e("app.crm.rebate.contract.CommissionFreezeDbTest", "customer", 61, "staff", 22, "fund_tx", 57), // Amos 2026-12-24 批准（#200）：客户 55→61、员工 20→22、资金单 51→57
      e("app.crm.rebate.contract.CommissionMainPathTest", "customer", 18),
      // 初次量值（Amos 2026-12-24 同意，#145 PR 正文"第二批"一节）：只增表删不掉，能删的类结束已删；数取 CI 全量的 leftover-rows.tsv
      e("app.crm.rebate.contract.CommissionRule15DbTest", "customer", 4),
      e("app.crm.rebate.contract.CommissionWithdrawalDbTest", "customer", 156, "staff", 44, "fund_tx", 94, ACTIVE, 9),
      e("app.crm.rebate.contract.IbApplyMainPathTest", "customer", 68, "staff", 21),
      // 主会话 2027-01-01 依 Amos 2026-12-24 授权批准（crm-batch-b#1 通知第二步）：三条路共用一套 World，World 的 chain_quota、算佣的 perf_event 只增，客户删不掉
      e("app.crm.rebate.contract.NoticeInTxRebateDbTest", "customer", 5),
      e("app.crm.rebate.contract.NightlyChainTest", "customer", 42, "fund_tx", 76),
      e("app.crm.rebate.contract.ReconMt5Test", "customer", 42, "fund_tx", 14),
      e("app.crm.rebate.contract.RestoreGateCommissionDbTest", "customer", 18, "staff", 6, "fund_tx", 11, ACTIVE, 1),
      e("app.crm.rebate.contract.SettlementContractTest", "customer", 83),
      e("app.crm.rebate.internal.CalcLookupsTest", "customer", 7),
      e("app.crm.recon.ReconDiffsDbTest", "customer", 4),
      e("app.crm.risk.internal.RiskRestrictionDbTest", "customer", 7, "staff", 5, "fund_tx", 2, ACTIVE, 2),
      e("app.crm.sales.PerfEventsDbTest", "customer", 3),
      e("app.crm.tradeacct.MtLeverageDbTest", "customer", 19),
      // 初次量值（Amos 2026-12-24 同意，#145 PR 正文"初次量值"一节）：只增表删不掉 + 断言要独立数据，已共用到最少；数取 CI 全量的 leftover-rows.tsv
      e("app.crm.tradeacct.MtOpenDbTest", "customer", 25),
      e("app.crm.tradeacct.MtTradeGapsDbTest", "customer", 5));

  private static Map.Entry<String, Map<String, Integer>> e(String cls, Object... kv) {
    Map<String, Integer> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], (Integer) kv[i + 1]);
    return Map.entry(cls, Map.copyOf(m));
  }
}
