import { act, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, useLocation } from 'react-router-dom';
import { Providers } from './Providers';
import { App } from './App';
import i18n from './i18n';
import names from '../../names.json';
import { ICON_OF, MENU, MENU_ITEMS } from './config/menu';
import { FULL, ME, SA, apiError, json, loggedIn, stubApi } from './testsupport/api';

function renderAt(path: string) {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <Providers>
        <App />
      </Providers>
    </MemoryRouter>,
  );
}

// 第 1 批 B 起每一页先过登录门禁（/api/admin/me）：这里默认已登录，登录本身的用例在 pages/LoginPage.test.tsx。
// 第 1 批 D1 起菜单按权限点显示：外壳的用例默认用每一页都能看的员工（FULL），按权限点过滤的用例单独换人。
beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
  loggedIn({}, FULL);
});
afterEach(() => {
  vi.unstubAllGlobals();
});

test('外壳：名字用统一的"内部后台"，菜单分组和顺序照原型 v6（审计日志按 D3 方案放在 系统 › 审计日志，原型是设置页里的标签）', async () => {
  expect(names.admin).toBe('内部后台');
  renderAt('/home');
  const nav = await screen.findByRole('navigation', { name: '主菜单' });
  expect(within(nav).getByText(names.admin)).toBeInTheDocument();
  expect(MENU.map((g) => g.key)).toEqual(['work', 'customer', 'funds', 'rebate', 'sales', 'risk', 'system']);
  const links = within(nav).getAllByRole('link').map((a) => a.textContent);
  expect(links).toEqual(['首页待办', '审批中心', '客户', '资金管理', '日报', 'IB 列表', '返佣方案', '佣金与日结', 'IB 申请', 'MT5 基础信息', '分配销售', '销售跟进', '业绩', '风控限制', '员工与角色', '设置', '审计日志']);
  expect(links).toHaveLength(MENU_ITEMS.length);
  // 每一项都有图标（PR #6 产品 🟡3）
  for (const a of within(nav).getAllByRole('link')) expect(a.querySelector('.anticon')).not.toBeNull();
  for (const m of MENU_ITEMS) expect(ICON_OF[m.key]).toBeTruthy();
});

test('R-31-01 AC-14-01 只有 ZJ-01 的员工：菜单只有首页待办和资金管理（没有员工与角色、设置、审批中心）；直接输网址进员工页、占位页都显示"没有权限"', async () => {
  loggedIn({}, { ...ME, perms: ['ZJ-01'] });
  const { unmount } = renderAt('/staff');
  expect(await screen.findByText('没有权限')).toBeInTheDocument();
  const nav = screen.getByRole('navigation', { name: '主菜单' });
  expect(within(nav).getAllByRole('link').map((a) => a.textContent)).toEqual(['首页待办', '资金管理']);
  unmount();
  for (const path of ['/approvals', '/settings', '/staff/roles', '/staff/roles/new']) {
    const r = renderAt(path);
    expect(await screen.findByText('没有权限'), path).toBeInTheDocument();
    r.unmount();
  }
  renderAt('/funds');
  expect(await screen.findByRole('heading', { level: 1, name: '资金管理' })).toBeInTheDocument();
  expect(screen.queryByText('没有权限')).not.toBeInTheDocument();
});

test('外壳：当前页高亮、顶栏显示页名；没做的页是占位页，写明第几批', async () => {
  // 审批中心第 1 批 D2 已做好（不再是占位页），换成第 2 批的"客户"；客户页第 2 批也做好了，换成"MT5 基础信息"；
  // MT5 页第 2 批也做好了，资金页第 3 批也做好了；换成第 5 批的"IB 列表"；返佣方案第 5 批 B5-1 做好了，第二页换成"佣金与日结"；佣金明细 B5-2 也做好了，换成"IB 申请"；IB 申请 B5-6 做好了，换成"业绩"；
  // IB 列表 B5-7、业绩 B5-9 都做好了，第 5 批没有占位页了：从首页点进"业绩"，高亮、页名对，占位说明没有
  renderAt('/home');
  await userEvent.click(await screen.findByRole('link', { name: '业绩' }));
  expect(await screen.findByRole('heading', { name: '业绩' })).toBeInTheDocument();
  expect(screen.getByRole('link', { name: '业绩' })).toHaveClass('on');
  expect(screen.queryByText('按开发计划第 5 批做。')).toBeNull();
});

test('首页跳到首页待办；不存在的路径显示没有这个页面', async () => {
  const { unmount } = renderAt('/');
  expect(await screen.findByRole('heading', { name: '首页待办' })).toBeInTheDocument();
  unmount();
  renderAt('/no-such-page');
  expect(await screen.findByText('没有这个页面')).toBeInTheDocument();
});

