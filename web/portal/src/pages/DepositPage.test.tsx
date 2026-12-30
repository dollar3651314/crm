import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { AppRoutes } from '../App';
import i18n from '../i18n';
import { ME, mockApi, type Call, type Reply } from '../test/mockApi';

// 门户 › 入金（B3-1 前端半）。后端状态机（开关、8 并发只取一次、TopUP 恢复重试）由 crm-app 的 DepositAddressDbTest 管；
// 这里只验页面：未认证不给地址、开关关给原因、开地址失败可重试、成功显示地址且能切链；最近入金读资金记录接口（crm-funds-list#1 B）。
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

test('AC-04-03 开关关：页面隐藏地址并显示暂停原因（后台开关的操作与审计由 MtPage.test.tsx 覆盖）', async () => {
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

const NO_RECORDS: Reply = { body: { items: [], total: 0, truncated: false, stats: { count: 0, depositSum: '0.00', depositCount: 0, withdrawSum: '0.00', withdrawCount: 0, net: '0.00', from: '2026-11-17', to: '2026-12-16' } } };

test('AC-04-02 已认证正常态：默认 TRC20 地址可复制；切到 ERC20 请求对应链；近 30 天没有入金时最近入金显示空态', async () => {
  const calls = backend({
    'GET /api/portal/fund-records?span=30d&kind=DEPOSIT': NO_RECORDS,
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

test('crm-funds-list#1 B 最近入金：读资金记录接口（只要入金、近 30 天），列最近 5 笔（金额、链、状态、时间）；"查看全部"去资金记录页', async () => {
  const dep = (amount: string, state: string, at: string) => ({ kind: 'DEPOSIT', type: 'DEPOSIT', status: 'RECEIVED', state, amount, login: null, toLogin: null, chain: 'TRC20', note: null, createdAt: at });
  const items = [dep('100.00', 'DONE', '2026-12-16T07:00:00'), dep('50.00', 'REVERSED', '2026-12-15T07:00:00'),
    ...[1, 2, 3, 4].map((i) => dep(`${i}.00`, 'DONE', `2026-12-0${i}T07:00:00`))];
  const calls = backend({
    'GET /api/portal/deposit/address?chain=TRC20': { body: { chain: 'TRC20', enabled: true, address: 'TAddrTRC20', coin: 'USDT' } },
    'GET /api/portal/fund-records?span=30d&kind=DEPOSIT': { body: { items, total: 6, truncated: false, stats: { count: 6, depositSum: '160.00', depositCount: 5, withdrawSum: '0.00', withdrawCount: 0, net: '160.00', from: '2026-11-17', to: '2026-12-16' } } },
    'GET /api/portal/fund-records': NO_RECORDS,
  });
  renderAt();
  const rows = await screen.findAllByTestId('dep-recent-row');
  expect(rows).toHaveLength(5);
  expect(rows[0]).toHaveTextContent('+100.00 USDT');
  expect(rows[0]).toHaveTextContent('TRC20');
  expect(rows[0]).toHaveTextContent('已完成');
  expect(rows[0]).toHaveTextContent('2026-12-16 07:00:00');
  expect(rows[1]).toHaveTextContent('已冲正');
  expect(screen.getByTestId('dep-recent')).not.toHaveTextContent('下一批');
  expect(calls.some((c) => c.path === '/api/portal/fund-records?span=30d&kind=DEPOSIT')).toBe(true);
  await userEvent.click(screen.getByTestId('dep-recent-all'));
  expect(await screen.findByRole('heading', { level: 1, name: '资金记录' })).toBeInTheDocument();
});

// crm-proto-gap-2 新 14："等待确认，请不要重复转账"只在有在途入金（到了还没入账）时显示；读失败当没有（不挡地址）
describe('crm-proto-gap-2 新 14 在途入金提示', () => {
  const base = {
    'GET /api/portal/fund-records?span=30d&kind=DEPOSIT': NO_RECORDS,
    'GET /api/portal/deposit/address?chain=TRC20': { body: { chain: 'TRC20', enabled: true, address: 'TAddrTRC20', coin: 'USDT' } },
  };
  test('没有在途：不显示提示（以前常驻显示）', async () => {
    const calls = backend({ ...base, 'GET /api/portal/deposit/in-transit': { body: { count: 0 } } });
    renderAt();
    expect(await screen.findByTestId('dep-address')).toHaveTextContent('TAddrTRC20');
    await waitFor(() => expect(calls.some((c) => c.path === '/api/portal/deposit/in-transit')).toBe(true));
    await screen.findByTestId('dep-recent-empty');
    expect(screen.queryByTestId('dep-wait')).toBeNull();
  });
  test('有 2 笔在途：显示"请不要重复转账"并写笔数', async () => {
    backend({ ...base, 'GET /api/portal/deposit/in-transit': { body: { count: 2 } } });
    renderAt();
    const hint = await screen.findByTestId('dep-wait');
    expect(hint).toHaveTextContent('有 2 笔入金已经到账、正在核对');
    expect(hint).toHaveTextContent('请不要重复转账');
  });
  test('读在途失败：不显示提示，地址照常', async () => {
    backend({ ...base, 'GET /api/portal/deposit/in-transit': { status: 500, body: { code: 'BOOM' } } });
    renderAt();
    expect(await screen.findByTestId('dep-address')).toHaveTextContent('TAddrTRC20');
    await screen.findByTestId('dep-recent-empty');
    expect(screen.queryByTestId('dep-wait')).toBeNull();
  });
  test('未认证：不请求在途接口', async () => {
    const calls = backend({}, { body: { status: 'NONE', canEdit: true } });
    renderAt();
    await screen.findByTestId('dep-need-kyc');
    expect(calls.some((c) => c.path.startsWith('/api/portal/deposit/'))).toBe(false);
  });
});
