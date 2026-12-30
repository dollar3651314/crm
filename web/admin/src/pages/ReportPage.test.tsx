import { render, screen, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { json, loggedIn } from '../testsupport/api';
import { LONG } from '../testsupport/user';
import { clearListState } from '../listState';

const FIN = { staffId: 7, name: '财务F', superAdmin: false, testAdmin: false, perms: ['ZJ-02'] };
const page = {
  items: [
    {
      serverDay: '2026-10-15', today: false, registrations: 2, kycApproved: 1, firstDeposits: 1,
      depositTotal: '100.12', withdrawTotal: null, netDeposit: '100.12', lots: null, commission: null,
    },
  ],
  total: 1,
  size: 10,
  next: null,
  stats: { registrations: 2, depositTotal: '100.12', withdrawTotal: null, netDeposit: '100.12', asOf: '09:30:00' },
};

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
  clearListState();
});
afterEach(() => vi.unstubAllGlobals());

test('AC-04-51 后台日报页：按服务器日显示，出金 / 手数 / 佣金为—；没有手续费列，金额两位小数', async () => {
  loggedIn({
    '/api/admin/reports/daily?size=10': () => json(page),
    '/api/admin/reports/daily?size=10&span=30d': () => json(page),
  }, FIN);
  render(<MemoryRouter initialEntries={['/report']}><Providers><App /></Providers></MemoryRouter>);

  expect(await screen.findByRole('heading', { level: 1, name: '日报' }, LONG)).toBeInTheDocument();
  expect(await screen.findByTestId('report-asof', {}, LONG)).toHaveTextContent('按服务器日；数据截至 09:30:00。');
  expect(await screen.findByText('2026-10-15', {}, LONG)).toBeInTheDocument();
  const table = screen.getByRole('table');
  for (const h of ['服务器日', '注册', '认证', '首次入金人数', '入金 USDT', '出金 USDT', '净入金 USDT', '手数', '佣金 USDT']) {
    expect(within(table).getAllByText(h).length).toBeGreaterThan(0);
  }
  expect(within(table).queryByText('手续费')).toBeNull();
  expect(within(table).getAllByText('100.12').length).toBeGreaterThan(0);
  expect(within(table).getAllByText('—').length).toBeGreaterThanOrEqual(3);
  expect(screen.getByTestId('report-note')).toHaveTextContent('入金按客户实付金额；手续费线下算账，日报不显示（FL-Q21 Amos 12-08）。');
});

test('B4-1 后台日报页：出金 USDT 显示已完成出金，净入金 = 入金 − 出金；手数 / 佣金仍为—', async () => {
  const withWithdraw = {
    ...page,
    items: [{ ...page.items[0], withdrawTotal: '40.00', netDeposit: '60.12' }],
    stats: { ...page.stats, withdrawTotal: '40.00', netDeposit: '60.12' },
  };
  loggedIn({
    '/api/admin/reports/daily?size=10': () => json(withWithdraw),
    '/api/admin/reports/daily?size=10&span=30d': () => json(withWithdraw),
  }, FIN);
  render(<MemoryRouter initialEntries={['/report']}><Providers><App /></Providers></MemoryRouter>);
  expect(await screen.findByText('2026-10-15', {}, LONG)).toBeInTheDocument();
  const table = screen.getByRole('table');
  expect(within(table).getByText('40.00')).toBeVisible();
  expect(within(table).getByText('60.12')).toBeVisible();
  expect(within(table).getAllByText('—').length).toBeGreaterThanOrEqual(2);
});