test('中英切换框架：切到英文后菜单、页名和浏览器标签页标题都换（标题 PR #10 产品复审 🟢2）', async () => {
  renderAt('/staff');
  await screen.findByRole('heading', { name: '员工与角色' });
  expect(document.title).toBe(names.admin);
  await act(() => i18n.changeLanguage('en'));
  expect(await screen.findByRole('heading', { name: 'Staff & roles' })).toBeInTheDocument();
  expect(screen.getByRole('link', { name: 'Approvals' })).toBeInTheDocument();
  expect(document.title).toBe(names.adminEn);
  await act(() => i18n.changeLanguage('zh-CN'));
  expect(document.title).toBe(names.admin);
});

test('中英两份翻译的键一样多（漏翻会拦）', async () => {
  const zh = (await import('./i18n/zh-CN.json')).default;
  const en = (await import('./i18n/en.json')).default;
  const keys = (o: object, p = ''): string[] =>
    Object.entries(o).flatMap(([k, v]) => (typeof v === 'object' ? keys(v as object, `${p}${k}.`) : [`${p}${k}`]));
  expect(keys(en).sort()).toEqual(keys(zh).sort());
  for (const m of MENU_ITEMS) expect(keys(zh)).toContain(`menu.${m.key}`);
});

test('crm-regression-fix-b#1：英文翻译的值里没有中文', async () => {
  const en = (await import('./i18n/en.json')).default;
  const flat = (o: object, p = ''): Array<[string, string]> =>
    Object.entries(o).flatMap(([k, v]) => (typeof v === 'object' ? flat(v as object, `${p}${k}.`) : [[`${p}${k}`, String(v)] as [string, string]]));
  expect(flat(en).filter(([, v]) => /[\u4e00-\u9fff]/.test(v))).toEqual([]);
});

