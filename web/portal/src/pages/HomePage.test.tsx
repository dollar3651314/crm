import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { AppRoutes } from '../App';
import i18n from '../i18n';
import { ME, mockApi, type Call, type Reply } from '../test/mockApi';

// 首页 MT5 卡片（待统一修复 B16）：已认证后不再写"认证通过后可以开户"，改成去开户 / 看账号
vi.setConfig({ testTimeout: 30000 });

function backend(kyc: Reply, accounts: Reply): Call[] {
  return mockApi({
    'GET /api/portal/auth/me': { body: ME },
    'GET /api/ping': { body: { serverDay: '2026-12-16', serverOffsetHours: 2 } },
    'GET /api/portal/kyc': kyc,
    'GET /api/portal/accounts': accounts,
    'GET /api/portal/accounts/types': { body: { items: [] } },
    'GET /api/portal/leverage': { body: { orders: [] } },
  });
}

const renderHome = () =>
  render(
    <Providers>
      <MemoryRouter initialEntries={['/']}>
        <AppRoutes />
      </MemoryRouter>
    </Providers>,
  );

beforeEach(async () => {
  localStorage.clear();
  await i18n.changeLanguage('zh-CN');
});
afterEach(() => vi.unstubAllGlobals());

test('AC-03-04 没认证：MT5 卡片写"认证通过后可以开户"，不读账号', async () => {
  const calls = backend({ body: { status: 'NONE', canEdit: true } }, { body: { accounts: [], orders: [], paused: false } });
  renderHome();
  expect(await screen.findByTestId('home-mt5')).toHaveTextContent('还没有 MT5 账号，认证通过后可以开户');
  expect(calls.some((c) => c.path === '/api/portal/accounts')).toBe(false);
});

test('已认证、没有账号：不再写"认证通过后可以开户"，给"去开户"，点了去交易账号页', async () => {
  backend({ body: { status: 'APPROVED', canEdit: false } }, { body: { accounts: [], orders: [], paused: false } });
  renderHome();
  const card = await screen.findByTestId('home-mt5');
  expect(card).toHaveTextContent('还没有 MT5 账号');
  expect(card).not.toHaveTextContent('认证通过后可以开户');
  await userEvent.click(screen.getByTestId('home-mt5-go'));
  expect(await screen.findByRole('heading', { level: 1, name: 'MT5 交易账号' })).toBeInTheDocument();
});

test('已认证、有账号：写个数（不算已停用的）和"看账号"', async () => {
  backend(
    { body: { status: 'APPROVED', canEdit: false } },
    { body: { accounts: [{ login: 1, status: 'ACTIVE' }, { login: 2, status: 'ACTIVE' }, { login: 3, status: 'DISABLED' }], orders: [], paused: false } },
  );
  renderHome();
  expect(await screen.findByTestId('home-mt5-go')).toHaveTextContent('看账号');
  expect(screen.getByTestId('home-mt5')).toHaveTextContent('2 个 MT5 账号');
});

// 界面改版 PR1b（#362 审查 🟡1）：认证状态带要做的事时就是"现在最该做的事"卡（.home-todo），已认证没事可做时是普通的一条；钱包卡是渐变蓝那张（.home-wallet）
test('没认证：认证状态是"现在最该做的事"卡（一张卡一个按钮）；钱包卡用渐变蓝样式', async () => {
  backend({ body: { status: 'NONE', canEdit: true } }, { body: { accounts: [], orders: [], paused: false } });
  renderHome();
  const kyc = await screen.findByTestId('kyc-state');
  expect(kyc).toHaveClass('home-todo');
  expect(kyc.querySelectorAll('button')).toHaveLength(1);
  expect(screen.getByTestId('wallet').closest('.ant-card')).toHaveClass('home-wallet');
});

test('已认证：认证状态不是待办卡', async () => {
  backend({ body: { status: 'APPROVED', canEdit: false } }, { body: { accounts: [], orders: [], paused: false } });
  renderHome();
  const kyc = await screen.findByTestId('kyc-state');
  expect(kyc).not.toHaveClass('home-todo');
});

// 界面改版 PR2（需求说明后端展示项第 3 节 Q6）：MT5 卡的浮动盈亏 = 各正常账号 floatingPl 相加；涨绿 + 号、跌红 − 号；全部取不到 "—"；老后端没有这个字段不显示
test('界面改版 PR2 首页 MT5 卡浮动盈亏：正常账号相加（停用的、取不到的不加，按分加不出尾巴）；正的绿色带 +，负的红色带 −', async () => {
  backend(
    { body: { status: 'APPROVED', canEdit: false } },
    { body: { accounts: [{ login: 1, status: 'ACTIVE', floatingPl: '0.10' }, { login: 2, status: 'ACTIVE', floatingPl: '0.20' }, { login: 3, status: 'ACTIVE', floatingPl: null }, { login: 4, status: 'DISABLED', floatingPl: '999.00' }], orders: [], paused: false } },
  );
  renderHome();
  const pl = await screen.findByTestId('home-mt5-pl');
  expect(pl).toHaveTextContent('浮动盈亏 +0.30 USDT');
  expect(pl.querySelector('b')).toHaveClass('pos');
});

test('界面改版 PR2 首页 MT5 卡浮动盈亏：亏损红色带 −（千分位）；全部取不到写"—"；老后端没有 floatingPl 不显示这一行', async () => {
  backend({ body: { status: 'APPROVED', canEdit: false } }, { body: { accounts: [{ login: 1, status: 'ACTIVE', floatingPl: '-1234.5' }], orders: [], paused: false } });
  const r = renderHome();
  const pl = await screen.findByTestId('home-mt5-pl');
  expect(pl).toHaveTextContent('浮动盈亏 −1,234.50 USDT');
  expect(pl.querySelector('b')).toHaveClass('neg');
  r.unmount();
  vi.unstubAllGlobals();
  backend({ body: { status: 'APPROVED', canEdit: false } }, { body: { accounts: [{ login: 1, status: 'ACTIVE', floatingPl: null }], orders: [], paused: false } });
  const r2 = renderHome();
  expect(await screen.findByTestId('home-mt5-pl')).toHaveTextContent('浮动盈亏 — USDT');
  r2.unmount();
  vi.unstubAllGlobals();
  backend({ body: { status: 'APPROVED', canEdit: false } }, { body: { accounts: [{ login: 1, status: 'ACTIVE' }], orders: [], paused: false } });
  renderHome();
  expect(await screen.findByTestId('home-mt5-go')).toHaveTextContent('看账号');
  expect(screen.queryByTestId('home-mt5-pl')).toBeNull();
});
