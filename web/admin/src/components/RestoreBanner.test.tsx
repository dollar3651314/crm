import { render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { ME, json, loggedIn } from '../testsupport/api';
import { LONG } from '../testsupport/user';

// 第 7 批 B7-1：恢复数据待确认的红条在整个后台顶部，登录的员工都看得到（不按权限点）；不待确认、取不到都不显示
vi.setConfig({ testTimeout: 20_000 });
const STATUS = '/api/admin/restore/status';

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
afterEach(() => vi.unstubAllGlobals());

test('恢复数据待确认：首页和别的页顶部都有红条，写恢复时刻和恢复点（后端已换成服务器时间）、出金不发、开关全关；没有任何权限点的员工也看得到', async () => {
  const f = loggedIn({ [STATUS]: () => json({ pending: true, restoredAt: '2026-12-22T08:00:00', restorePoint: '2026-12-22T05:00:00' }) }, { ...ME, perms: [] });
  const { unmount } = renderAt('/');
  const bar = await screen.findByTestId('restore-pending', {}, LONG);
  expect(bar).toHaveTextContent('恢复数据待确认（2026-12-22 08:00:00 恢复）');
  expect(bar).toHaveTextContent('数据已恢复到 2026-12-22 05:00:00 的备份');
  expect(bar).toHaveTextContent('出金不发');
  expect(bar).toHaveTextContent('5 个业务开关全关');
  expect(f.mock.calls.filter(([u]) => u === STATUS).length).toBeGreaterThanOrEqual(1);
  unmount();
  renderAt('/staff');
  expect(await screen.findByTestId('restore-pending', {}, LONG)).toBeInTheDocument();
  expect(screen.getAllByTestId('restore-pending')).toHaveLength(1);
  await i18n.changeLanguage('en');
  expect(await screen.findByText(/Data restore pending confirmation/, {}, LONG)).toBeInTheDocument();
});

test('不待确认、接口取不到：不显示红条', async () => {
  const f = loggedIn({ [STATUS]: () => json({ pending: false, restoredAt: null, restorePoint: null }) });
  const { unmount } = renderAt('/');
  await waitFor(() => expect(f.mock.calls.some(([u]) => u === STATUS)).toBe(true), LONG);
  expect(screen.queryByTestId('restore-pending')).toBeNull();
  unmount();
  const g = loggedIn();
  renderAt('/');
  await waitFor(() => expect(g.mock.calls.some(([u]) => u === STATUS)).toBe(true), LONG);
  expect(screen.queryByTestId('restore-pending')).toBeNull();
});