test('顶栏：铃铛左边的"服务器时间 GMT+2"，偏移取自后端（夏令 +3），一次都没取到就不显示（Amos 2026-12-09 定）', async () => {
  for (const [h, label] of [
    [2, '服务器时间 GMT+2'],
    [3, '服务器时间 GMT+3'],
  ] as const) {
    loggedIn({ '/api/ping': () => json({ status: 'ok', serverOffsetHours: h }) });
    const { unmount } = renderAt('/home');
    const tag = await screen.findByTestId('server-tz');
    expect(tag).toHaveTextContent(label);
    expect(tag).toHaveClass('server-tz');
    // 位置：在通知铃铛左边
    const bell = screen.getByRole('link', { name: /通知中心/ });
    expect(tag.compareDocumentPosition(bell) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    expect(vi.mocked(fetch)).toHaveBeenCalledWith('/api/ping', expect.anything());
    unmount();
  }
  const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
  loggedIn({ '/api/ping': () => Promise.reject(new Error('down')) });
  renderAt('/home');
  await screen.findByRole('heading', { name: '首页待办' });
  await act(async () => {});
  expect(screen.queryByTestId('server-tz')).toBeNull();
  expect(warn).toHaveBeenCalled();
  warn.mockRestore();
  vi.unstubAllGlobals();
});

test('顶栏时区标记：每小时重取失败时保留上一次的值，不消失（PR #6 产品复审）', async () => {
  vi.useFakeTimers({ shouldAdvanceTime: true });
  const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
  const ping = vi
    .fn<() => Promise<Response>>()
    .mockResolvedValueOnce(json({ serverOffsetHours: 2 }))
    .mockRejectedValueOnce(new Error('down'));
  stubApi({ '/api/admin/me': () => json({ staffId: 1, name: 'x', superAdmin: false, testAdmin: false }), '/api/ping': ping });
  renderAt('/home');
  expect(await screen.findByTestId('server-tz')).toHaveTextContent('服务器时间 GMT+2');
  await act(async () => {
    await vi.advanceTimersByTimeAsync(60 * 60 * 1000);
  });
  expect(ping).toHaveBeenCalledTimes(2);
  expect(screen.getByTestId('server-tz')).toHaveTextContent('服务器时间 GMT+2');
  expect(warn).toHaveBeenCalledTimes(1);
  warn.mockRestore();
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

test('手机宽度（≤ 860px）：语言、主题从顶栏挪到侧栏底部，顶栏留给页名（PR #6 产品复审）', async () => {
  const mq = { matches: true, addEventListener: vi.fn(), removeEventListener: vi.fn() };
  vi.stubGlobal('matchMedia', vi.fn(() => mq));
  // 原来用 /mt5（占位页）；MT5 页第 2 批做好了，换成 /ibtree；IB 列表 B5-7 做好了，换成还是占位页的 /perf，测的仍是顶栏与侧栏的分工
  renderAt('/perf');
  const nav = await screen.findByRole('navigation', { name: '主菜单' });
  const banner = screen.getByRole('banner');
  expect(within(nav).getByRole('combobox', { name: '语言' })).toBeInTheDocument();
  expect(within(nav).getByRole('combobox', { name: '主题' })).toBeInTheDocument();
  expect(within(banner).queryByRole('combobox')).toBeNull();
  expect(within(banner).getByText('业绩')).toBeInTheDocument();
  // 登录的员工名和"退出"也在侧栏底部（第 1 批 B）
  expect(within(nav).getByTestId('me-name')).toHaveTextContent('刘洁');
  expect(within(nav).getByRole('button', { name: /退出/ })).toBeInTheDocument();
  expect(within(banner).queryByRole('button', { name: /退出/ })).toBeNull();
  vi.unstubAllGlobals();
});

test('顶栏右边显示登录的员工名和"退出"；测试管理员带标记（第 1 批 B）', async () => {
  renderAt('/home');
  const banner = await screen.findByRole('banner');
  expect(within(banner).getByTestId('me-name')).toHaveTextContent('刘洁');
  expect(within(banner).getByRole('button', { name: /退出/ })).toBeInTheDocument();
  expect(within(banner).queryByText('测试管理员')).toBeNull();
  loggedIn({ '/api/admin/me': () => json({ staffId: 0, name: '测试管理员', superAdmin: false, testAdmin: true }) });
  renderAt('/home');
  expect(await screen.findAllByText('测试管理员')).toHaveLength(2);
});

function Where() {
  const loc = useLocation();
  return <output data-testid="where">{loc.pathname + loc.search}</output>;
}

/**
 * crm-portal-logout-race#1（后台同样的写法一起查）：退出前换页发出的 /api/admin/me 在服务器删掉会话之后才处理、回 401。
 * 401 比退出的回应先到，也不能被当成"会话过期"带着原页和原因去登录页：退出就是回 /login。
 */
test('退出竞态：退出前发出的 /me 之后回 401（比退出的回应先到），仍回 /login，不带原页和原因', async () => {
  let releaseMe!: () => void;
  let releaseLogout!: () => void;
  const meHeld = new Promise<void>((r) => (releaseMe = r));
  const logoutHeld = new Promise<void>((r) => (releaseLogout = r));
  let holdMe = false;
  let signedIn = true;
  stubApi({
    '/api/admin/me': async () => {
      if (holdMe) {
        holdMe = false;
        await meHeld; // 退出前发出、服务器删会话之后才处理
      }
      return signedIn ? json(FULL) : apiError(401, 'SESSION_REVOKED');
    },
    '/api/ping': () => json({ status: 'ok', serverOffsetHours: 2 }),
    '/api/admin/auth/logout': async () => {
      signedIn = false; // 服务器先删会话……
      await logoutHeld; // ……回应晚点到
      return json({});
    },
  });
  render(
    <MemoryRouter initialEntries={['/home']}>
      <Providers>
        <App />
        <Where />
      </Providers>
    </MemoryRouter>,
  );
  const banner = await screen.findByRole('banner');
  holdMe = true;
  await userEvent.click(within(screen.getByRole('navigation', { name: '主菜单' })).getByRole('link', { name: '资金管理' }));
  await userEvent.click(within(banner).getByRole('button', { name: /退出/ }));
  await act(async () => releaseMe());
  await act(async () => releaseLogout());
  await waitFor(() => expect(screen.getByTestId('where').textContent).toBe('/login'));
  // 登录页不能留着"登录已失效"的提示（中途去过 /login?back=…&reason=… 时登录页按那次的原因显示，换网址也不会清）
  expect(await screen.findByLabelText('密码')).toBeInTheDocument();
  expect(screen.queryByText(/登录已失效/)).toBeNull();
});

test('crm-regression-fix-b：超管在顶栏看得到当前版本（提交号前 8 位），本机构建写"版本未知"；非超管不显示', async () => {
  loggedIn({ '/api/admin/me': () => json({ ...SA, version: '441a30c9' }) });
  const { unmount } = renderAt('/home');
  expect(await within(await screen.findByRole('banner')).findByTestId('app-version')).toHaveTextContent('版本 441a30c9');
  unmount();
  loggedIn({ '/api/admin/me': () => json({ ...SA, version: null }) });
  const second = renderAt('/home');
  expect(await within(await screen.findByRole('banner')).findByTestId('app-version')).toHaveTextContent('版本未知（本机构建）');
  second.unmount();
  loggedIn({}, ME);
  renderAt('/home');
  expect(await within(await screen.findByRole('banner')).findByTestId('me-name')).toHaveTextContent('刘洁');
  expect(screen.queryByTestId('app-version')).toBeNull();
});
