import { act, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, useLocation } from 'react-router-dom';
import { Providers } from './Providers';
import { AppRoutes } from './App';
import i18n from './i18n';
import names from '../../names.json';
import { ANON, CONFIG, ME, mockApi } from './test/mockApi';

function Where() {
  const loc = useLocation();
  return <output data-testid="where">{loc.pathname + loc.search}</output>;
}

function renderAt(path: string) {
  return render(
    <Providers>
      <MemoryRouter initialEntries={[path]}>
        <AppRoutes />
        <Where />
      </MemoryRouter>
    </Providers>,
  );
}

const where = () => screen.getByTestId('where').textContent;

beforeEach(async () => {
  localStorage.clear();
  await i18n.changeLanguage('zh-CN');
});
afterEach(() => vi.unstubAllGlobals());

test('外壳：客户看到的是经纪商品牌，不是内部叫法"外部门户"', async () => {
  expect(names.portal).toBe('外部门户');
  mockApi({ 'GET /api/portal/auth/me': ANON, 'GET /api/portal/auth/config': CONFIG, 'GET /api/portal/auth/referrer': { body: { referrer: null, promoCode: null } } });
  renderAt('/login');
  expect(await screen.findByRole('heading', { level: 1, name: '登录' })).toBeInTheDocument();
  expect(screen.getByRole('banner')).toHaveTextContent(names.portalBrand);
  expect(document.body).not.toHaveTextContent(names.portal);
});

test('中英切换：点按钮切英文、再切回中文，选择记在浏览器里', async () => {
  mockApi({ 'GET /api/portal/auth/me': ANON });
  renderAt('/login');
  await screen.findByRole('heading', { name: '登录' });
  await userEvent.click(screen.getByRole('button', { name: '切换到英文' }));
  expect(await screen.findByRole('heading', { name: 'Sign in' })).toBeInTheDocument();
  expect(localStorage.getItem('crm-portal-lang')).toBe('en');
  // crm-regression-fix-b#1：英文模式顶栏、浏览器标签、<html lang> 都换成英文，顶栏不留中文
  expect(screen.getByRole('banner')).toHaveTextContent(names.portalBrandEn);
  expect(screen.getByRole('banner').querySelector('.brand')?.textContent).not.toMatch(/[\u4e00-\u9fff]/); // 右边"中文"按钮是给切回去用的
  expect(document.title).toBe(names.portalBrandEn);
  expect(document.documentElement.lang).toBe('en');
  await userEvent.click(screen.getByRole('button', { name: 'Switch to Chinese' }));
  expect(await screen.findByRole('heading', { name: '登录' })).toBeInTheDocument();
  expect(localStorage.getItem('crm-portal-lang')).toBe('zh-CN');
  expect(document.title).toBe(names.portalBrand);
  expect(document.documentElement.lang).toBe('zh-CN');
});

test('crm-regression-fix-b#1：英文翻译的值里没有中文（只许"切换到中文"按钮上的"中文"二字）', async () => {
  const en = (await import('./i18n/en.json')).default;
  const flat = (o: object, p = ''): Array<[string, string]> =>
    Object.entries(o).flatMap(([k, v]) => (typeof v === 'object' ? flat(v as object, `${p}${k}.`) : [[`${p}${k}`, String(v)] as [string, string]]));
  const ALLOW: Record<string, string> = { 'shell.switchTo': '切到中文时按钮上要用中文写"中文"，给看不懂英文的人找回去' };
  expect(Object.values(ALLOW).every((why) => why.length >= 10)).toBe(true);
  const bad = flat(en).filter(([k, v]) => /[\u4e00-\u9fff]/.test(v) && !(k in ALLOW));
  expect(bad).toEqual([]);
  for (const k of Object.keys(ALLOW)) expect(/[\u4e00-\u9fff]/.test(flat(en).find(([x]) => x === k)?.[1] ?? '')).toBe(true);
});

