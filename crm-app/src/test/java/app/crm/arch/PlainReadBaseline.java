package app.crm.arch;

import java.util.Map;
import java.util.Set;

/**
 * 加锁前后普通读（{@link LockOrder} 规则 8～10）的<b>存量名单</b>：staging 9443546 上已有的违反，Amos 2026-12-19 定"检查先上线，存量冻结，
 * 第 8 批后的优化列表处理阶段再修"。规则 12：只减不增——不在名单里的新违反照报；名单里不再命中的条目要删掉；不许往名单里加新条目。
 * 外包 B4-3 第 1 轮的 AdjustmentApprovalHandler 不在 staging 上，不进名单，合进来时必须按规则 8～10 改好。
 *
 * <p>键：规则 + 锁 / 读所在的方法（类的二进制名#方法名），不带行号、不带入口（调用链按状态记忆，同一段链算在哪个入口名下会随别处加代码变）。
 * 值：原因分类，{@link #KINDS} 之一。每条上面的注释写这一条读了什么、首先从哪个入口走到（初判，代码走查，没逐条实测并发）。
 * 只读不可变字段的条目修的时候可以改登记到 {@code LockOrder.PLAIN_READ_OK}（核对过以后），不是一律要改代码。
 */
final class PlainReadBaseline {
  /** 读的是会变的字段，待修 */
  static final String REAL = "真问题待修";
  /** 只读建单后不变的字段（客户号、类型码……） */
  static final String IMMUTABLE = "只读不可变字段";
  /** 本事务刚写入的行，读到的是自己写的最新值 */
  static final String OWN_WRITE = "检查器误报：本事务刚写入的行";
  /** 读的不是加锁的那一行（按表比的误报），或加锁后已用条件写复核 */
  static final String OTHER_ROW = "检查器误报：读的不是加锁那一行或锁后已复核";

  static final Set<String> KINDS = Set.of(REAL, IMMUTABLE, OWN_WRITE, OTHER_ROW);

