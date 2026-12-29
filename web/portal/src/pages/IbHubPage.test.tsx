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