test('中英两份翻译的键一样（漏翻会拦）', async () => {
  const zh = (await import('./i18n/zh-CN.json')).default;
  const en = (await import('./i18n/en.json')).default;
  const keys = (o: object, p = ''): string[] =>
    Object.entries(o).flatMap(([k, v]) => (typeof v === 'object' ? keys(v as object, `${p}${k}.`) : [`${p}${k}`]));
  expect(keys(en).sort()).toEqual(keys(zh).sort());
});

test('顶栏：语言按钮左边的"服务器时间 GMT+2"，偏移取自后端；格式不对就不显示（Amos 2026-12-09 定）', async () => {
  mockApi({ 'GET /api/portal/auth/me': ANON, 'GET /api/ping': { body: { serverOffsetHours: 2 } } });
  const { unmount } = renderAt('/login');
  const tag = await screen.findByTestId('server-tz');
  expect(tag).toHaveTextContent('服务器时间 GMT+2');
  const btn = screen.getByRole('button', { name: '切换到英文' });
  expect(tag.compareDocumentPosition(btn) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  unmount();
  const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
  mockApi({ 'GET /api/portal/auth/me': ANON, 'GET /api/ping': { body: { serverOffsetHours: '2' } } });
  renderAt('/login');
  await act(async () => {});
  expect(screen.queryByTestId('server-tz')).toBeNull();
  warn.mockRestore();
});

test('守卫：没登录打开 /me、/kyc 带着原页去登录页', async () => {
  mockApi({ 'GET /api/portal/auth/me': ANON });
  renderAt('/me?tab=1');
  await waitFor(() => expect(where()).toBe('/login?next=%2Fme%3Ftab%3D1'));
});

test('登录成功回原页；next 是外站地址时回首页', async () => {
  let signedIn = false;
  const calls = mockApi({
    'GET /api/portal/auth/me': () => (signedIn ? { body: ME } : ANON),
    'POST /api/portal/auth/login': () => {
      signedIn = true;
      return { body: { ok: true } };
    },
    'GET /api/portal/kyc': { body: { status: 'NONE', canEdit: true } },
  });
  renderAt('/login?next=%2Fme');
  await userEvent.type(await screen.findByLabelText('邮箱'), 'demo@example.invalid');
  await userEvent.type(screen.getByLabelText('密码'), 'Passw0rd!x');
  await userEvent.click(screen.getByRole('button', { name: /^登\s?录$/ }));
  await waitFor(() => expect(where()).toBe('/me'));
  expect(calls.find((c) => c.path.endsWith('/login'))?.body).toEqual({ email: 'demo@example.invalid', password: 'Passw0rd!x' });
});

test('登录：next=//evil.example 不跳外站', async () => {
  let signedIn = false;
  mockApi({
    'GET /api/portal/auth/me': () => (signedIn ? { body: ME } : ANON),
    'POST /api/portal/auth/login': () => {
      signedIn = true;
      return { body: { ok: true } };
    },
    'GET /api/portal/kyc': { body: { status: 'NONE', canEdit: true } },
  });
  renderAt('/login?next=%2F%2Fevil.example');
  await userEvent.type(await screen.findByLabelText('邮箱'), 'demo@example.invalid');
  await userEvent.type(screen.getByLabelText('密码'), 'Passw0rd!x');
  await userEvent.click(screen.getByRole('button', { name: /^登\s?录$/ }));
  await waitFor(() => expect(where()).toBe('/'));
});

test('登录失败（含锁定）统一一句；停用带客服邮箱', async () => {
  let n = 0;
  mockApi({
    'GET /api/portal/auth/me': ANON,
    'POST /api/portal/auth/login': () => (++n === 1 ? { status: 401, body: { code: 'BAD_CREDENTIALS' } } : { status: 403, body: { code: 'CUSTOMER_DISABLED' } }),
  });
  renderAt('/login');
  await userEvent.type(await screen.findByLabelText('邮箱'), 'demo@example.invalid');
  await userEvent.type(screen.getByLabelText('密码'), 'Passw0rd!x');
  await userEvent.click(screen.getByRole('button', { name: /^登\s?录$/ }));
  expect(await screen.findByTestId('login-error')).toHaveTextContent('邮箱或密码错误，或尝试太多次请稍后再试');
  await userEvent.click(screen.getByRole('button', { name: /^登\s?录$/ }));
  await waitFor(() => expect(screen.getByTestId('login-error')).toHaveTextContent('账号已停用，请联系客服 support@example.invalid'));
});

test('已登录打开登录页去首页；首页未认证显示"去认证"，点了进认证页第 1 步（资料）', async () => {
  mockApi({ 'GET /api/portal/auth/me': { body: ME }, 'GET /api/portal/kyc': { body: { status: 'NONE', canEdit: true } } });
  renderAt('/login');
  await waitFor(() => expect(where()).toBe('/'));
  expect(await screen.findByTestId('kyc-state')).toHaveTextContent('先完成身份认证');
  expect(screen.getByText('还没有 MT5 账号，认证通过后可以开户')).toBeInTheDocument();
  expect(screen.getByText('正在为你安排客户经理')).toBeInTheDocument();
  await userEvent.click(screen.getByTestId('go-kyc'));
  expect(await screen.findByTestId('kyc-form')).toBeInTheDocument();
  expect(screen.getByTestId('step-profile')).toBeInTheDocument();
});

test.each([
  [{ status: 'SUBMITTED' }, false, '认证审核中', '看进度'],
  [{ status: 'REJECTED', locked: false }, false, '认证没通过，请按原因补传', '去补件'],
  [{ status: 'REJECTED', locked: true }, false, '请联系客服 support@example.invalid', null],
  [{ status: 'REJECTED', locked: false }, true, '请联系客服', null],
  [{ status: 'REVOKED' }, false, '认证已撤销，请重新提交资料', '去认证'],
  [{ status: 'APPROVED' }, false, '已认证', null],
])('首页认证状态 %o kycLocked=%s → %s', async (kyc, kycLocked, text, btn) => {
  mockApi({ 'GET /api/portal/auth/me': { body: { ...ME, kycLocked } }, 'GET /api/portal/kyc': { body: { canEdit: false, ...kyc } } });
  renderAt('/');
  const alert = await screen.findByTestId('kyc-state');
  expect(alert).toHaveTextContent(text);
  if (btn) expect(alert.querySelector('button')).toHaveTextContent(btn);
  else expect(alert.querySelector('button')).toBeNull();
});

test('我的：客户号分段显示、可复制原值；客户经理显示销售姓名和工作邮箱；自然流量推荐人"无"', async () => {
  const writeText = vi.fn().mockResolvedValue(undefined);
  Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true });
  mockApi({
    'GET /api/portal/auth/me': { body: { ...ME, accountManager: { name: '王销售', email: 'sales@example.invalid' } } },
    'GET /api/portal/kyc': { body: { status: 'NONE', canEdit: true } },
  });
  renderAt('/me');
  expect(await screen.findByTestId('customer-no')).toHaveTextContent('C8M3 QZ7K D2X6');
  await userEvent.click(screen.getByRole('button', { name: '复制' }));
  expect(writeText).toHaveBeenCalledWith('C8M3QZ7KD2X6');
  expect(await screen.findByText('已复制客户号')).toBeInTheDocument();
  expect(screen.getByTestId('manager')).toHaveTextContent('王销售 · sales@example.invalid');
  const refRow = screen.getByText('推荐人').closest('tr');
  expect(refRow).toHaveTextContent('无');
});

