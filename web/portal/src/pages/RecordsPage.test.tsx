import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { AppRoutes } from '../App';
import i18n from '../i18n';
import { ME, mockApi, type Call, type Reply, gateFirstFetch } from '../test/mockApi';

// 门户 › 资金记录（L16，crm-funds-list#1 A，AC-35-09 前端半）和手机"资金"入口（F）。接口口径（只看自己的、各类单怎么显示、统计卡）由 crm-app 的 PortalFundRecordsTest 管；
// 这里验页面：默认显式发 span=30d、统计卡、表格 / 卡片、类型和状态筛选发参数、不显示单号；"资金"页四个入口；首页钱包卡的入金 / 出金按钮。
vi.setConfig({ testTimeout: 30_000 });

const rec = (o: Partial<Record<string, unknown>>) => ({ kind: 'DEPOSIT', type: 'DEPOSIT', status: 'RECEIVED', state: 'DONE', amount: '100.00', login: null, toLogin: null, chain: 'TRC20', note: null, createdAt: '2026-12-16T07:00:00.123', ...o });
const PAGE = {
  items: [
    rec({}),
    rec({ kind: 'WITHDRAW', type: 'WITHDRAW', status: 'PAYING', state: 'IN_PROGRESS', amount: '-30.00', createdAt: '2026-12-15T07:00:00' }),
    rec({ kind: 'TRANSFER', type: 'TRANSFER_PARENT', status: 'PARTIAL', state: 'PARTIAL', amount: '25.00', chain: null, login: 5100001, toLogin: 5100002, createdAt: '2026-12-14T07:00:00' }),
    rec({ kind: 'ADJUSTMENT', type: 'ADJUSTMENT', status: 'DONE', amount: '-3.00', chain: null, note: '扣回多加的余额', createdAt: '2026-12-13T07:00:00' }),
  ],
  total: 4,
  truncated: false,
  stats: { count: 4, depositSum: '100.00', depositCount: 1, withdrawSum: '30.00', withdrawCount: 1, net: '70.00', from: '2026-11-17', to: '2026-12-16' },
};

