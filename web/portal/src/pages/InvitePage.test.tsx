import { render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { AppRoutes } from '../App';
import i18n from '../i18n';
import { ME, mockApi, type Reply } from '../test/mockApi';

// B5-6 IB 门户 › 邀请下级 IB：只给 IB 显示（R-07-01）；邀请链接 + 邀请记录（被邀请人打码、三种状态、不给驳回原因，AC-07-03、05、63）
vi.setConfig({ testTimeout: 30_000 });

const ROWS = [
  { invitee: 'D***', registeredAt: '2027-01-05 09:00:00', status: 'PENDING' },
  { invitee: 'E***', registeredAt: '2027-01-04 09:00:00', status: 'APPROVED' },
  { invitee: 'F***', registeredAt: '2027-01-03 09:00:00', status: 'REJECTED' },
];

function backend(isIb: boolean, routes: Record<string, Reply> = {}) {
  return mockApi({
    'GET /api/portal/auth/me': { body: { ...ME, isIb } },
    'GET /api/ping': { body: { serverDay: '2027-01-05', serverOffsetHours: 2 } },
    'GET /api/portal/ib/invite-link': { body: { inviteCode: 'IV0123456789AB' } },
    'GET /api/portal/ib/invites?size=20': { body: { items: ROWS, total: 3, size: 20, next: null, stats: {} } },
    ...routes,
  });
}

function renderAt(path: string) {
  return render(
    <Providers>
      <MemoryRouter initialEntries={[path]}>
        <AppRoutes />
      </MemoryRouter>
    </Providers>,
  );
}

beforeEach(async () => {
  localStorage.clear();
  await i18n.changeLanguage('zh-CN');
});
afterEach(() => vi.unstubAllGlobals());

test('R-07-01 不是 IB：导航里没有"邀请下级 IB"', async () => {
  backend(false);
  renderAt('/');
  expect(await screen.findByRole('navigation', { name: '主导航' })).toBeInTheDocument();
  expect(screen.queryByText('邀请下级 IB')).not.toBeInTheDocument();
});

test('AC-07-03 AC-07-05 AC-07-63 IB：邀请链接 /ri/邀请码；邀请记录打码、待审核 / 已成为下级 IB / 未通过', async () => {
  backend(true);
  renderAt('/invite');
  expect(await screen.findByRole('heading', { level: 1, name: '邀请下级 IB' })).toBeInTheDocument();
  expect(screen.getByRole('button', { name: '邀请下级 IB' })).toBeInTheDocument();
  expect(screen.getByTestId('invite-url')).toHaveValue(`${window.location.origin}/ri/IV0123456789AB`);
  const table = await screen.findByRole('table');
  expect(within(table).getByText('D***')).toBeInTheDocument();
  expect(within(table).getByText('待审核')).toBeInTheDocument();
  expect(within(table).getByText('已成为下级 IB')).toBeInTheDocument();
  expect(within(table).getByText('未通过')).toBeInTheDocument();
});

test('邀请链接落地 /ri/:code：按邀请码记（invite=），再去注册页', async () => {
  const calls = backend(false, {
    'GET /api/portal/auth/me': { status: 401, body: { code: 'NOT_SIGNED_IN' } },
    'GET /api/portal/auth/promo': { body: { ok: true } },
  });
  renderAt('/ri/IV0123456789AB');
  await waitFor(() => expect(calls.some((c) => c.path === '/api/portal/auth/promo?invite=IV0123456789AB')).toBe(true));
});
