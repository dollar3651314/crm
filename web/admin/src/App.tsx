// 内部后台：登录页 + 外壳（菜单、顶栏、中英切换、浅色 / 深色）+ 路由。名字只在 web/names.json 写一次。
// 业务页按开发计划分批做；没做的页是占位页。登录（第 1 批 B）：除了 /login、/invite（接受邀请），每一页都先过登录门禁；
// 菜单、按钮按 /api/admin/me 的权限点显示（第 1 批 C，R-31-01）。首页待办、审批中心第 1 批 D2；通知中心（/notices，人人有，不在菜单里，从顶栏铃铛进）、审计日志第 1 批 D3a；设置 › 通知模板（/settings/templates）第 1 批 D3b；首页待办改成按各模块的待办合起来、设置 › 提醒邮箱（/settings/alert-recipients）第 1 批 D4-b、D4-c；设置 › 账户类型（/settings/account-types）、设置 › 应急开关（/settings/switches）第 2 批收尾；设置 › 系统参数（/settings/params，XT-03）crm-proto-gap#1 第 4 项；客户列表 / 档案（/customers、/customers/:id）、分配销售（/assign）、销售跟进（/follow）第 2 批；MT5 基础信息（/mt5、/mt5/<标签>：概览、账号、同步记录、提醒、变更记录、用户组、产品、账户类型、开户单、改杠杆单）第 2 批 B2-7。
import { lazy, Suspense } from 'react';
import { Navigate, Route, Routes } from 'react-router-dom';
import { AppLayout } from './components/AppLayout';
import { RequireAuth } from './auth/RequireAuth';
import { MENU_ITEMS } from './config/menu';
import { LoginPage } from './pages/LoginPage';
import { NotFoundPage, PlaceholderPage } from './pages/PlaceholderPage';
import { InvitePage } from './pages/InvitePage';
import { StaffDetailPage, StaffListPage } from './pages/StaffPage';
import { RoleEditPage, RoleListPage } from './pages/RolePage';
import { ApprovalDetailPage, ApprovalListPage } from './pages/ApprovalPage';
import { HomePage } from './pages/HomePage';
import { NoticeListPage } from './pages/NoticePage';
import { AuditListPage } from './pages/AuditPage';
import { SettingsIndex, TemplateEditPage, TemplateListPage } from './pages/TemplatePage';
import { AlertRecipientPage } from './pages/AlertRecipientPage';
import { CustomerDetailPage, CustomerListPage } from './pages/CustomerPage';
import { AssignPage } from './pages/AssignPage';
import { FollowPage } from './pages/FollowPage';
import { MtPage } from './pages/MtPage';
import { AccountTypesSettingsPage, SwitchesPage } from './pages/SettingsMore';
import { SystemParamsPage } from './pages/SystemParamsPage';
import { FundsPage } from './pages/FundsPage';
import { ReportPage } from './pages/ReportPage';
import { PerfPage } from './pages/PerfPage';
import { RiskPage } from './pages/RiskPage';
import { CommissionPage } from './pages/CommissionPage';
import { PlansPage } from './pages/PlansPage';
import { IbAppsPage, IbApplyWizard } from './pages/IbApplyPage';
import { IbTreePage } from './pages/IbTreePage';
import { ReconDiffPage } from './pages/ReconDiffPage';
import { RestoreCheckPage } from './pages/RestoreCheckPage';
import { SimMailboxPage } from './pages/SimMailboxPage';
import { SimConsolePage } from './pages/SimConsolePage';

/**
 * 示例页 /_examples/list（DataList 的各个状态，第 1 批 D4-2）：只进开发、测试构建。白名单写法（PR #27 联合审查 🟢2）：
 * 以后加别的构建模式（staging 等）默认没有示例页。别的模式这个条件在构建时算成 false，示例页的模块整个不进包
 * （examplesBuild.test.ts 构建生产包、staging 模式包核对，另构建一次 test 模式当反例）。
 */
const ListExamplePage = import.meta.env.MODE === 'development' || import.meta.env.MODE === 'test' ? lazy(() => import('./pages/examples/ListExamplePage')) : null;

/** 已经做好的页（不用占位页） */
const DONE = new Set(['staff', 'home', 'approvals', 'audit', 'settings', 'customers', 'assign', 'follow', 'mt5', 'funds', 'report', 'risk', 'plans', 'commission', 'ibapps', 'ibtree', 'perf']);

