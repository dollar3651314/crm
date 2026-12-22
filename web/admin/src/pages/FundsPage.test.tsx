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
    '/api/admin/funds/transfers?size=20&span=30d': () => json({ items: [ROW], total: 1, size: 20, next: null, stats: {} }),
    '/api/admin/funds/transfers': () => json({ items: [ROW], total: 1, size: 20, next: null, stats: {} }),
    '/api/admin/funds/transfers/1': () => json(ROW),
    '/api/admin/funds/withdrawals?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
  }, FIN);
  render(<MemoryRouter initialEntries={['/funds']}><Providers><App /></Providers></MemoryRouter>);
  expect(await screen.findByRole('heading', { level: 1, name: '资金管理' }, LONG)).toBeInTheDocument();
  expect(await screen.findByRole('heading', { level: 2, name: '划转记录' }, LONG)).toBeInTheDocument();
  expect(await screen.findByText('C8M3QZ7KD2X6 · 张三', {}, LONG)).toBeInTheDocument();
  expect(screen.getByText('钱包 → MT5')).toBeInTheDocument();
  expect(screen.getAllByText('20.00').length).toBeGreaterThanOrEqual(1);
  expect(screen.getByText('待人工')).toBeInTheDocument();
  await waitFor(() => expect(screen.getByText('详情')).toBeInTheDocument());
});
test('B3-6 互转子单 MANUAL 行没有标完成 / 标失败按钮', async () => {
  loggedIn({
    '/api/admin/funds/transfers?size=20&span=30d': () => json({ items: [ROW, CHILD], total: 2, size: 20, next: null, stats: {} }),
    '/api/admin/funds/transfers': () => json({ items: [ROW, CHILD], total: 2, size: 20, next: null, stats: {} }),
    '/api/admin/funds/withdrawals?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
  }, FIN);
  render(<MemoryRouter initialEntries={['/funds']}><Providers><App /></Providers></MemoryRouter>);
  expect(await screen.findByText('C8M3QZ7KD2X7 · 李四', {}, LONG)).toBeInTheDocument();
  expect(screen.getAllByText('标完成')).toHaveLength(1);
  expect(screen.getAllByText('标失败')).toHaveLength(1);
});

