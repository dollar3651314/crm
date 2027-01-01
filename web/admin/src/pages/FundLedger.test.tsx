import { render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import userEvent from '@testing-library/user-event';
import { Providers } from '../Providers';
import i18n from '../i18n';
import { apiError, json, loggedIn } from '../testsupport/api';
import { LONG } from '../testsupport/user';
import { App } from '../App';
import { clearListState } from '../listState';

// crm-funds-list#1 C、D：资金管理 7 个 tab，「全部流水」「入金」两张列表（GET /api/admin/funds/ledger）。后端口径和数据范围由 AdminFundLedgerTest 管。
vi.setConfig({ testTimeout: 20_000 });

const FIN = { staffId: 7, name: '财务', superAdmin: false, testAdmin: false, perms: ['ZJ-01', 'ZJ-03', 'ZJ-04', 'ZJ-06', 'ZJ-07', 'ZJ-09'] };
const STATS = {
  count: 12, depositSum: '1100.00', depositCount: 2, withdrawSum: '50.00', withdrawCount: 3, net: '1050.00',
  byType: [{ type: 'DEPOSIT', count: 2, amount: '1150.00' }, { type: 'ADJUSTMENT', count: 1, amount: '-3.00' }],
  from: '2026-11-21', to: '2026-12-20',
};
const DEP = {
  id: 51, txNo: 'DEP-261219-000051', type: 'DEPOSIT', status: 'RECEIVED', reversed: false, customerNo: 'C8M3QZ7KD2X6', customerName: '张三',
  amount: '100.00', login: null, toLogin: null, chain: 'TRC20', topupNo: 'tp-evt-51', payoutNo: null, mt5Deal: null, reason: null,
  paidAmount: '100.004', creditedAmount: '100.00', diffAmount: '0.004', pendingDiff: 1, createdAt: '2026-12-19T08:00:00.123',
};
const ADJ = {
  id: 52, txNo: 'ADJ-261219-000052', type: 'ADJUSTMENT', status: 'DONE', reversed: false, customerNo: 'C8M3QZ7KD2X7', customerName: '李四',
  amount: '-3.00', login: null, toLogin: null, chain: null, topupNo: null, payoutNo: null, mt5Deal: null, reason: '扣回多付', createdAt: '2026-12-19T09:00:00',
};
const TRF = {
  id: 53, txNo: 'TRF-261219-000053', type: 'TRANSFER_PARENT', status: 'DONE', reversed: false, customerNo: 'C8M3QZ7KD2X7', customerName: '李四',
  amount: '25.00', login: 5100231, toLogin: 5100232, chain: null, topupNo: null, payoutNo: null, mt5Deal: null, reason: null, createdAt: '2026-12-19T10:00:00',
};
const page = (items: object[], stats: object = STATS) => json({ items, total: items.length, size: 20, next: null, stats });

beforeEach(async () => { await i18n.changeLanguage('zh-CN'); clearListState(); });
afterEach(() => vi.unstubAllGlobals());

const at = (path: string) => render(<MemoryRouter initialEntries={[path]}><Providers><App /></Providers></MemoryRouter>);

test('AC-35-01 资金管理 › 全部流水：7 个 tab、统计卡（笔数 / 入金合计 / 出金合计 / 净入金）和按类型、列表；类型 / 状态 / 关键字筛选发给后端；详情按字段显示、互转带子单', async () => {
  const f = loggedIn({
    '/api/admin/funds/ledger?size=20&span=30d': () => page([DEP, ADJ, TRF]),
    '/api/admin/funds/ledger?size=20&span=30d&type=ADJUSTMENT': () => page([ADJ]),
    '/api/admin/funds/ledger?size=20&span=30d&type=ADJUSTMENT&status=DONE': () => page([ADJ]),
    '/api/admin/funds/ledger?size=20&span=30d&type=ADJUSTMENT&status=DONE&q=tp-evt-51': () => page([]),
    '/api/admin/funds/ledger/53': () => json({ ...TRF, walletKind: 'MAIN', updatedAt: '2026-12-19T10:00:05', children: [
      { txNo: 'TRF-261219-000054', leg: 1, login: 5100231, amount: '25.00', status: 'DONE' },
      { txNo: 'TRF-261219-000055', leg: 2, login: 5100232, amount: '25.00', status: 'DONE' },
    ] }),
  }, FIN);
  at('/funds');
  expect(await screen.findByRole('heading', { level: 1, name: '资金管理' }, LONG)).toBeInTheDocument();
  expect(screen.getAllByRole('tab').map((x) => x.textContent)).toEqual(['全部流水', '入金', '出金', '划转 / 互转', '调账', '对账差异 →', '恢复核对 →']);
  expect(screen.getByRole('tab', { name: '对账差异 →' })).toHaveAttribute('href', '/funds/recon');
  expect(screen.getByRole('tab', { name: '恢复核对 →' })).toHaveAttribute('href', '/funds/restore-check');
  expect(screen.getByRole('tab', { name: '全部流水' })).toHaveAttribute('aria-selected', 'true');
  expect(await screen.findByText('DEP-261219-000051', {}, LONG)).toBeInTheDocument();
  expect(screen.getByTestId('kpi-count')).toHaveTextContent('笔数12');
  expect(screen.getByTestId('kpi-dep')).toHaveTextContent('入金合计1,100.00已到账 2 笔，不含冲正');
  expect(screen.getByTestId('kpi-wd')).toHaveTextContent('出金合计50.00');
  expect(screen.getByTestId('kpi-net')).toHaveTextContent('净入金1,050.00');
  expect(screen.getByTestId('ledger-by-type')).toHaveTextContent('入金 2 · 1,150.00 调账 1 · -3.00');
  expect(screen.getByTestId('range-hint')).toBeInTheDocument();
  // 行：类型、客户、带符号金额、说明（调账写原因、互转写两个账号、入金写链和 TopUP 单号）
  const row = (no: string) => screen.getByText(no).closest('tr')!;
  expect(row('ADJ-261219-000052')).toHaveTextContent('调账');
  expect(row('ADJ-261219-000052')).toHaveTextContent('-3.00');
  expect(row('ADJ-261219-000052')).toHaveTextContent('扣回多付');
  expect(row('TRF-261219-000053')).toHaveTextContent('5100231 → 5100232');
  expect(row('DEP-261219-000051')).toHaveTextContent('TRC20 · tp-evt-51');
  expect(row('DEP-261219-000051')).toHaveTextContent('同号不同额待财务 1');
  expect(row('DEP-261219-000051')).toHaveTextContent('2026-12-19 08:00:00');
  const urls = () => f.mock.calls.map(([u]) => String(u));
  // 类型 → 状态 → 关键字，逐个叠加发给后端
  await userEvent.click(screen.getByRole('combobox', { name: '类型' }));
  await userEvent.click(await screen.findByTitle('调账', {}, LONG));
  await waitFor(() => expect(urls()).toContain('/api/admin/funds/ledger?size=20&span=30d&type=ADJUSTMENT'), LONG);
  await userEvent.click(screen.getByRole('combobox', { name: '状态' }));
  await userEvent.click(await screen.findByTitle('已完成', {}, LONG));
  await waitFor(() => expect(urls()).toContain('/api/admin/funds/ledger?size=20&span=30d&type=ADJUSTMENT&status=DONE'), LONG);
  await userEvent.type(screen.getByPlaceholderText('搜单号、客户、TopUP 单号、MT5 deal'), ' tp-evt-51 {enter}');
  await waitFor(() => expect(urls()).toContain('/api/admin/funds/ledger?size=20&span=30d&type=ADJUSTMENT&status=DONE&q=tp-evt-51'), LONG);
  expect(await screen.findByTestId('empty-filtered', {}, LONG)).toBeInTheDocument();
  // 清除筛选：类型、状态、关键字、时间段一起回默认
  await userEvent.click(await screen.findByTestId('clear-filters', {}, LONG));
  await waitFor(() => expect(urls().filter((u) => u.startsWith('/api/admin/funds/ledger?')).slice(-1)[0]).toBe('/api/admin/funds/ledger?size=20&span=30d'), LONG);
  expect(screen.getByPlaceholderText('搜单号、客户、TopUP 单号、MT5 deal')).toHaveValue('');
  // 详情：按字段（不是 JSON），互转父单列两段子单
  const tr = (await screen.findByText('TRF-261219-000053', {}, LONG)).closest('tr')!;
  await userEvent.click(within(tr).getByText('详情'));
  const d = await screen.findByTestId('ledger-detail', {}, LONG);
  expect(d).toHaveTextContent('类型账号互转');
  expect(d).toHaveTextContent('MT5 账号5100231');
  expect(d).toHaveTextContent('转入账号5100232');
  expect(d).toHaveTextContent('钱包MAIN');
  expect(d).not.toHaveTextContent('{');
  expect(within(screen.getByTestId('ledger-children')).getByText('TRF-261219-000055')).toBeInTheDocument();
});

test('crm-funds-list#1 C 资金管理 › 入金：实付 / 入账 / 差额 / TopUP 单号，同号不同额打标签；状态只有已到账 / 已冲正；下面保留"入金回调待财务"；英文界面', async () => {
  await i18n.changeLanguage('en');
  const f = loggedIn({
    '/api/admin/funds/ledger?size=20&span=30d&type=DEPOSIT': () => page([DEP], { ...STATS, count: 1 }),
    '/api/admin/funds/ledger?size=20&span=30d&type=DEPOSIT&status=REVERSED': () => page([]),
    '/api/admin/funds/ledger/51': () => json({ ...DEP, walletKind: 'MAIN', address: 'TQ8yZZEND1111111111111111111111111', updatedAt: '2026-12-19T08:00:00' }),
    '/api/admin/funds/deposit-exceptions?size=20&span=30d&status=PENDING': () => page([], { from: '2026-11-21', to: '2026-12-20' }),
  }, FIN);
  at('/funds?tab=deposit');
  expect(await screen.findByRole('tab', { name: 'Deposits', selected: true }, LONG)).toBeInTheDocument();
  const tr = (await screen.findByText('DEP-261219-000051', {}, LONG)).closest('tr')!;
  expect(tr).toHaveTextContent('100.004');
  expect(tr).toHaveTextContent('0.004');
  expect(tr).toHaveTextContent('tp-evt-51');
  expect(within(tr).getByTestId('ledger-pending-diff')).toHaveTextContent('Different amount pending 1');
  const head = screen.getByTestId('deposit-ledger').querySelector('thead')!;
  for (const h of ['Paid (USDT)', 'Credited (USDT)', 'Difference', 'TopUP ref']) expect(head).toHaveTextContent(h);
  expect(screen.getByTestId('kpi-dep-count')).toHaveTextContent('1');
  expect(screen.getByTestId('kpi-dep-sum')).toHaveTextContent('1,100.00');
  // 入金 tab 没有类型下拉（固定 type=DEPOSIT）；状态只有两种
  expect(screen.queryByRole('combobox', { name: 'Type' })).toBeNull();
  const statusBoxes = screen.getAllByRole('combobox', { name: 'Status' });
  await userEvent.click(statusBoxes[0]);
  await screen.findByTitle('Reversed', {}, LONG);
  expect([...document.querySelectorAll('.ant-select-dropdown:not(.ant-select-dropdown-hidden) .ant-select-item-option')].map((o) => o.getAttribute('title'))).toEqual(['Received', 'Reversed']);
  await userEvent.click(await screen.findByTitle('Reversed', {}, LONG));
  await waitFor(() => expect(f.mock.calls.map(([u]) => String(u))).toContain('/api/admin/funds/ledger?size=20&span=30d&type=DEPOSIT&status=REVERSED'), LONG);
  // 入金回调待财务（ZJ-03）还在同一个 tab
  expect(await screen.findByRole('heading', { level: 2, name: 'Deposit callbacks for finance' }, LONG)).toBeInTheDocument();
  expect(f.mock.calls.some(([u]) => String(u) === '/api/admin/funds/deposit-exceptions?size=20&span=30d&status=PENDING')).toBe(true);
});

test('资金管理 tab 按权限显示：只有 ZJ-03 只看到"入金"（只有入金回调待财务，不请求全部流水）；网址里不认识的 tab 回到第一个', async () => {
  const f = loggedIn({
    '/api/admin/funds/deposit-exceptions?size=20&span=30d&status=PENDING': () => page([], { from: '2026-11-21', to: '2026-12-20' }),
  }, { ...FIN, perms: ['ZJ-03'] });
  at('/funds?tab=nope');
  expect(await screen.findByRole('heading', { level: 2, name: '入金回调待财务' }, LONG)).toBeInTheDocument();
  expect(screen.getAllByRole('tab').map((x) => x.textContent)).toEqual(['入金']);
  expect(screen.getByRole('tab', { name: '入金' })).toHaveAttribute('aria-selected', 'true');
  expect(f.mock.calls.some(([u]) => String(u).startsWith('/api/admin/funds/ledger'))).toBe(false);
  expect(screen.queryByTestId('deposit-ledger')).toBeNull();
});

test('AC-35-02 全部流水：默认近 30 天（显式发 span=30d）；自定义超过 12 个月前端拦、不发请求、不留旧行和统计卡', async () => {
  const f = loggedIn({ '/api/admin/funds/ledger?size=20&span=30d': () => page([DEP]) }, FIN);
  at('/funds');
  expect(await screen.findByText('DEP-261219-000051', {}, LONG)).toBeInTheDocument();
  const box = screen.getByRole('combobox', { name: '日期范围' });
  expect(box.closest('.ant-select')).toHaveTextContent('近 30 天');
  await userEvent.click(box);
  await userEvent.click(await screen.findByTitle('自定义', {}, LONG));
  const start = await screen.findByPlaceholderText('开始日期', {}, LONG);
  await userEvent.click(start);
  await userEvent.type(start, '2025-01-01');
  const end = screen.getByPlaceholderText('结束日期');
  await userEvent.click(end);
  await userEvent.type(end, '2026-12-20{enter}');
  expect(await screen.findByTestId('range-err', {}, LONG)).toHaveTextContent('最长 12 个月');
  expect(f.mock.calls.filter(([u]) => String(u).includes('from=2025-01-01'))).toEqual([]);
  expect(screen.queryByText('DEP-261219-000051')).toBeNull();
  expect(screen.queryByTestId('kpi-count')).toBeNull();
  expect(screen.queryByTestId('range-hint')).toBeNull();
});

test('crm-regression-fix-b#1 第 3 项：英文界面全部流水的系统说明（日结佣金入账、出金驳回前缀）翻成英文，员工写的原因原样；详情同样', async () => {
  const SET = { ...ADJ, id: 61, txNo: 'ADJ-261219-000061', reason: '日结 2026-12-29 佣金入账' };
  const WDR = { ...ADJ, id: 62, txNo: 'ADJ-261219-000062', reason: '调账驳回：金额不对' };
  loggedIn({
    '/api/admin/funds/ledger?size=20&span=30d': () => page([SET, WDR, ADJ]),
    '/api/admin/funds/ledger/61': () => json({ ...SET, walletKind: 'COMMISSION' }),
  }, FIN);
  await i18n.changeLanguage('en');
  at('/funds');
  expect(await screen.findByText('ADJ-261219-000061', {}, LONG)).toBeInTheDocument();
  expect(screen.getByText('Commission for daily settlement 2026-12-29')).toBeInTheDocument();
  expect(screen.getByText('Adjustment rejected: 金额不对')).toBeInTheDocument();
  expect(screen.getByText('扣回多付')).toBeInTheDocument();
  expect(screen.queryByText('日结 2026-12-29 佣金入账')).toBeNull();
  const user = userEvent.setup();
  const row = screen.getByText('ADJ-261219-000061').closest('tr') as HTMLElement;
  await user.click(within(row).getByRole('button', { name: 'Details' }));
  expect(await screen.findByTestId('ledger-detail')).toHaveTextContent('Commission for daily settlement 2026-12-29');
});

test('#327 审查 crm-review#57 🟡5：全部流水列表出错按"资金"口径翻译（funds.err.STATE_CHANGED，不是通用的）', async () => {
  loggedIn({ '/api/admin/funds/ledger?size=20&span=30d': () => apiError(409, 'STATE_CHANGED', 'x') }, FIN);
  at('/funds');
  expect(await screen.findByText('这张资金单的状态刚变了（可能被别人处理过），请刷新后再看', {}, LONG)).toBeInTheDocument();
});
