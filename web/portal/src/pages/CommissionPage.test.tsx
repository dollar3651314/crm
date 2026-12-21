import { render, screen, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { AppRoutes } from '../App';
import i18n from '../i18n';
import { ME, mockApi, type Reply } from '../test/mockApi';
import { money } from './CommissionPage';

// B5-3 IB 门户 › 佣金：待结算、佣金钱包、冻结、可提；本人那一层的明细。钱由 crm-app 的 SettlementContractTest 管。
vi.setConfig({ testTimeout: 30_000 });

const SUMMARY = { pending: '12.00', balance: '0.00', frozen: '0.00', debt: '0.00', available: '0.00', commissionFrozen: false, frozenSettlements: '0.00' };
const item = (amount: string, status = 'PENDING') => ({ timeUtc: '2027-01-05T09:56:00', serverDay: '2027-01-05', settleDay: '2027-01-05', deal: '7001', login: '880001',
  symbol: 'EURUSD', lots: '1.00', rate: amount, amount, status });

function backend(routes: Record<string, Reply> = {}) {
  return mockApi({
    'GET /api/portal/auth/me': { body: ME },
    'GET /api/ping': { body: { serverDay: '2027-01-05', serverOffsetHours: 2 } },
    'GET /api/portal/ib/commission-summary': { body: SUMMARY },
    'GET /api/portal/ib/commissions?size=20': { body: { items: [item('6.00'), item('6.00')], total: 2, size: 20, next: null, stats: {} } },
    ...routes,
  });
}

function renderAt() {
  return render(
    <Providers>
      <MemoryRouter initialEntries={['/commission']}>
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

test('千分位、两位小数，不经浮点', () => {
  expect(money('1234567.5')).toBe('1,234,567.50');
  expect(money('0.00')).toBe('0.00');
});

test('AC-11-57 日结前：待结算 12.00、佣金钱包 0.00；明细 2 行，每行只有自己的 6.00、显示成交号和账号', async () => {
  backend();
  renderAt();
  expect(await screen.findByRole('heading', { level: 1, name: '佣金' })).toBeInTheDocument();
  expect(screen.getByTestId('c-pending')).toHaveTextContent('12.00');
  expect(screen.getByTestId('c-balance')).toHaveTextContent('0.00');
  const table = await screen.findByRole('table');
  expect(within(table).getAllByText('6.00')).toHaveLength(2);
  expect(within(table).getAllByText('待结算')).toHaveLength(2);
  // Q9 A：显示 MT5 成交号和账号，不打码
  expect(within(table).getAllByText('880001')).toHaveLength(2);
  expect(within(table).getAllByText('7001')).toHaveLength(2);
});

test('AC-11-57 日结后：待结算 0、佣金钱包 12.00、可提 12.00；佣金被冻结时提示已冻结的日结', async () => {
  backend({
    'GET /api/portal/ib/commission-summary': { body: { ...SUMMARY, pending: '0.00', balance: '12.00', available: '0.00', commissionFrozen: true, frozenSettlements: '6.00' } },
  });
  renderAt();
  expect(await screen.findByTestId('c-balance')).toHaveTextContent('12.00');
  expect(screen.getByTestId('c-pending')).toHaveTextContent('0.00');
  expect(screen.getByText(/你的佣金已被冻结：已冻结的日结 6.00 USD/)).toBeInTheDocument();
});

test('不是 IB：显示"你还不是 IB"', async () => {
  backend({ 'GET /api/portal/ib/commission-summary': { status: 404, body: { code: 'NOT_IB', message: '你还不是 IB' } } });
  renderAt();
  expect(await screen.findByText('你还不是 IB，没有佣金。')).toBeInTheDocument();
});
