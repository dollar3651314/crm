// 内部后台：登录页 + 外壳（菜单、顶栏、中英切换、浅色 / 深色）+ 路由。名字只在 web/names.json 写一次。
// 业务页按开发计划分批做；没做的页是占位页。登录（第 1 批 B）：除了 /login，每一页都先过登录门禁；权限点、按钮按权限显示在第 1 批 C。
import { Navigate, Route, Routes } from 'react-router-dom';
import { AppLayout } from './components/AppLayout';
import { RequireAuth } from './auth/RequireAuth';
import { MENU_ITEMS } from './config/menu';
import { LoginPage } from './pages/LoginPage';
import { NotFoundPage, PlaceholderPage } from './pages/PlaceholderPage';

export function App() {
  return (
    <Routes>
      <Route path="/login" element={<LoginPage />} />
      <Route
        element={
          <RequireAuth>
            <AppLayout />
          </RequireAuth>
        }
      >
        <Route index element={<Navigate to="/home" replace />} />
        {MENU_ITEMS.map((m) => (
          <Route key={m.key} path={`/${m.key}`} element={<PlaceholderPage menuKey={m.key} batch={m.batch} />} />
        ))}
        <Route path="*" element={<NotFoundPage />} />
      </Route>
    </Routes>
  );
}
