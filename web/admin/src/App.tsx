// 内部后台：外壳（菜单、顶栏、中英切换、浅色 / 深色）+ 路由。名字只在 web/names.json 写一次。
// 业务页按开发计划分批做；没做的页是占位页。登录、权限在第 1 批 B/C 接上。
import { Navigate, Route, Routes } from 'react-router-dom';
import { AppLayout } from './components/AppLayout';
import { MENU_ITEMS } from './config/menu';
import { NotFoundPage, PlaceholderPage } from './pages/PlaceholderPage';

export function App() {
  return (
    <Routes>
      <Route element={<AppLayout />}>
        <Route index element={<Navigate to="/home" replace />} />
        {MENU_ITEMS.map((m) => (
          <Route key={m.key} path={`/${m.key}`} element={<PlaceholderPage menuKey={m.key} batch={m.batch} />} />
        ))}
        <Route path="*" element={<NotFoundPage />} />
      </Route>
    </Routes>
  );
}