test('B4-1 后台出金列表：单号 / 客户 / 链 / 金额 / 状态；详情取审批和风险标记', async () => {
  loggedIn({
    '/api/admin/funds/transfers?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
    '/api/admin/funds/withdrawals?size=20&span=30d': () => json({ items: [WD], total: 1, size: 20, next: null, stats: {} }),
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


test('B4-5 后台出金详情：付款异常可退回钱包，TG-1 未上线时必须填核对结果', async () => {
  const FIN_REF = { ...FIN, perms: ['KH-17', 'ZJ-05'] };
  const REF = {
    ...WD, status: 'PAYOUT_UNKNOWN', payoutState: 'UNKNOWN', payoutMismatch: false,
    refundable: true, needManualCheck: true, refundBlockedReason: null,
    unknownAt: '2026-12-18T08:00:00', manualCheckResult: null, refundedAt: null,
  };
  const f = loggedIn({
    '/api/admin/funds/transfers?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
    '/api/admin/funds/withdrawals?size=20&span=30d': () => json({ items: [REF], total: 1, size: 20, next: null, stats: {} }),
    '/api/admin/funds/withdrawals/9': () => json(REF),
    '/api/admin/funds/withdrawals/9/refund': () => json({ ...REF, status: 'REFUNDED', refundable: false }),
  }, FIN_REF);
  render(<MemoryRouter initialEntries={['/funds']}><Providers><App /></Providers></MemoryRouter>);
  const details = await screen.findAllByText('详情');
  await userEvent.click(details[details.length - 1]);
  const refund = await screen.findByRole('button', { name: '退回钱包' });
  await userEvent.click(refund);
  await userEvent.type(await screen.findByPlaceholderText(/TopUP 后台核对结果/), '已查 TopUP 后台，确认失败 #123');
  await userEvent.type(await screen.findByPlaceholderText('退回原因（必填）'), 'TopUP 失败，退回');
  await userEvent.click(screen.getByRole('button', { name: '确认' }));
  await waitFor(() => expect(f.mock.calls.some(([u, init]) => u === '/api/admin/funds/withdrawals/9/refund'
    && (init as RequestInit | undefined)?.method === 'POST')).toBe(true));
  expect(String((f.mock.calls.find(([u]) => u === '/api/admin/funds/withdrawals/9/refund')?.[1] as RequestInit | undefined)?.body))
    .toContain('已查 TopUP 后台');
});

test('AC-05-54（页面）：对账有"TopUP 已付款"差异的付款状态不明单，退回按钮置灰并写出原因', async () => {
  const FIN_REF = { ...FIN, perms: ['KH-17', 'ZJ-05'] };
  const BLOCKED = {
    ...WD, status: 'PAYOUT_UNKNOWN', payoutState: 'FAILED', payoutMismatch: false,
    refundable: false, needManualCheck: false, refundBlockedReason: 'TopUP 已付款（对账差异 77）',
    unknownAt: '2026-12-18T08:00:00', manualCheckResult: null, refundedAt: null,
  };
  loggedIn({
    '/api/admin/funds/transfers?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
    '/api/admin/funds/withdrawals?size=20&span=30d': () => json({ items: [BLOCKED], total: 1, size: 20, next: null, stats: {} }),
    '/api/admin/funds/withdrawals/9': () => json(BLOCKED),
  }, FIN_REF);
  render(<MemoryRouter initialEntries={['/funds']}><Providers><App /></Providers></MemoryRouter>);
  const details = await screen.findAllByText('详情');
  await userEvent.click(details[details.length - 1]);
  expect(await screen.findByRole('button', { name: '退回钱包' })).toBeDisabled();
  expect(screen.getByTestId('refund-blocked-reason')).toHaveTextContent('TopUP 已付款（对账差异 77）');
});

const ADJ = {
  id: 31, txNo: 'ADJ-261219-000031', customerNo: 'C8M3QZ7KD2X6', customerName: '张三', status: 'PENDING',
  amount: '20.00', direction: 'ADD', source: 'NORMAL', reason: '补偿', reconDiffId: null,
  actualAmount: null, debtAmount: null, createdAt: '2026-12-19T08:00:00',
};
const DEP = {
  id: 41, eventId: 'evt-b43-1', customerNo: 'C8M3QZ7KD2X6', customerName: '张三', paidAmount: '120.00',
  creditedAmount: '100.00', diffAmount: '20.00', financeStatus: 'PENDING', message: '同一事件号重复回调',
  receivedAt: '2026-12-19T08:10:00', claimedBy: null, adjustmentFundTxId: null,
};

test('B4-3 后台调账 / 入金回调待财务：列表、详情、发起按钮和差额', async () => {
  const FIN2 = { ...FIN, perms: ['KH-17', 'ZJ-04', 'ZJ-07', 'ZJ-03'] };
  loggedIn({
    '/api/admin/funds/transfers?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
    '/api/admin/funds/withdrawals?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
    '/api/admin/funds/adjustments?size=20&span=30d': () => json({ items: [ADJ], total: 1, size: 20, next: null, stats: {} }),
    '/api/admin/funds/adjustments/31': () => json({ ...ADJ, approval: { status: 'PENDING' } }),
    '/api/admin/funds/deposit-exceptions?size=20&span=30d&status=PENDING': () => json({ items: [DEP], total: 1, size: 20, next: null, stats: {} }),
  }, FIN2);
  render(<MemoryRouter initialEntries={['/funds']}><Providers><App /></Providers></MemoryRouter>);
  expect(await screen.findByRole('heading', { level: 2, name: '调账' }, LONG)).toBeInTheDocument();
  expect(await screen.findByText('ADJ-261219-000031', {}, LONG)).toBeInTheDocument();
  expect(screen.getAllByText('20.00').length).toBeGreaterThanOrEqual(1);
  expect(screen.getByText('加钱')).toBeInTheDocument();
  expect(screen.getByText('待审批')).toBeInTheDocument();
  expect(screen.getByRole('button', { name: '发起调账' })).toBeInTheDocument();
  const details = screen.getAllByText('详情');
  await userEvent.click(details[details.length - 1]);
  expect(await screen.findByTestId('adjustment-detail')).toHaveTextContent('PENDING');

  expect(await screen.findByRole('heading', { level: 2, name: '入金回调待财务' }, LONG)).toBeInTheDocument();
  expect(await screen.findByText('evt-b43-1', {}, LONG)).toBeInTheDocument();
  expect(screen.getByText('120.00')).toBeInTheDocument();
  expect(screen.getByRole('button', { name: '领取' })).toBeInTheDocument();
});

test('B6-9 LB-2（AC-35-06 L2）资金管理四张列表（划转、出金、调账、入金回调待财务）：首次请求都带 span=30d（前端显式发，后端不带时间参数不筛）、下拉显示"近 30 天"、写实际起止；划转选"近 7 天"发 span=7d', async () => {
  const FIN2 = { ...FIN, perms: ['KH-17', 'ZJ-04', 'ZJ-07', 'ZJ-03'] };
  const R = { from: '2026-11-21', to: '2026-12-20' };
  const f = loggedIn({
    '/api/admin/funds/transfers?size=20&span=30d': () => json({ items: [ROW], total: 1, size: 20, next: null, stats: R }),
    '/api/admin/funds/transfers?size=20&span=7d': () => json({ items: [], total: 0, size: 20, next: null, stats: { from: '2026-12-14', to: '2026-12-20' } }),
    '/api/admin/funds/withdrawals?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: R }),
    '/api/admin/funds/adjustments?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: R }),
    '/api/admin/funds/deposit-exceptions?size=20&span=30d&status=PENDING': () => json({ items: [], total: 0, size: 20, next: null, stats: R }),
  }, FIN2);
  render(<MemoryRouter initialEntries={['/funds']}><Providers><App /></Providers></MemoryRouter>);
  expect(await screen.findByText('C8M3QZ7KD2X6 · 张三', {}, LONG)).toBeInTheDocument();
  const urls = () => f.mock.calls.map(([u]) => String(u));
  await waitFor(() => expect(urls().some((u) => u.startsWith('/api/admin/funds/deposit-exceptions?'))).toBe(true), LONG);
  for (const p of ['transfers', 'withdrawals', 'adjustments', 'deposit-exceptions']) {
    expect(urls().filter((u) => u.startsWith(`/api/admin/funds/${p}?`))[0]).toMatch(/[?&]span=30d(&|$)/);
  }
  const boxes = screen.getAllByRole('combobox', { name: '日期范围' });
  expect(boxes).toHaveLength(4);
  for (const b of boxes) expect(b.closest('.ant-select')).toHaveTextContent('近 30 天');
  expect(await screen.findAllByTestId('range-hint', {}, LONG)).toHaveLength(4);
  await userEvent.click(boxes[0]);
  await userEvent.click(await screen.findByTitle('近 7 天', {}, LONG));
  await waitFor(() => expect(screen.queryByText('C8M3QZ7KD2X6 · 张三')).toBeNull(), LONG);
  expect(urls()).toContain('/api/admin/funds/transfers?size=20&span=7d');
});
