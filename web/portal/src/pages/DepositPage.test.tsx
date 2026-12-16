import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { AppRoutes } from '../App';
import i18n from '../i18n';
import { ME, mockApi, type Call, type Reply } from '../test/mockApi';

// 门户 › 入金（B3-1 前端半）。后端状态机（开关、8 并发只取一次、TopUP 恢复重试）由 crm-app 的 DepositAddressDbTest 管；
// 这里只验页面：未认证不给地址、开关关给原因、开地址失败可重试、成功显示地址且能切链，以及最近入金本块只做空态。
vi.setConfig({ testTimeout: 30_000 });

const APPROVED = { status: 'APPROVED', canEdit: false, decidedAtUtc: '2026-12-16T08:00:00' };
const disabledReply: Reply = { body: { chain: 'TRC20', enabled: false, reason: 'TopUP 维护中', address: null, coin: null } };

function backend(routes: Record<string, Reply> = {}, kyc: Reply = { body: APPROVED }): Call[] {
  return mockApi({
    'GET /api/portal/auth/me': { body: ME },
    'GET /api/ping': { body: { serverDay: '2026-12-16', serverOffsetHours: 2 } },
    'GET /api/portal/kyc': kyc,
    ...routes,
  });
}

function renderAt(path = '/deposit') {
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

test('AC-04-02 未认证：只显示认证引导，不请求地址接口；点“去认证”进认证页', async () => {
  const calls = backend({}, { body: { status: 'NONE', canEdit: true } });
  renderAt();
  expect(await screen.findByTestId('dep-need-kyc')).toHaveTextContent('认证通过后才能入金');
  await userEvent.click(screen.getByTestId('dep-go-kyc'));
  expect(await screen.findByRole('heading', { level: 1, name: '身份认证' })).toBeInTheDocument();
  await waitFor(() => {
    expect(calls.some((c) => c.path.startsWith('/api/portal/deposit/address'))).toBe(false);
  });
});

test('AC-04-03 开关关：页面隐藏地址并显示暂停原因（后台开关的操作与审计由 DepositSwitchPage.test.tsx 覆盖）', async () => {
  backend({ 'GET /api/portal/deposit/address': disabledReply });
  renderAt();
  const paused = await screen.findByTestId('dep-paused');
  expect(paused).toHaveTextContent('入金暂时暂停');
  expect(paused).toHaveTextContent('TopUP 维护中');
  await waitFor(() => expect(screen.queryByTestId('dep-address')).toBeNull());
});

test('AC-04-04 开地址失败：提示“暂时取不到”并给重新获取；重取成功后显示地址', async () => {
  let failed = true;
  const calls = backend({
    'GET /api/portal/deposit/address': () =>
      failed
        ? { status: 502, body: { code: 'ADDRESS_TEMPORARY', message: '稍后重试' } }
        : { body: { chain: 'TRC20', enabled: true, address: 'TXyzDemoAddress0001', coin: 'USDT' } },
  });
  renderAt();
  const err = await screen.findByTestId('dep-error');
  expect(err).toHaveTextContent('暂时取不到入金地址');
  failed = false;
  await userEvent.click(screen.getByTestId('dep-retry'));
  const addr = await screen.findByTestId('dep-address');
  expect(addr).toHaveTextContent('TXyzDemoAddress0001');
  expect(calls.filter((c) => c.method === 'GET' && c.path.startsWith('/api/portal/deposit/address'))).toHaveLength(2);
});

test('AC-04-02 已认证正常态：默认 TRC20 地址可复制；切到 ERC20 请求对应链；最近入金本块只显示空态', async () => {
  const calls = backend({
    'GET /api/portal/deposit/address?chain=TRC20': { body: { chain: 'TRC20', enabled: true, address: 'TAddrTRC20', coin: 'USDT' } },
    'GET /api/portal/deposit/address?chain=ERC20': { body: { chain: 'ERC20', enabled: true, address: 'EAddrERC20', coin: 'USDT' } },
  });
  renderAt();
  const addr = await screen.findByTestId('dep-address');
  expect(addr).toHaveTextContent('TAddrTRC20');
  await userEvent.click(screen.getByTestId('dep-copy'));
  await userEvent.click(screen.getByText('ERC20（以太坊）'));
  expect(await screen.findByTestId('dep-address')).toHaveTextContent('EAddrERC20');
  expect(calls.some((c) => c.method === 'GET' && c.path === '/api/portal/deposit/address?chain=ERC20')).toBe(true);
  expect(await screen.findByTestId('dep-recent-empty')).toHaveTextContent('还没有入金记录');
});
