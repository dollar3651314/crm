import { render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { AppRoutes } from '../App';
import i18n from '../i18n';
import { ME, mockApi, type Reply } from '../test/mockApi';

// B5-6 IB 门户 › 邀请下级 IB：只给 IB 显示（R-07-01）；邀请链接 + 邀请记录（被邀请人打码、三种状态、不给驳回原因，AC-07-03、05、63）
// crm-funds-list#1：页面改名「推广链接」（原型 iblinks），多一张客户注册链接卡（/r/推广码，二维码 + 复制 + 推广码）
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
    'GET /api/portal/ib/invite-link': { body: { inviteCode: 'IV0123456789AB', promoCode: 'IB3FA9C21D' } },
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

test('R-07-01 不是 IB：导航里没有"推广链接""邀请下级 IB"', async () => {
  backend(false);
  renderAt('/');
  expect(await screen.findByRole('navigation', { name: '主导航' })).toBeInTheDocument();
  expect(screen.queryByText('邀请下级 IB')).not.toBeInTheDocument();
  expect(screen.queryByText('推广链接')).not.toBeInTheDocument();
});

test('不是 IB 直接打开 /invite：接口 404 NOT_IB → 写"推广链接只对 IB 开放"，不显示任何链接和二维码', async () => {
  backend(false, { 'GET /api/portal/ib/invite-link': { status: 404, body: { code: 'NOT_IB', message: '' } } });
  renderAt('/invite');
  expect(await screen.findByText('推广链接只对 IB 开放。')).toBeInTheDocument();
  expect(screen.queryByTestId('promo-url')).toBeNull();
  expect(screen.queryByTestId('invite-url')).toBeNull();
  expect(screen.queryByTestId('promo-qr')).toBeNull();
});

test('AC-07-03 AC-07-05 AC-07-63 IB：邀请链接 /ri/邀请码；邀请记录打码、待审核 / 已成为下级 IB / 未通过', async () => {
  backend(true);
  renderAt('/invite');
  expect(await screen.findByRole('heading', { level: 1, name: '推广链接' })).toBeInTheDocument();
  expect(screen.getByRole('button', { name: '推广链接' })).toBeInTheDocument();
  expect(screen.getByRole('heading', { level: 2, name: '邀请下级 IB' })).toBeInTheDocument();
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

test('crm-funds-list#1 IB 推广链接页：客户注册链接 /r/推广码（二维码内容就是这个链接、写出推广码、复制的是链接），邀请下级 IB 链接 /ri/邀请码 也有二维码和复制；英文界面', async () => {
  const writeText = vi.fn(() => Promise.resolve());
  vi.stubGlobal('navigator', { ...navigator, clipboard: { writeText } });
  backend(true);
  renderAt('/invite');
  const promoUrl = `${window.location.origin}/r/IB3FA9C21D`;
  expect(await screen.findByRole('heading', { level: 2, name: '客户注册链接' })).toBeInTheDocument();
  expect(screen.getByTestId('promo-url')).toHaveValue(promoUrl);
  expect(screen.getByTestId('promo-code')).toHaveTextContent('IB3FA9C21D');
  // 两张卡都有二维码（svg）；卡片顺序照原型：客户注册链接在前
  const cards = screen.getAllByTestId(/-card$/).map((c) => c.getAttribute('data-testid'));
  expect(cards).toEqual(['promo-card', 'invite-card']);
  expect(screen.getByTestId('promo-qr').querySelector('svg')).not.toBeNull();
  expect(screen.getByTestId('invite-qr').querySelector('svg')).not.toBeNull();
  expect(screen.getByRole('img', { name: '客户注册链接的二维码' })).toBeInTheDocument();
  expect(screen.getByTestId('promo-card')).toHaveTextContent('以手填的为准');
  screen.getByTestId('promo-copy').click();
  await waitFor(() => expect(writeText).toHaveBeenCalledWith(promoUrl));
  screen.getByTestId('invite-copy').click();
  await waitFor(() => expect(writeText).toHaveBeenLastCalledWith(`${window.location.origin}/ri/IV0123456789AB`));

  await i18n.changeLanguage('en');
  expect(await screen.findByRole('heading', { level: 1, name: 'Referral links' })).toBeInTheDocument();
  expect(screen.getByRole('heading', { level: 2, name: 'Client sign-up link' })).toBeInTheDocument();
  expect(screen.getByRole('heading', { level: 2, name: 'Invite a sub-IB' })).toBeInTheDocument();
});
