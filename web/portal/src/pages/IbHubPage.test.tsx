import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, useLocation } from 'react-router-dom';
import { Providers } from '../Providers';
import { AppRoutes } from '../App';
import i18n from '../i18n';
import { ME, mockApi, type Reply } from '../test/mockApi';

// crm-proto-gap#1 第 5 项：手机底部第 4 格 IB 显示"IB"（入口页：佣金、推广链接、名下客户、我每手拿多少），别人显示"消息"；IB 从顶栏铃铛进消息（原型 外部门户.html tabbar）
vi.setConfig({ testTimeout: 30_000 });

function Where() {
  const loc = useLocation();
  return <output data-testid="where">{loc.pathname}</output>;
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

function backend(me: object, routes: Record<string, Reply> = {}) {
  return mockApi({
    'GET /api/portal/auth/me': { body: me },
    'GET /api/portal/kyc': { body: { status: 'APPROVED', canEdit: false } },
    'GET /api/ping': { body: { serverDay: '2027-01-05', serverOffsetHours: 2 } },
    'GET /api/portal/notices/unread': { body: { unread: 3 } },
    ...routes,
  });
}

const tabTexts = () => within(screen.getByTestId('tabbar')).getAllByRole('link').map((a) => a.textContent ?? '');

beforeEach(async () => {
  localStorage.clear();
  await i18n.changeLanguage('zh-CN');
});

test('IB：底部第 4 格是"IB"（没有"消息"）→ 点进 IB 入口页，四个入口；点"推广链接"进 /invite，底部"IB"仍高亮；铃铛照样有红点、进消息页', async () => {
  backend({ ...ME, isIb: true });
  renderAt('/');
  await waitFor(() => expect(tabTexts()).toEqual(['首页', '资金', '交易账号', 'IB', '我的']));
  expect(screen.queryByTestId('tab-unread')).toBeNull();
  expect(await screen.findByTestId('bell-unread')).toHaveTextContent('3');
  await userEvent.click(within(screen.getByTestId('tabbar')).getByRole('link', { name: 'IB' }));
  await waitFor(() => expect(screen.getByTestId('where')).toHaveTextContent(/^\/ib$/));
  expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('IB');
  expect(screen.getByTestId('ib-hub-commission')).toHaveTextContent('佣金');
  expect(screen.getByTestId('ib-hub-invite')).toHaveTextContent('推广链接');
  expect(screen.getByTestId('ib-hub-ibClients')).toHaveTextContent('名下客户');
  expect(screen.getByTestId('ib-hub-ibRates')).toHaveTextContent('我每手拿多少');
  expect(within(screen.getByTestId('tabbar')).getByRole('link', { name: 'IB' })).toHaveClass('active');
  await userEvent.click(screen.getByTestId('ib-hub-invite'));
  await waitFor(() => expect(screen.getByTestId('where')).toHaveTextContent('/invite'));
  expect(within(screen.getByTestId('tabbar')).getByRole('link', { name: 'IB' })).toHaveClass('active');
  for (const p of ['/commission', '/ib/clients', '/ib/rates']) expect(screen.getByTestId('tabbar').querySelector(`a[href="${p}"]`)).toBeNull();
  await userEvent.click(screen.getByTestId('bell'));
  await waitFor(() => expect(screen.getByTestId('where')).toHaveTextContent('/messages'));
});

test('不是 IB：底部第 4 格是"消息"（带红点），没有"IB"；直接打开 /ib 只看到"这个页面只对 IB 开放"和回总览，不列入口', async () => {
  backend({ ...ME, isIb: false });
  const r = renderAt('/');
  await waitFor(() => expect(tabTexts().map((x) => x.replace(/\d+$/, ''))).toEqual(['首页', '资金', '交易账号', '消息', '我的']));
  expect(await screen.findByTestId('tab-unread')).toHaveTextContent('3');
  expect(screen.getByTestId('tabbar').querySelector('a[href="/ib"]')).toBeNull();
  r.unmount();
  renderAt('/ib');
  expect(await screen.findByTestId('ib-hub-not-ib')).toHaveTextContent('这个页面只对 IB 开放');
  expect(screen.queryByTestId('ib-hub-invite')).toBeNull();
  await userEvent.click(screen.getByRole('button', { name: '回总览' }));
  await waitFor(() => expect(screen.getByTestId('where')).toHaveTextContent(/^\/$/));
});

test('英文：IB 入口页和底部"IB"', async () => {
  await i18n.changeLanguage('en');
  backend({ ...ME, isIb: true });
  renderAt('/ib');
  expect(await screen.findByTestId('ib-hub-invite')).toHaveTextContent('Referral links');
  expect(screen.getByTestId('ib-hub-invite')).toHaveTextContent('Referral links and codes to share');
  await waitFor(() => expect(tabTexts()[3]).toBe('IB'));
});

// 界面改版 PR2（需求说明后端展示项第 3 节）：IB 首页概览——近 14 天每日佣金折线和合计、名下交易账号、本月入金（净入金、几个客户）、本月手数较上月同期、本月佣金
const OVERVIEW = {
  monthCommission: '587.40',
  daily: Array.from({ length: 14 }, (_, i) => ({ serverDay: `2027-01-${String(i + 7).padStart(2, '0')}`, amount: i === 13 ? '20.00' : '10.00' })),
  sum14: '150.00',
  monthDeposit: '28000.00',
  depositCustomers: 4,
  lots: '143.40',
  lotsPrev: '121.53',
  lotsChangePct: '18.0',
  accountCount: 6,
  snapshotAt: '14:30:05',
};

test('界面改版 PR2 IB 首页概览：四张数字卡、14 天折线（最后一天最高）和合计、截至时刻；入口照旧在下面', async () => {
  const calls = backend({ ...ME, isIb: true }, { 'GET /api/portal/ib/overview': { body: OVERVIEW } });
  renderAt('/ib');
  const ov = await screen.findByTestId('ib-overview');
  await waitFor(() => expect(within(ov).getByTestId('ib-ov-accounts')).toHaveTextContent('名下交易账号6含经下级 IB 的'));
  expect(within(ov).getByTestId('ib-ov-deposit')).toHaveTextContent('本月入金28,000.00USDT · 净入金，4 个客户');
  expect(within(ov).getByTestId('ib-ov-lots')).toHaveTextContent('本月手数143.40较上月同期 ▲ 18.0%');
  expect(within(ov).getByTestId('ib-ov-lots-chg')).toHaveClass('pos');
  expect(within(ov).getByTestId('ib-ov-commission')).toHaveTextContent('本月佣金587.40USDT · 已结算 + 待结算');
  const trend = within(ov).getByTestId('ib-ov-trend');
  expect(trend).toHaveTextContent('01-07 ~ 01-20');
  expect(trend).toHaveTextContent('合计 150.00');
  const d = trend.querySelector('path')?.getAttribute('d') ?? '';
  expect(d.split('L')).toHaveLength(14);
  expect(d.endsWith('L100.00,4.00')).toBe(true);
  expect(ov).toHaveTextContent('截至 14:30（服务器时间）');
  expect(screen.getByTestId('ib-hub-commission')).toBeInTheDocument();
  expect(ov.compareDocumentPosition(screen.getByTestId('ib-hub-commission')) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  expect(calls.filter((c) => c.path === '/api/portal/ib/overview')).toHaveLength(1);
});

test('界面改版 PR2 IB 首页概览：上月同期 0 写"—"、负的净入金标红；取不到写"加载失败，点刷新重试"和"—"，点刷新再取', async () => {
  let fail = true;
  backend({ ...ME, isIb: true }, {
    'GET /api/portal/ib/overview': () => (fail ? { status: 500, body: { code: 'INTERNAL' } } : { body: { ...OVERVIEW, lotsChangePct: null, monthDeposit: '-50.00' } }),
  });
  renderAt('/ib');
  const ov = await screen.findByTestId('ib-overview');
  await waitFor(() => expect(ov).toHaveTextContent('加载失败，点刷新重试'));
  expect(within(ov).getByTestId('ib-ov-commission')).toHaveTextContent('本月佣金—');
  fail = false;
  await userEvent.click(within(ov).getByTestId('ib-ov-refresh'));
  await waitFor(() => expect(within(ov).getByTestId('ib-ov-lots')).toHaveTextContent('较上月同期 —'));
  expect(within(ov).getByTestId('ib-ov-deposit').querySelector('b')).toHaveClass('neg');
  expect(within(ov).getByTestId('ib-ov-deposit')).toHaveTextContent('-50.00');
});