test('我的：切深色主题写进浏览器并设 data-theme；退出接口失败也回登录页', async () => {
  mockApi({ 'GET /api/portal/auth/me': { body: ME }, 'GET /api/portal/kyc': { body: { status: 'NONE', canEdit: true } }, 'POST /api/portal/auth/logout': { status: 500 } });
  renderAt('/me');
  await userEvent.click(await screen.findByText('深色'));
  expect(localStorage.getItem('crm-portal-theme')).toBe('dark');
  expect(document.documentElement.dataset.theme).toBe('dark');
  await userEvent.click(screen.getByTestId('logout'));
  await waitFor(() => expect(where()).toBe('/login'));
});

/**
 * crm-portal-logout-race#1：退出前发出的请求（换页时的未读数）在服务器删掉会话之后才处理、回 401。
 * 401 比退出的回应先到（CI e2e portal-auth 红的那种顺序）或后到，都不能把"已退出"盖成"登录已过期"。
 */
for (const order of ['401 先到', '退出先到'] as const) {
  test(`退出竞态（${order}）：退出前发出的请求之后回 401，仍回 /login 并提示"已退出"，不提示"登录已过期"`, async () => {
    let releaseUnread!: () => void;
    let releaseLogout!: () => void;
    const unreadHeld = new Promise<void>((r) => (releaseUnread = r));
    const logoutHeld = new Promise<void>((r) => (releaseLogout = r));
    let holdUnread = false;
    let signedIn = true;
    const json = (status: number, body: unknown) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const path = String(input).split('?')[0];
        const method = init?.method ?? 'GET';
        if (method === 'POST' && path === '/api/portal/auth/logout') {
          signedIn = false; // 服务器先删会话……
          await logoutHeld; // ……回应晚点到
          return json(200, {});
        }
        if (path === '/api/portal/notices/unread' && holdUnread) {
          await unreadHeld; // 退出前发出、服务器删会话之后才处理
          return signedIn ? json(200, { unread: 0 }) : json(401, { code: 'NOT_SIGNED_IN' });
        }
        if (!signedIn) return json(401, { code: 'NOT_SIGNED_IN' });
        if (path === '/api/portal/auth/me') return json(200, ME);
        if (path === '/api/portal/kyc') return json(200, { status: 'NONE', canEdit: true });
        if (path === '/api/portal/notices/unread') return json(200, { unread: 0 });
        return json(404, { code: 'NOT_MOCKED' });
      }),
    );
    renderAt('/');
    await screen.findByTestId('kyc-state');
    holdUnread = true;
    await userEvent.click(within(screen.getByRole('navigation', { name: '主导航' })).getByRole('link', { name: '我的' }));
    await waitFor(() => expect(where()).toBe('/me'));
    await userEvent.click(await screen.findByTestId('logout'));
    if (order === '401 先到') {
      await act(async () => releaseUnread());
      await act(async () => releaseLogout());
    } else {
      await act(async () => releaseLogout());
      await waitFor(() => expect(where()).toBe('/login'));
      await act(async () => releaseUnread());
    }
    await waitFor(() => expect(where()).toBe('/login'));
    expect(await screen.findByTestId('logged-out')).toHaveTextContent('已退出登录');
    expect(screen.queryByTestId('expired')).toBeNull();
    expect(where()).toBe('/login');
  });
}

test('会话过期：已登录页面里接口回 401，带着原页去登录页并提示"登录已过期"', async () => {
  let expired = false;
  mockApi({
    'GET /api/portal/auth/me': () => (expired ? ANON : { body: ME }),
    'GET /api/portal/kyc': () => (expired ? ANON : { body: { status: 'NONE', canEdit: true } }),
  });
  renderAt('/');
  await screen.findByTestId('kyc-state');
  expired = true;
  await userEvent.click(within(screen.getByRole('navigation', { name: '主导航' })).getByRole('link', { name: '认证' }));
  await waitFor(() => expect(where()).toBe('/login?expired=1&next=%2Fkyc'));
  expect(await screen.findByTestId('expired')).toHaveTextContent('登录已过期，请重新登录');
});
