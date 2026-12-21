import { render, screen, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { json, loggedIn } from '../testsupport/api';
import { LONG } from '../testsupport/user';
import { clearListState } from '../listState';

const LEAD = { staffId: 21, name: '主管M1', superAdmin: false, testAdmin: false, perms: ['XS-01'] };
const FIN = { staffId: 7, name: '财务F', superAdmin: false, testAdmin: false, perms: ['ZJ-02'] };

/** AC-12-02：Rina 当天 14:00 从张三转给李四，两行相加 = 合计 */
const board = {
  day: '2026-12-09',
  today: false,
  asOf: null,
  snapshot: true,
  scope: 'TEAM',
  totals: { deposit: '300.00', withdraw: '100.00', netDeposit: '200.00', lots: '3.00', newAccounts: 0, firstDeposits: 1 },
  rows: [
    { salesId: 31, salesName: '张三', teams: ['一组'], deposit: '300.00', withdraw: '0.00', netDeposit: '300.00', lots: '1.00', newAccounts: 0, firstDeposits: 1 },
    { salesId: 32, salesName: '李四', teams: ['一组'], deposit: '0.00', withdraw: '100.00', netDeposit: '-100.00', lots: '2.00', newAccounts: 0, firstDeposits: 0 },
  ],
};

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
  clearListState();
});
afterEach(() => vi.unstubAllGlobals());

test('AC-12-02 业绩页：主管看本团队，每人一行加合计行，合计 = 两行相加', async () => {
  const f = loggedIn({ '/api/admin/perf/board': () => json(board) }, LEAD);
  render(<MemoryRouter initialEntries={['/perf']}><Providers><App /></Providers></MemoryRouter>);

  expect(await screen.findByRole('heading', { level: 1, name: '业绩' }, LONG)).toBeInTheDocument();
  expect(await screen.findByText('张三', {}, LONG)).toBeInTheDocument();
  expect(screen.getByTestId('perf-sub')).toHaveTextContent('2026-12-09（服务器日），按事件时刻记给当时的销售。 范围：本团队（当前成员）。');
  const table = screen.getByRole('table');
  expect(within(table).getByText('李四')).toBeInTheDocument();
  expect(within(table).getByText('-100.00')).toBeInTheDocument();
  const total = screen.getByTestId('perf-total');
  expect(within(total).getByText('合计')).toBeInTheDocument();
  expect(within(total).getByText('200.00')).toBeInTheDocument();
  expect(within(total).getByText('3.00')).toBeInTheDocument();
  expect(screen.queryByTestId('perf-not-ready')).toBeNull();
  expect(f.mock.calls.some(([u]) => u === '/api/admin/perf/board')).toBe(true);
});

test('B5-9 业绩页：前一天还没生成时提示；待分配池单独一行', async () => {
  const notReady = {
    ...board,
    snapshot: false,
    scope: 'ALL',
    rows: [{ salesId: null, salesName: null, teams: [], deposit: '50.00', withdraw: '0.00', netDeposit: '50.00', lots: '0.00', newAccounts: 1, firstDeposits: 0 }],
    totals: { deposit: '50.00', withdraw: '0.00', netDeposit: '50.00', lots: '0.00', newAccounts: 1, firstDeposits: 0 },
  };
  loggedIn({ '/api/admin/perf/board': () => json(notReady) }, LEAD);
  render(<MemoryRouter initialEntries={['/perf']}><Providers><App /></Providers></MemoryRouter>);

  expect(await screen.findByTestId('perf-not-ready', {}, LONG)).toHaveTextContent('这一天的业绩还没生成');
  expect(screen.getByText('待分配池')).toBeInTheDocument();
  expect(screen.queryByTestId('perf-total')).toBeNull();
});

test('XS-01 业绩页：没有权限点看不到数据，也不发请求', async () => {
  const f = loggedIn({}, FIN);
  render(<MemoryRouter initialEntries={['/perf']}><Providers><App /></Providers></MemoryRouter>);
  expect(await screen.findByText('没有权限', {}, LONG)).toBeInTheDocument();
  expect(f.mock.calls.some(([u]) => String(u).startsWith('/api/admin/perf'))).toBe(false);
});