  static final Map<String, String> ENTRIES = Map.ofEntries(
      // lockSubject 普通读归属变更单（含 status）返回，单子不加锁（初判，代码走查；staging 9443546 上首先从 admin.auth.ApprovalAdminService#claim 走到）
      Map.entry("规则10 | app.crm.customer.internal.MtOwnerApprovalHandler#lockSubject → 读 app.crm.customer.internal.MtOwnerApprovalHandler#lockSubject（ib_owner_request）", REAL),
      // 只读登录号所属客户号（初判，代码走查；staging 9443546 上首先从 admin.auth.ApprovalAdminService#claim 走到）
      Map.entry("规则10 | app.crm.customer.internal.MtOwnerApprovalHandler#lockSubject → 读 app.crm.customer.internal.MtOwnerApprovalHandler#lockSubject（mt_account）", IMMUTABLE),
      // 只读认证单的客户号（建单后不变）（初判，代码走查；staging 9443546 上首先从 admin.auth.ApprovalAdminService#claim 走到）
      Map.entry("规则10 | app.crm.kyc.internal.KycApprovalHandler#lockSubject → 读 app.crm.kyc.internal.KycService#lockForReview（kyc_application）", IMMUTABLE),
      // lockSubject 普通读改杠杆单（含 status），单子不加锁，onApproved 用这份状态（初判，代码走查；staging 9443546 上首先从 admin.auth.ApprovalAdminService#claim 走到）
      Map.entry("规则10 | app.crm.tradeacct.internal.MtLeverageApprovalHandler#lockSubject → 读 app.crm.tradeacct.internal.MtLeverageApprovalHandler#lockSubject（mt_leverage_order）", REAL),
      // 模板 LEFT JOIN 模板创建人名字，不是锁住的那个员工（初判，代码走查；staging 9443546 上首先从 admin.auth.AdminAuthService#sendRebindCode 走到）
      Map.entry("规则8 | 锁 app.crm.admin.auth.StaffAuthRepo#byIdForUpdate（staff）→ 读 app.crm.notify.internal.TemplateRepo#current", OTHER_ROW),
      // 新建员工锁后按邮箱查重读快照（问题索引"邮箱全系统唯一"同类）（初判，代码走查；staging 9443546 上首先从 admin.auth.StaffService#create 走到）
      Map.entry("规则8 | 锁 app.crm.admin.auth.StaffAuthRepo#lockActiveSuperAdmins（staff）→ 读 app.crm.admin.auth.StaffAuthRepo#byEmail", REAL),
      // 改角色锁后普通读员工行（初判，代码走查；staging 9443546 上首先从 admin.auth.StaffService#changeRole 走到）
      Map.entry("规则8 | 锁 app.crm.admin.auth.StaffAuthRepo#lockActiveSuperAdmins（staff）→ 读 app.crm.admin.auth.StaffAuthRepo#staffRow", REAL),
      // 模板 LEFT JOIN 模板创建人名字（初判，代码走查；staging 9443546 上首先从 admin.auth.StaffService#create 走到）
      Map.entry("规则8 | 锁 app.crm.admin.auth.StaffAuthRepo#lockActiveSuperAdmins（staff）→ 读 app.crm.notify.internal.TemplateRepo#current", OTHER_ROW),
      // 锁超管行后普通读 COUNT 在职超管（"至少保留一个超管"读快照）（初判，代码走查；staging 9443546 上首先从 admin.auth.InviteService#confirm 走到）
      Map.entry("规则8 | 锁 app.crm.admin.auth.StaffAuthRepo#lockSuperAdminRows（staff）→ 读 app.crm.admin.auth.StaffAuthRepo#activeSuperAdmins", REAL),
      // 通知监听读发起人在职状态，不是锁住的审批人行（初判，代码走查；staging 9443546 上首先从 admin.auth.ApprovalAdminService#approve 走到）
      Map.entry("规则8 | 锁 app.crm.admin.auth.StaffAuthRepo#reviewerForShare（staff）→ 读 app.crm.admin.auth.StaffDirectoryImpl#active", OTHER_ROW),
      // 模板 LEFT JOIN 模板创建人名字（初判，代码走查；staging 9443546 上首先从 admin.auth.ApprovalAdminService#approve 走到）
      Map.entry("规则8 | 锁 app.crm.admin.auth.StaffAuthRepo#reviewerForShare（staff）→ 读 app.crm.notify.internal.TemplateRepo#current", OTHER_ROW),
      // 同上：新建员工锁角色后按邮箱查重读快照（初判，代码走查；staging 9443546 上首先从 admin.auth.StaffService#create 走到）
      Map.entry("规则8 | 锁 app.crm.admin.auth.StaffAuthRepo#roleForUpdate（role）→ 读 app.crm.admin.auth.StaffAuthRepo#byEmail", REAL),
      // 改角色锁角色后普通读员工行（含角色）（初判，代码走查；staging 9443546 上首先从 admin.auth.StaffService#changeRole 走到）
      Map.entry("规则8 | 锁 app.crm.admin.auth.StaffAuthRepo#roleForUpdate（role）→ 读 app.crm.admin.auth.StaffAuthRepo#staffRow", REAL),
      // 改销售锁客户后普通读 sales_id（初判，代码走查；staging 9443546 上首先从 customer.internal.CustomerProfileService#assign 走到）
      Map.entry("规则8 | 锁 app.crm.customer.internal.CustomerProfileService#assign（customer）→ 读 app.crm.customer.internal.CustomerProfileService#assign", REAL),
      // 锁客户后按数据范围普通读客户（初判，代码走查；staging 9443546 上首先从 customer.internal.CustomerProfileService#assign 走到）
      Map.entry("规则8 | 锁 app.crm.customer.internal.CustomerProfileService#assign（customer）→ 读 app.crm.customer.internal.CustomerProfileService#checkScope", REAL),
      // 注册：本事务刚插入的客户行读回 id（初判，代码走查；staging 9443546 上首先从 identity.internal.PortalAuthService#register 走到）
      Map.entry("规则8 | 锁 app.crm.customer.internal.CustomerRepo#clashedOnCustomerNo（customer）→ 读 app.crm.customer.internal.CustomerRepo#create", OWN_WRITE),
      // 注册：本事务刚插入的客户行读回（初判，代码走查；staging 9443546 上首先从 identity.internal.PortalAuthService#register 走到）
      Map.entry("规则8 | 锁 app.crm.customer.internal.CustomerRepo#clashedOnCustomerNo（customer）→ 读 app.crm.customer.internal.CustomerRepo#get", OWN_WRITE),
      // 入金回调锁客户后 addNotice 普通读客户 status（初判，代码走查；staging 9443546 上首先从 payment.deposit.TopUpCallbackService#handle 走到）
      Map.entry("规则8 | 锁 app.crm.customer.internal.CustomerRepo#lockForUpdate（customer）→ 读 app.crm.customer.internal.CustomerRepo#addNotice", REAL),
      // 互转：本事务刚建的父单 / 子单，锁后读回（初判，代码走查；staging 9443546 上首先从 funds.transfer.AccountTransferService#submit 走到）
      Map.entry("规则8 | 锁 app.crm.funds.transfer.AccountTransferService#lock（fund_tx）→ 读 app.crm.funds.internal.FundTxServiceImpl#byId", OWN_WRITE),
      // 出金审批 approved / rejected / withdrawn 的 transition 普通读状态（契约 C-4 同形）（初判，代码走查；staging 9443546 上首先从 admin.auth.ApprovalAdminService#approve 走到）
      Map.entry("规则8 | 锁 app.crm.funds.withdraw.WithdrawalRepo#lockForUpdate（fund_tx）→ 读 app.crm.funds.internal.FundTxServiceImpl#byId", REAL),
      // 出金 approved / rejected / withdrawn 普通读状态（同一键也含 involvedCustomers 读客户号）（初判，代码走查；staging 9443546 上首先从 admin.auth.ApprovalAdminService#claim 走到）
      Map.entry("规则8 | 锁 app.crm.funds.withdraw.WithdrawalRepo#lockForUpdate（fund_tx）→ 读 app.crm.funds.withdraw.WithdrawalRepo#byId", REAL),
      // KYC 通过锁客户后普通读客户状态再改状态（初判，代码走查；staging 9443546 上首先从 admin.auth.ApprovalAdminService#approve 走到）
      Map.entry("规则8 | 锁 app.crm.kyc.internal.KycService#lockCustomer（customer）→ 读 app.crm.customer.internal.CustomerRepo#get", REAL),
      // KYC 锁客户后普通读客户状态（初判，代码走查；staging 9443546 上首先从 admin.auth.ApprovalAdminService#approve 走到）
      Map.entry("规则8 | 锁 app.crm.kyc.internal.KycService#lockCustomer（customer）→ 读 app.crm.kyc.internal.KycApprovalHandler#customerStatus", REAL),
      // 同上（SQL JOIN 认证单）（初判，代码走查；staging 9443546 上首先从 admin.auth.ApprovalAdminService#approve 走到）
      Map.entry("规则8 | 锁 app.crm.kyc.internal.KycService#lockForReview（kyc_application）→ 读 app.crm.kyc.internal.KycApprovalHandler#customerStatus", REAL),
      // 只读认证单的客户号（初判，代码走查；staging 9443546 上首先从 admin.auth.ApprovalAdminService#claim 走到）
      Map.entry("规则8 | 锁 app.crm.kyc.internal.KycService#lockForReview（kyc_application）→ 读 app.crm.kyc.internal.KycService#customerOf", IMMUTABLE),
      // 通过时普通读认证单（residence_country 等），初判按会变处理（初判，代码走查；staging 9443546 上首先从 admin.auth.ApprovalAdminService#approve 走到）
      Map.entry("规则8 | 锁 app.crm.kyc.internal.KycService#lockForReview（kyc_application）→ 读 app.crm.kyc.internal.KycService#markApproved", REAL),
      // 驳回时普通读 reject_count（推断：和重置驳回次数并发会丢更新，未实测）（初判，代码走查；staging 9443546 上首先从 admin.auth.ApprovalAdminService#reject 走到）
      Map.entry("规则8 | 锁 app.crm.kyc.internal.KycService#lockForReview（kyc_application）→ 读 app.crm.kyc.internal.KycService#markRejected", REAL),
      // 员工登录按邮箱只取员工号，之后用锁住的行（初判，代码走查；staging 9443546 上首先从 admin.auth.AdminAuthService#password 走到）
      Map.entry("规则9 | 读 app.crm.admin.auth.StaffAuthRepo#byEmail → 锁 app.crm.admin.auth.StaffAuthRepo#byIdForUpdate（staff）", IMMUTABLE),
      // 重置 2FA 先取员工号，之后用锁住的行（初判，代码走查；staging 9443546 上首先从 admin.auth.Reset2faService#byAdmin 走到）
      Map.entry("规则9 | 读 app.crm.admin.auth.StaffAuthRepo#byId → 锁 app.crm.admin.auth.StaffAuthRepo#byIdForUpdate（staff）", IMMUTABLE),
      // 先看一眼审批人（角色号）再锁，锁后是否全部复核待核对（初判，代码走查；staging 9443546 上首先从 admin.auth.ApprovalAdminService#claim 走到）
      Map.entry("规则9 | 读 app.crm.admin.auth.StaffAuthRepo#reviewer → 锁 app.crm.admin.auth.StaffAuthRepo#reviewerForShare（staff）", REAL),
      // 先看角色代码（sa）决定要不要锁超管集合，角色代码不变（初判，代码走查；staging 9443546 上首先从 admin.auth.StaffService#create 走到）
      Map.entry("规则9 | 读 app.crm.admin.auth.StaffAuthRepo#role → 锁 app.crm.admin.auth.StaffAuthRepo#roleForUpdate（role）", IMMUTABLE),
      // 先看一眼员工行（角色、是不是超管）再锁，锁后是否全部复核待核对（初判，代码走查；staging 9443546 上首先从 admin.auth.InviteService#confirm 走到）
      Map.entry("规则9 | 读 app.crm.admin.auth.StaffAuthRepo#staffRow → 锁 app.crm.admin.auth.StaffAuthRepo#byIdForUpdate（staff）", REAL),
      // 先看一眼员工行（角色、是不是超管）再锁，锁后是否全部复核待核对（初判，代码走查；staging 9443546 上首先从 admin.auth.StaffService#restore 走到）
      Map.entry("规则9 | 读 app.crm.admin.auth.StaffAuthRepo#staffRow → 锁 app.crm.admin.auth.StaffAuthRepo#lockActiveSuperAdmins（staff）", REAL),
      // 先看一眼员工行（角色、是不是超管）再锁，锁后是否全部复核待核对（初判，代码走查；staging 9443546 上首先从 admin.auth.InviteService#confirm 走到）
      Map.entry("规则9 | 读 app.crm.admin.auth.StaffAuthRepo#staffRow → 锁 app.crm.admin.auth.StaffAuthRepo#lockSuperAdminRows（staff）", REAL),
      // 先看一眼员工行（角色、是不是超管）再锁，锁后是否全部复核待核对（初判，代码走查；staging 9443546 上首先从 admin.auth.StaffService#restore 走到）
      Map.entry("规则9 | 读 app.crm.admin.auth.StaffAuthRepo#staffRow → 锁 app.crm.admin.auth.StaffAuthRepo#roleForUpdate（role）", REAL),
      // 只取收件人所属类别（不变）再锁这一类（初判，代码走查；staging 9443546 上首先从 alert.internal.AlertRecipientService#delete 走到）
      Map.entry("规则9 | 读 app.crm.alert.internal.AlertRecipientRepo#byId → 锁 app.crm.alert.internal.AlertRecipientRepo#lockCategory（alert_recipient）", IMMUTABLE),
      // 挂起原因普通读后再加锁，待核对（初判，代码走查；staging 9443546 上首先从 admin.auth.ApprovalAdminService#suspendTest 走到）
      Map.entry("规则9 | 读 app.crm.approval.internal.ApprovalRepo#activeSuspends → 锁 app.crm.approval.internal.ApprovalRepo#activeSuspendsForUpdate（approval_suspend）", REAL),
      // 按类型 + 关联单号只取审批单号（初判，代码走查；staging 9443546 上首先从 funds.withdraw.PortalWithdrawalsController#cancel 走到）
      Map.entry("规则9 | 读 app.crm.approval.internal.ApprovalRepo#idByRef → 锁 app.crm.approval.internal.ApprovalRepo#lockForUpdate（approval）", IMMUTABLE),
      // peek 只用类型码、关联单号、发起人（初判，代码走查；staging 9443546 上首先从 admin.auth.ApprovalAdminService#withdraw 走到）
      Map.entry("规则9 | 读 app.crm.approval.internal.ApprovalRepo#peek → 锁 app.crm.approval.internal.ApprovalRepo#lockForUpdate（approval）", IMMUTABLE),
      // 查邮箱归属，锁的是客户号撞号的行，不是同一行（初判，代码走查；staging 9443546 上首先从 identity.internal.PortalAuthService#register 走到）
      Map.entry("规则9 | 读 app.crm.common.email.EmailOwners#owner → 锁 app.crm.customer.internal.CustomerRepo#clashedOnCustomerNo（customer）", OTHER_ROW),
      // 查邮箱归属，锁的是在职超管集合，不是同一行（初判，代码走查；staging 9443546 上首先从 admin.auth.StaffService#create 走到）
      Map.entry("规则9 | 读 app.crm.common.email.EmailOwners#staffUses → 锁 app.crm.admin.auth.StaffAuthRepo#lockActiveSuperAdmins（staff）", OTHER_ROW),
      // 改销售先按数据范围普通读客户再锁（初判，代码走查；staging 9443546 上首先从 customer.internal.CustomerProfileService#assign 走到）
      Map.entry("规则9 | 读 app.crm.customer.internal.CustomerProfileService#checkScope → 锁 app.crm.customer.internal.CustomerProfileService#assign（customer）", REAL),
      // 交接先取候选客户号，锁后用条件写复核"已经不归他的跳过"（初判，代码走查；staging 9443546 上首先从 customer.internal.CustomerProfileService#handover 走到）
      Map.entry("规则9 | 读 app.crm.customer.internal.CustomerProfileService#handover → 锁 app.crm.customer.internal.CustomerProfileService#handover（customer）", OTHER_ROW),
      // 互转：本事务刚建的资金单读回后再锁（初判，代码走查；staging 9443546 上首先从 funds.transfer.AccountTransferService#submit 走到）
      Map.entry("规则9 | 读 app.crm.funds.internal.FundTxServiceImpl#byId → 锁 app.crm.funds.transfer.AccountTransferService#lock（fund_tx）", OWN_WRITE),
      // 只取出金单客户号（初判，代码走查；staging 9443546 上首先从 admin.auth.ApprovalAdminService#suspendTest 走到）
      Map.entry("规则9 | 读 app.crm.funds.withdraw.WithdrawalRepo#byId → 锁 app.crm.funds.withdraw.WithdrawalRepo#lockForUpdate（fund_tx）", IMMUTABLE),
      // 只取认证单客户号（初判，代码走查；staging 9443546 上首先从 admin.auth.ApprovalAdminService#suspendTest 走到）
      Map.entry("规则9 | 读 app.crm.kyc.internal.KycService#customerOf → 锁 app.crm.kyc.internal.KycService#lockForReview（kyc_application）", IMMUTABLE),
      // 只取认证单客户号（lockForReview 里锁前那一句）（初判，代码走查；staging 9443546 上首先从 admin.auth.ApprovalAdminService#claim 走到）
      Map.entry("规则9 | 读 app.crm.kyc.internal.KycService#lockForReview → 锁 app.crm.kyc.internal.KycService#lockForReview（kyc_application）", IMMUTABLE),
      // 加限制时普通读该客户待审出金的审批单号再逐张锁，锁后是否复核待核对（初判，代码走查；staging 9443546 上首先从 risk.internal.RiskRestrictionService#add 走到）
      Map.entry("规则9 | 读 app.crm.risk.internal.RiskRestrictionService#add → 锁 app.crm.approval.internal.ApprovalRepo#lockForUpdate（approval）", REAL));

  private PlainReadBaseline() {}
}