function backend(routes: Record<string, Reply> = {}): Call[] {
  return mockApi({
    'GET /api/portal/auth/me': { body: { ...ME, mainBalance: '1234.50' } },
    'GET /api/ping': { body: { serverDay: '2026-12-16', serverOffsetHours: 2 } },
    'GET /api/portal/kyc': { body: { status: 'APPROVED', canEdit: false, decidedAtUtc: '2026-12-16T08:00:00' } },
    'GET /api/portal/fund-records': { body: PAGE },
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

test('AC-35-09 资金记录：默认显式发 span=30d；四张统计卡；表格列时间 / 类型 / 金额（带正负）/ 状态 / 说明，不显示单号', async () => {
  const calls = backend();
  renderAt('/records');
  expect(await screen.findByRole('heading', { level: 1, name: '资金记录' })).toBeInTheDocument();
  const table = await screen.findByTestId('rec-table');
  expect(calls.some((c) => c.path === '/api/portal/fund-records?span=30d')).toBe(true);
  expect(screen.getByTestId('rec-count')).toHaveTextContent('4');
  expect(screen.getByTestId('rec-dep-sum')).toHaveTextContent('+100.00');
  expect(screen.getByTestId('rec-wd-sum')).toHaveTextContent('-30.00');
  expect(screen.getByTestId('rec-net')).toHaveTextContent('+70.00');
  expect(screen.getByTestId('range-hint')).toHaveTextContent('2026-11-17 至 2026-12-16');
  const rows = within(table).getAllByRole('row').slice(1);
  expect(rows).toHaveLength(4);
  expect(rows[0]).toHaveTextContent('2026-12-16 07:00:00');
  expect(rows[0]).toHaveTextContent('入金');
  expect(rows[0]).toHaveTextContent('+100.00');
  expect(rows[0]).toHaveTextContent('已完成');
  expect(rows[1]).toHaveTextContent('-30.00');
  expect(rows[1]).toHaveTextContent('处理中');
  expect(rows[2]).toHaveTextContent('账号互转');
  expect(rows[2]).toHaveTextContent('5100001 → 5100002');
  expect(rows[2]).toHaveTextContent('部分完成');
  expect(rows[3]).toHaveTextContent('人工调整');
  expect(rows[3]).not.toHaveTextContent('扣回多加的余额');
  expect(table).not.toHaveTextContent('单号');
});

test('AC-35-09 资金记录：选类型、状态后带 kind / state 重新查；没有结果给"没有符合筛选条件的结果"和清除筛选', async () => {
  const calls = backend({
    'GET /api/portal/fund-records?span=30d&kind=WITHDRAW': { body: { ...PAGE, items: [], total: 0, stats: { ...PAGE.stats, count: 0 } } },
  });
  renderAt('/records');
  await screen.findByTestId('rec-table');
  await userEvent.click(within(screen.getByTestId('rec-kind')).getByRole('combobox'));
  await userEvent.click(await screen.findByTitle('出金'));
  expect(await screen.findByTestId('empty-filtered')).toHaveTextContent('没有符合筛选条件的结果');
  expect(calls.some((c) => c.path === '/api/portal/fund-records?span=30d&kind=WITHDRAW')).toBe(true);
  await userEvent.click(screen.getByTestId('clear-filters'));
  await screen.findByTestId('rec-table');
});

test('crm-funds-list#1 F 资金页：钱包余额和入金、划转、出金、资金记录四个入口；首页钱包卡有入金 / 出金按钮', async () => {
  backend();
  renderAt('/money');
  expect(await screen.findByTestId('money-wallet')).toHaveTextContent('1234.50');
  for (const k of ['deposit', 'transfer', 'withdraw', 'records']) expect(screen.getByTestId(`money-${k}`)).toBeInTheDocument();
  const bar = screen.getByRole('navigation', { name: '底部菜单' });
  expect(within(bar).getByRole('link', { name: '资金' })).toHaveClass('active');
  await userEvent.click(screen.getByTestId('money-records'));
  expect(await screen.findByRole('heading', { level: 1, name: '资金记录' })).toBeInTheDocument();
  await waitFor(() => expect(within(screen.getByRole('navigation', { name: '底部菜单' })).getByRole('link', { name: '资金' })).toHaveClass('active'));
  // 宽屏顶栏有"资金记录"，没有"资金"
  const top = screen.getByRole('navigation', { name: '主导航' });
  expect(within(top).getByRole('button', { name: '资金记录' })).toBeInTheDocument();
  expect(within(top).queryByText('资金')).toBeNull();
});

test('crm-funds-list#1 F 首页钱包卡：入金 / 出金按钮分别去入金页、出金页', async () => {
  backend({ 'GET /api/portal/accounts': { body: { accounts: [] } } });
  renderAt('/');
  await userEvent.click(await screen.findByTestId('home-deposit'));
  expect(await screen.findByRole('heading', { level: 1, name: '入金' })).toBeInTheDocument();
});

test('crm-usdt-wording#1 入金实付和入账不一样：说明栏附"实付 100.004 USDT（入账按两位小数）"，金额栏仍是入账；一样（不给 paidAmount）不附；英文', async () => {
  backend({ 'GET /api/portal/fund-records': { body: { ...PAGE, items: [rec({ paidAmount: '100.004' }), rec({ createdAt: '2026-12-15T07:00:00' })], total: 2 } } });
  renderAt('/records');
  const rows = within(await screen.findByTestId('rec-table')).getAllByRole('row').slice(1);
  expect(rows[0]).toHaveTextContent('+100.00');
  expect(rows[0]).toHaveTextContent('TRC20 · 实付 100.004 USDT（入账按两位小数）');
  expect(rows[1]).toHaveTextContent('TRC20');
  expect(rows[1]).not.toHaveTextContent('实付');
  await i18n.changeLanguage('en');
  expect(await screen.findByText('TRC20 · Paid 100.004 USDT (credited to 2 decimals)')).toBeInTheDocument();
});

test('资金第 14 条（crm-batch-b#2）：互转行 checking=true 时说明栏带"正在核对"（和划转页同一句），没有 checking 的互转行不带；英文界面也带', async () => {
  backend({ 'GET /api/portal/fund-records': { body: { ...PAGE, items: [
    rec({ kind: 'TRANSFER', type: 'TRANSFER_PARENT', status: 'PROCESSING', state: 'IN_PROGRESS', amount: '25.00', chain: null, login: 5100001, toLogin: 5100002, checking: true }),
    rec({ kind: 'TRANSFER', type: 'TRANSFER_PARENT', status: 'PROCESSING', state: 'IN_PROGRESS', amount: '10.00', chain: null, login: 5100001, toLogin: 5100002, createdAt: '2026-12-15T07:00:00' }),
  ], total: 2 } } });
  renderAt('/records');
  const rows = within(await screen.findByTestId('rec-table')).getAllByRole('row').slice(1);
  expect(rows[0]).toHaveTextContent('正在核对：金额仍冻结，财务会尽快处理。');
  expect(rows[1]).not.toHaveTextContent('正在核对');
  await i18n.changeLanguage('en');
  expect(await screen.findByText(/Being checked: the amount is still frozen/)).toBeInTheDocument();
});

test('crm-batch-b#1（遗留 资金 B11，Amos 01-01 定；原 crm-regression-fix-b#1 第 3 项）：调账的原因不管是系统说明还是员工手写的，门户都只写"人工调整"，英文界面写英文', async () => {
  backend({ 'GET /api/portal/fund-records': { body: { ...PAGE, items: [
    rec({ kind: 'ADJUSTMENT', type: 'ADJUSTMENT', status: 'DONE', amount: '5.00', chain: null, note: '调账审批通过' }),
    rec({ kind: 'ADJUSTMENT', type: 'ADJUSTMENT', status: 'DONE', amount: '-3.00', chain: null, note: '扣回多加的余额', createdAt: '2026-12-15T07:00:00' }),
  ], total: 2 } } });
  await i18n.changeLanguage('en');
  renderAt('/records');
  const rows = within(await screen.findByTestId('rec-table')).getAllByRole('row').slice(1);
  expect(rows[0]).toHaveTextContent('Manual adjustment');
  expect(rows[0]).not.toHaveTextContent('调账审批通过');
  expect(rows[1]).toHaveTextContent('Manual adjustment');
  expect(rows[1]).not.toHaveTextContent('扣回多加的余额');
  expect(screen.queryByText(/扣回多加的余额|调账审批通过/)).toBeNull();
});

test('🟡14 被驳回的出金写"已驳回"、付款失败退回的写"付款失败，已退回钱包"，和出金页同一个说法；划转失败仍是"失败"；状态筛选有这两项', async () => {
  const calls = backend({ 'GET /api/portal/fund-records': { body: { ...PAGE, items: [
    rec({ kind: 'WITHDRAW', type: 'WITHDRAW', status: 'REJECTED', state: 'REJECTED', amount: '-10.00' }),
    rec({ kind: 'WITHDRAW', type: 'WITHDRAW', status: 'REFUNDED', state: 'PAY_FAILED', amount: '-11.00', createdAt: '2026-12-15T07:00:00' }),
    rec({ kind: 'TRANSFER', type: 'MT5_TO_WALLET', status: 'FAILED', state: 'FAILED', amount: '15.00', chain: null, login: 5100001, createdAt: '2026-12-14T07:00:00' }),
  ], total: 3 } } });
  renderAt('/records');
  const table = await screen.findByTestId('rec-table');
  const rows = within(table).getAllByRole('row').slice(1);
  expect(rows[0]).toHaveTextContent('已驳回');
  expect(rows[0]).not.toHaveTextContent('失败');
  expect(rows[1]).toHaveTextContent('付款失败，已退回钱包');
  expect(rows[2]).toHaveTextContent('失败');
  await userEvent.click(within(screen.getByTestId('rec-state')).getByRole('combobox'));
  await userEvent.click(await screen.findByTitle('已驳回'));
  await waitFor(() => expect(calls.some((c) => c.path.includes('state=REJECTED'))).toBe(true));
  await userEvent.click(within(screen.getByTestId('rec-state')).getByRole('combobox'));
  expect(await screen.findByTitle('付款失败，已退回钱包')).toBeInTheDocument();
});

// crm-proto-gap-2 H1：搜索框（交易哈希、MT5 账号）发 q 参数、统计卡跟着后端回的变；入金 / 出金行写交易哈希；清除筛选把搜索也清掉
describe('crm-proto-gap-2 H1 资金记录搜索', () => {
  test('搜交易哈希：带 q 和时间段一起发；统计卡按搜到的；行里写交易哈希；清除筛选回到不带 q', async () => {
    const hit = { items: [rec({ txHash: 'ab12cd34ef' })], total: 1, truncated: false,
      stats: { count: 1, depositSum: '100.00', depositCount: 1, withdrawSum: '0.00', withdrawCount: 0, net: '100.00', from: '2026-11-17', to: '2026-12-16' } };
    const calls = backend({
      'GET /api/portal/fund-records?span=30d&q=cd34': { body: hit },
      'GET /api/portal/fund-records?span=30d&q=nothing': { body: { items: [], total: 0, truncated: false, stats: { ...hit.stats, count: 0, depositSum: '0.00', depositCount: 0, net: '0.00' } } },
    });
    renderAt('/records');
    expect(await screen.findByTestId('rec-count')).toHaveTextContent('4');
    const box = screen.getByTestId('rec-q');
    await userEvent.type(box, 'cd34{enter}');
    await waitFor(() => expect(calls.some((c) => c.path === '/api/portal/fund-records?span=30d&q=cd34')).toBe(true));
    await waitFor(() => expect(screen.getByTestId('rec-count')).toHaveTextContent('1'));
    expect(screen.getByTestId('rec-dep-sum')).toHaveTextContent('+100.00');
    expect(within(screen.getByTestId('rec-table')).getByText(/交易哈希 ab12cd34ef/)).toBeInTheDocument();
    await userEvent.clear(box);
    await userEvent.type(box, 'nothing{enter}');
    expect(await screen.findByTestId('empty-filtered')).toBeInTheDocument();
    await userEvent.click(screen.getByTestId('clear-filters'));
    await waitFor(() => expect(calls[calls.length - 1].path).toBe('/api/portal/fund-records?span=30d'));
    expect(screen.getByTestId('rec-q')).toHaveValue('');
  });
});

// crm-latest-request#2（审查 #44 🟡1）：进页面那次（不筛）压住不回，选"出金"后的先回来；等只在新回应里的笔数 7，再放行旧的——统计、行都不被盖回 4
test('后发先至：进页面那次后回来，不盖掉按类型筛的结果', async () => {
  backend({
    'GET /api/portal/fund-records?span=30d&kind=WITHDRAW': { body: { ...PAGE, items: [PAGE.items[1]], total: 1, stats: { ...PAGE.stats, count: 7 } } },
  });
  const g = gateFirstFetch((u) => u.endsWith('/api/portal/fund-records?span=30d'));
  renderAt('/records');
  await waitFor(() => expect(g.sent()).toBe(1));
  await userEvent.click(within(await screen.findByTestId('rec-kind')).getByRole('combobox'));
  await userEvent.click(await screen.findByTitle('出金'));
  await waitFor(() => expect(screen.getByTestId('rec-count')).toHaveTextContent('7'));
  g.release();
  await new Promise((r) => setTimeout(r, 100));
  expect(screen.getByTestId('rec-count')).toHaveTextContent('7');
  expect(within(screen.getByTestId('rec-table')).getAllByRole('row').slice(1)).toHaveLength(1);
}, 90_000);
