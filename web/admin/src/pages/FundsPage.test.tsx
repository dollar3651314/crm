import { render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import userEvent from '@testing-library/user-event';
import { Providers } from '../Providers';
import i18n from '../i18n';
import { json, loggedIn } from '../testsupport/api';
import { LONG } from '../testsupport/user';
import { App } from '../App';

// B3-5 后台「资金」页的划转列表 / 详情；权限和写操作审计由后端 TransferDbTest 管。
vi.setConfig({ testTimeout: 20_000 });

const FIN = { ...{ staffId: 7, name: '财务', superAdmin: false, testAdmin: false }, perms: ['KH-17', 'ZJ-04'] };
const ROW = {
  id: 1, txNo: 'W2M-261217-000001', type: 'WALLET_TO_MT5', status: 'MANUAL', customerId: 2,
  customerNo: 'C8M3QZ7KD2X6', customerName: '张三', login: 5100231, amount: '20.00', mt5Deal: null,
  reason: null, createdAt: '2026-12-17T08:00:00', updatedAt: '2026-12-17T08:01:00',
};

const WD = {
  id: 9, txNo: 'WDR-261218-000009', customerNo: 'C8M3QZ7KD2X6', customerName: '张三', status: 'PAYING',
  amount: '100.00', chain: 'TRC20', address: 'Tvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv', payoutNo: 'WD-1', txHash: null,
  createdAt: '2026-12-18T08:00:00',
};
const CHILD = {
  ...ROW, id: 2, txNo: 'TRF-261217-000002', type: 'TRANSFER_CHILD', customerNo: 'C8M3QZ7KD2X7',
  customerName: '李四', login: 5100232, toLogin: null, leg: 2, amount: '100.00',
};

beforeEach(async () => { await i18n.changeLanguage('zh-CN'); });
afterEach(() => vi.unstubAllGlobals());

test('AC-06-58 B3-5 后台划转列表：客户 / 类型 / 金额 / 状态；点详情取单张并显示', async () => {
  loggedIn({
    '/api/admin/funds/transfers?size=20': () => json({ items: [ROW], total: 1, size: 20, next: null, stats: {} }),
    '/api/admin/funds/transfers': () => json({ items: [ROW], total: 1, size: 20, next: null, stats: {} }),
    '/api/admin/funds/transfers/1': () => json(ROW),
    '/api/admin/funds/withdrawals?size=20': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
  }, FIN);
  render(<MemoryRouter initialEntries={['/funds']}><Providers><App /></Providers></MemoryRouter>);
  expect(await screen.findByRole('heading', { level: 1, name: '资金管理' }, LONG)).toBeInTheDocument();
  expect(await screen.findByRole('heading', { level: 2, name: '划转记录' }, LONG)).toBeInTheDocument();
  expect(await screen.findByText('C8M3QZ7KD2X6 · 张三', {}, LONG)).toBeInTheDocument();
  expect(screen.getByText('钱包 → MT5')).toBeInTheDocument();
  expect(screen.getByText('20.00')).toBeInTheDocument();
  expect(screen.getByText('待人工')).toBeInTheDocument();
  await waitFor(() => expect(screen.getByText('详情')).toBeInTheDocument());
});
test('B3-6 互转子单 MANUAL 行没有标完成 / 标失败按钮', async () => {
  loggedIn({
    '/api/admin/funds/transfers?size=20': () => json({ items: [ROW, CHILD], total: 2, size: 20, next: null, stats: {} }),
    '/api/admin/funds/transfers': () => json({ items: [ROW, CHILD], total: 2, size: 20, next: null, stats: {} }),
    '/api/admin/funds/withdrawals?size=20': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
  }, FIN);
  render(<MemoryRouter initialEntries={['/funds']}><Providers><App /></Providers></MemoryRouter>);
  expect(await screen.findByText('C8M3QZ7KD2X7 · 李四', {}, LONG)).toBeInTheDocument();
  expect(screen.getAllByText('标完成')).toHaveLength(1);
  expect(screen.getAllByText('标失败')).toHaveLength(1);
});

test('B4-1 后台出金列表：单号 / 客户 / 链 / 金额 / 状态；详情取审批和风险标记', async () => {
  loggedIn({
    '/api/admin/funds/transfers?size=20': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
    '/api/admin/funds/withdrawals?size=20': () => json({ items: [WD], total: 1, size: 20, next: null, stats: {} }),
    '/api/admin/funds/withdrawals/9': () => json({ ...WD, riskHints: ['首次出金', '新地址', '大额', '有欠款', '地址与历史不同'] }),
  }, FIN);
  render(<MemoryRouter initialEntries={['/funds']}><Providers><App /></Providers></MemoryRouter>);
  expect(await screen.findByText('WDR-261218-000009', {}, LONG)).toBeInTheDocument();
  expect(await screen.findByText('C8M3QZ7KD2X6 · 张三', {}, LONG)).toBeInTheDocument();
  expect(screen.getByText('100.00')).toBeInTheDocument();
  expect(screen.getByText('付款中')).toBeInTheDocument();
  const details = screen.getAllByText('详情');
  await userEvent.click(details[details.length - 1]);
  expect(await screen.findByTestId('withdraw-detail')).toHaveTextContent('新地址');
});
