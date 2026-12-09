import { act, render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from './Providers';
import { App } from './App';
import i18n from './i18n';
import names from '../../names.json';
import { MENU, MENU_ITEMS } from './config/menu';

function renderAt(path: string) {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <Providers>
        <App />
      </Providers>
    </MemoryRouter>,
  );
}

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
});

test('外壳：名字用统一的"内部后台"，菜单分组和顺序照原型 v6', () => {
  expect(names.admin).toBe('内部后台');
  renderAt('/home');
  const nav = screen.getByRole('navigation', { name: '主菜单' });
  expect(within(nav).getByText(names.admin)).toBeInTheDocument();
  expect(MENU.map((g) => g.key)).toEqual(['work', 'customer', 'funds', 'rebate', 'sales', 'risk', 'system']);
  const links = within(nav).getAllByRole('link').map((a) => a.textContent);
  expect(links).toEqual(['首页待办', '审批中心', '客户', '资金管理', '日报', 'IB 列表', '返佣方案', '佣金与日结', 'IB 申请', 'MT5 基础信息', '分配销售', '销售跟进', '业绩', '风控限制', '员工与角色', '设置']);
  expect(links).toHaveLength(MENU_ITEMS.length);
});

test('外壳：当前页高亮、顶栏显示页名；没做的页是占位页，写明第几批', async () => {
  renderAt('/approvals');
  expect(screen.getByRole('link', { name: '审批中心' })).toHaveClass('on');
  expect(screen.getByRole('heading', { name: '审批中心' })).toBeInTheDocument();
  expect(screen.getByText('按开发计划第 1 批做。')).toBeInTheDocument();
  await userEvent.click(screen.getByRole('link', { name: '返佣方案' }));
  expect(screen.getByRole('heading', { name: '返佣方案' })).toBeInTheDocument();
  expect(screen.getByText('按开发计划第 5 批做。')).toBeInTheDocument();
});

test('首页跳到首页待办；不存在的路径显示没有这个页面', () => {
  const { unmount } = renderAt('/');
  expect(screen.getByRole('heading', { name: '首页待办' })).toBeInTheDocument();
  unmount();
  renderAt('/no-such-page');
  expect(screen.getByText('没有这个页面')).toBeInTheDocument();
});

test('中英切换框架：切到英文后菜单和页名都换', async () => {
  renderAt('/staff');
  await act(() => i18n.changeLanguage('en'));
  expect(await screen.findByRole('heading', { name: 'Staff & roles' })).toBeInTheDocument();
  expect(screen.getByRole('link', { name: 'Approvals' })).toBeInTheDocument();
});

test('中英两份翻译的键一样多（漏翻会拦）', async () => {
  const zh = (await import('./i18n/zh-CN.json')).default;
  const en = (await import('./i18n/en.json')).default;
  const keys = (o: object, p = ''): string[] =>
    Object.entries(o).flatMap(([k, v]) => (typeof v === 'object' ? keys(v as object, `${p}${k}.`) : [`${p}${k}`]));
  expect(keys(en).sort()).toEqual(keys(zh).sort());
  for (const m of MENU_ITEMS) expect(keys(zh)).toContain(`menu.${m.key}`);
});
