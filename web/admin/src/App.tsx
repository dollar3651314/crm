// 内部后台：登录页 + 外壳（菜单、顶栏、中英切换、浅色 / 深色）+ 路由。名字只在 web/names.json 写一次。
// 业务页按开发计划分批做；没做的页是占位页。登录（第 1 批 B）：除了 /login、/invite（接受邀请），每一页都先过登录门禁；
// 菜单、按钮按 /api/admin/me 的权限点显示（第 1 批 C，R-31-01）。
import { Navigate, Route, Routes } from 'react-router-dom';
import { AppLayout } from './components/AppLayout';
import { RequireAuth } from './auth/RequireAuth';
import { MENU_ITEMS } from './config/menu';
import { LoginPage } from './pages/LoginPage';
import { NotFoundPage, PlaceholderPage } from './pages/PlaceholderPage';
import { InvitePage } from './pages/InvitePage';
import { StaffDetailPage, StaffListPage } from './pages/StaffPage';
import { RoleEditPage, RoleListPage } from './pages/RolePage';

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
        {MENU_ITEMS.filter((m) => m.key !== 'staff').map((m) => (
          <Route key={m.key} path={`/${m.key}`} element={<PlaceholderPage menuKey={m.key} batch={m.batch} />} />
        ))}
        <Route path="*" element={<NotFoundPage />} />
      </Route>
    </Routes>
  );
}