export function App() {
  return (
    <Routes>
      <Route path="/login" element={<LoginPage />} />
      <Route path="/invite" element={<InvitePage />} />
      <Route
        element={
          <RequireAuth>
            <AppLayout />
          </RequireAuth>
        }
      >
        <Route index element={<Navigate to="/home" replace />} />
        <Route path="/staff" element={<StaffListPage />} />
        <Route path="/staff/:id" element={<StaffDetailPage />} />
        <Route path="/staff/roles" element={<RoleListPage />} />
        <Route path="/staff/roles/new" element={<RoleEditPage key="new" />} />
        <Route path="/staff/roles/:id" element={<RoleEditPage key="edit" />} />
        <Route path="/staff/roles/:id/copy" element={<RoleEditPage key="copy" copy />} />
        <Route path="/home" element={<HomePage />} />
        <Route path="/approvals" element={<ApprovalListPage />} />
        <Route path="/approvals/:id" element={<ApprovalDetailPage />} />
        <Route path="/notices" element={<NoticeListPage />} />
        <Route path="/audit" element={<AuditListPage />} />
        <Route path="/settings" element={<SettingsIndex />} />
        <Route path="/settings/alert-recipients" element={<AlertRecipientPage />} />
        <Route path="/settings/account-types" element={<AccountTypesSettingsPage />} />
        <Route path="/settings/switches" element={<SwitchesPage />} />
        <Route path="/settings/params" element={<SystemParamsPage />} />
        <Route path="/settings/templates" element={<TemplateListPage />} />
        <Route path="/settings/templates/:key" element={<TemplateEditPage />} />
        <Route path="/customers" element={<CustomerListPage />} />
        <Route path="/customers/:id" element={<CustomerDetailPage />} />
        <Route path="/customers/:id/ib-apply" element={<IbApplyWizard />} />
        <Route path="/ibapps" element={<IbAppsPage />} />
        <Route path="/ibtree" element={<IbTreePage />} />
        <Route path="/ibtree/:no" element={<IbTreePage />} />
        <Route path="/ibapps/:no" element={<IbAppsPage />} />
        <Route path="/assign" element={<AssignPage />} />
        <Route path="/follow" element={<FollowPage />} />
        <Route path="/mt5" element={<MtPage />} />
        <Route path="/mt5/:tab" element={<MtPage />} />
        <Route path="/funds" element={<FundsPage />} />
        <Route path="/funds/recon" element={<ReconDiffPage />} />
        <Route path="/funds/restore-check" element={<RestoreCheckPage />} />
        <Route path="/report" element={<ReportPage />} />
        <Route path="/perf" element={<PerfPage />} />
        <Route path="/risk" element={<RiskPage />} />
        <Route path="/commission" element={<CommissionPage />} />
        <Route path="/plans" element={<PlansPage view="list" />} />
        <Route path="/plans/new" element={<PlansPage view="new" />} />
        <Route path="/plans/:id" element={<PlansPage view="plan" />} />
        <Route path="/plans/:id/:tab" element={<PlansPage view="plan" />} />
        <Route path="/plans/:id/apply/:top" element={<PlansPage view="apply" />} />
        <Route path="/plans/:id/quota/:bottom" element={<PlansPage view="quota" />} />
        {/* 模拟邮箱（仅测试环境，crm-sim-mailbox#1）：不在 MENU 里（菜单只在 /api/admin/me 的 simMailbox 为真时由外壳单独加）；不可用时页面自己显示"页面不存在" */}
        <Route path="/sim-mailbox" element={<SimMailboxPage />} />
        {/* 测试环境页（模拟入金 / 交易，crm-sim-console#1）：同上，菜单只在 me.simConsole 为真时出现 */}
        <Route path="/sim-console" element={<SimConsolePage />} />
        {ListExamplePage && (
          <Route path="/_examples/list" element={<Suspense fallback={null}><ListExamplePage /></Suspense>} />
        )}
        {MENU_ITEMS.filter((m) => !DONE.has(m.key)).map((m) => (
          <Route key={m.key} path={`/${m.key}`} element={<PlaceholderPage menuKey={m.key} batch={m.batch} />} />
        ))}
        <Route path="*" element={<NotFoundPage />} />
      </Route>
    </Routes>
  );
}
