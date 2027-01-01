import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { AppRoutes } from '../App';
import i18n from '../i18n';
import { ME, mockApi, type Reply } from '../test/mockApi';
import userEvent from '@testing-library/user-event';
import { money } from './CommissionPage';

// B5-3 IB 门户 › 佣金：待结算、佣金钱包、冻结、可提；本人那一层的明细。钱由 crm-app 的 SettlementContractTest 管。
vi.setConfig({ testTimeout: 30_000 });

const D30 = 'GET /api/portal/ib/commissions?size=20&span=30d';
const SUMMARY = { pending: '12.00', balance: '0.00', frozen: '0.00', debt: '0.00', available: '0.00', commissionFrozen: false, frozenSettlements: '0.00' };
const item = (amount: string, status = 'PENDING') => ({ timeUtc: '2027-01-05T09:56:00', serverDay: '2027-01-05', settleDay: '2027-01-05', deal: '7001', login: '880001',
  symbol: 'EURUSD', lots: '1.00', rate: amount, amount, status });

function backend(routes: Record<string, Reply> = {}) {
  return mockApi({
    'GET /api/portal/auth/me': { body: ME },
    'GET /api/ping': { body: { serverDay: '2027-01-05', serverOffsetHours: 2 } },
    'GET /api/portal/ib/commission-summary': { body: SUMMARY },
    // 第 6 批 B6-9g L18：明细首次请求就带 span=30d（前端显式发）
    [D30]: { body: { items: [item('6.00'), item('6.00')], total: 2, size: 20, next: null, stats: { from: '2026-12-07', to: '2027-01-05' } } },
    'GET /api/portal/ib/withdrawals': { body: { items: [] } },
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
  // 明细表（提佣卡片 data-testid="cwd" 里另有一张提佣记录表，B5-4）
  await screen.findAllByText('880001');
  const table = screen.getAllByRole('table').find((el) => !el.closest('[data-testid="cwd"]'))!;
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
  expect(screen.getByText(/你的佣金已被冻结：已冻结的日结 6.00 USDT/)).toBeInTheDocument();
});

test('不是 IB：显示"你还不是 IB"', async () => {
  backend({ 'GET /api/portal/ib/commission-summary': { status: 404, body: { code: 'NOT_IB', message: '你还不是 IB' } } });
  renderAt();
  expect(await screen.findByText('你还不是 IB，没有佣金。')).toBeInTheDocument();
});

// B5-4 提佣（门户一半；钱、审批、并发由 crm-app 的 CommissionWithdrawalDbTest 管）
test('AC-11-03 提佣：填 10.00 → 确认提佣 → 带同一个请求编号 POST；记录显示"审核中"、可撤回；撤回后回"已撤回"', async () => {
  let rows: unknown[] = [];
  const calls = backend({
    'GET /api/portal/ib/commission-summary': { body: { ...SUMMARY, pending: '0.00', balance: '12.00', available: '12.00' } },
    'GET /api/portal/ib/withdrawals': () => ({ body: { items: rows } }),
    'POST /api/portal/ib/withdrawals': (b) => {
      const req = b as { amount: string; requestId: string };
      rows = [{ ref: req.requestId, amount: '10.00', status: 'PENDING', cancellable: true, processing: false, createdAt: '2027-01-06T01:00:00' }];
      return { body: rows[0] };
    },
  });
  renderAt();
  fireEvent.change(await screen.findByTestId('wd-amount'), { target: { value: '10.00' } });
  fireEvent.click(screen.getByTestId('wd-submit'));
  expect(await screen.findByTestId('wd-msg')).toHaveTextContent('10.00');
  const post = calls.find((c) => c.method === 'POST' && c.path === '/api/portal/ib/withdrawals')!;
  expect(post.body).toMatchObject({ amount: '10.00' });
  const rid = (post.body as { requestId: string }).requestId;
  expect(rid).toBeTruthy();
  const card = screen.getByTestId('cwd');
  expect(await within(card).findByText('审核中')).toBeInTheDocument();
  rows = [{ ...(rows[0] as object), status: 'WITHDRAWN', cancellable: false }];
  calls.length = 0;
  fireEvent.click(within(card).getByTestId('wd-cancel'));
  await waitFor(() => expect(calls.some((c) => c.method === 'POST' && c.path === `/api/portal/ib/withdrawals/${rid}/cancel`)).toBe(true));
  expect(await within(card).findByText('已撤回')).toBeInTheDocument();
});

test('🟡14 提佣被财务驳回：记录写"已驳回"（和出金同一个说法），金额单位是 USDT', async () => {
  backend({
    'GET /api/portal/ib/commission-summary': { body: { ...SUMMARY, pending: '0.00', balance: '12.00', available: '12.00' } },
    'GET /api/portal/ib/withdrawals': { body: { items: [{ ref: 'r1', amount: '10.00', status: 'REJECTED', cancellable: false, processing: false, createdAt: '2027-01-06T01:00:00' }] } },
  });
  renderAt();
  const card = await screen.findByTestId('cwd');
  expect(await within(card).findByText('已驳回')).toBeInTheDocument();
  expect(within(card).queryByText('未通过')).toBeNull();
  expect(card).toHaveTextContent('金额 USDT');
});

test('第 7 批 B7-2 ④（crm-batch-b#5）提佣审批通过、恢复数据待确认（APPROVED_WAITING）：客户看到"已通过·处理中"，不提恢复；英文界面也翻', async () => {
  backend({
    'GET /api/portal/ib/commission-summary': { body: { ...SUMMARY, pending: '0.00', balance: '12.00', available: '2.00' } },
    'GET /api/portal/ib/withdrawals': { body: { items: [{ ref: 'r1', amount: '10.00', status: 'APPROVED_WAITING', cancellable: false, processing: false, createdAt: '2027-01-06T01:00:00' }] } },
  });
  renderAt();
  const card = await screen.findByTestId('cwd');
  expect(await within(card).findByText('已通过·处理中')).toBeInTheDocument();
  expect(card).not.toHaveTextContent('APPROVED_WAITING');
  expect(card).not.toHaveTextContent('恢复');
  await i18n.changeLanguage('en');
  expect(await within(card).findByText('Approved, processing')).toBeInTheDocument();
});

test('AC-11-10 超过可提：后端回 COMMISSION_OVER_AVAILABLE → 提示最多可提；佣金被冻结时按钮灰', async () => {
  backend({
    'GET /api/portal/ib/commission-summary': { body: { ...SUMMARY, balance: '12.00', available: '12.00' } },
    'POST /api/portal/ib/withdrawals': { status: 409, body: { code: 'COMMISSION_OVER_AVAILABLE', message: 'x', available: '12.00' } },
  });
  renderAt();
  fireEvent.change(await screen.findByTestId('wd-amount'), { target: { value: '13' } });
  fireEvent.click(screen.getByTestId('wd-submit'));
  expect(await screen.findByTestId('wd-msg')).toHaveTextContent('12.00');
});

test('R-11-09 佣金被冻结：提佣按钮灰', async () => {
  backend({ 'GET /api/portal/ib/commission-summary': { body: { ...SUMMARY, balance: '12.00', available: '0.00', commissionFrozen: true } } });
  renderAt();
  expect(await screen.findByTestId('wd-submit')).toBeDisabled();
});

// 第 6 批 B6-9g LB-2（AC-35-06 L18）：明细按成交时间，默认近 30 天、前端显式发；"全部" = 最近 12 个月
describe('B6-9g L18 佣金明细时间段', () => {
  const D7 = 'GET /api/portal/ib/commissions?size=20&span=7d';
  const lists = (calls: { method: string; path: string }[]) => calls.filter((c) => c.path.startsWith('/api/portal/ib/commissions?')).map((c) => `${c.method} ${c.path}`);
  const pick = async (title: string) => {
    await userEvent.click(screen.getByRole('combobox', { name: '日期范围' }));
    await userEvent.click(await screen.findByTitle(title));
  };
  const table = () => screen.getAllByRole('table').find((el) => !el.closest('[data-testid="cwd"]'))!;

  test('首次就带 span=30d、下拉"近 30 天"、写后端回的起止；近 7 天没有 → "没有符合筛选条件的结果"，清除筛选回到 span=30d；"全部"写"最近 12 个月"', async () => {
    const calls = backend({ [D7]: { body: { items: [], total: 0, size: 20, next: null, stats: { from: '2026-12-30', to: '2027-01-05' } } } });
    renderAt();
    await screen.findAllByText('880001');
    expect(lists(calls)[0]).toBe(D30);
    expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('近 30 天');
    expect(screen.getByTestId('range-hint')).toHaveTextContent('2026-12-07 至 2027-01-05');
    await pick('近 7 天');
    expect(await screen.findByTestId('empty-filtered')).toHaveTextContent('没有符合筛选条件的结果');
    expect(lists(calls)).toContain(D7);
    expect(screen.queryByText('880001')).toBeNull();
    await userEvent.click(screen.getByTestId('clear-filters'));
    await waitFor(() => expect(lists(calls).slice(-1)[0]).toBe(D30));
    await userEvent.click(screen.getByRole('combobox', { name: '日期范围' }));
    expect(await screen.findByTitle('全部（最近 12 个月）')).toBeInTheDocument();
  }, 90_000);

  test('默认时间段下没有：说明只显示所选时间段（没有清除筛选）', async () => {
    backend({ [D30]: { body: { items: [], total: 0, size: 20, next: null, stats: { from: '2026-12-07', to: '2027-01-05' } } } });
    renderAt();
    expect(await screen.findByTestId('empty-span')).toHaveTextContent('只显示所选时间段');
    expect(screen.queryByTestId('clear-filters')).toBeNull();
  });

  test('"自定义"没填日期仍发 span=30d；超 12 个月不发请求、写提示、不留旧行；换近 7 天出错不留旧行和范围提示、可重试', async () => {
    let fail = false;
    const calls = backend({ [D7]: () => (fail ? { status: 500, body: { code: 'BOOM' } } : { body: { items: [], total: 0, size: 20, next: null, stats: {} } }) });
    renderAt();
    await screen.findAllByText('880001');
    await pick('自定义');
    const start = await screen.findByPlaceholderText('开始日期');
    for (const u of lists(calls)) expect(u, '每个明细请求都带时间参数').toMatch(/[?&](span|from|to)=/);
    const before = lists(calls).length;
    await userEvent.click(start);
    await userEvent.type(start, '2025-01-01');
    const end = screen.getByPlaceholderText('结束日期');
    await userEvent.click(end);
    await userEvent.type(end, '2026-12-09{enter}');
    expect(await screen.findByTestId('range-err')).toHaveTextContent('最长 12 个月');
    expect(lists(calls).length).toBe(before);
    expect(within(table()).queryByText('880001')).toBeNull();
    await pick('近 30 天');
    expect(await within(table()).findAllByText('880001')).toHaveLength(2);
    fail = true;
    await pick('近 7 天');
    expect(await screen.findByTestId('load-error')).toBeInTheDocument();
    expect(within(table()).queryByText('880001')).toBeNull();
    expect(screen.queryByTestId('range-hint')).toBeNull();
    // 上面的汇总卡片还在（只是明细出错）
    expect(screen.getByTestId('c-pending')).toHaveTextContent('12.00');
  }, 90_000);
});

// crm-proto-gap-2 H3（原型 ibcomm）：明细的统计卡（后端按筛完的全部明细算）、成交号 / 状态 / 产品筛选、按哪版规则、未配返佣
describe('crm-proto-gap-2 H3 佣金明细统计、筛选、按哪版规则', () => {
  const rule = { plan: 'A 方案', planVersion: 3, chainVersion: 2, unconfigured: false };
  const STATS = { from: '2026-12-07', to: '2027-01-05', deals: 3, lots: '4.00', amount: '12.00', symbols: ['EURUSD', 'XAUUSD'] };
  const rows = [
    { ...item('6.00'), ...rule },
    { ...item('6.00'), ...rule, chainVersion: null, deal: '7002' },
    { ...item('0.00'), symbol: 'XAUUSD', lots: '2.00', deal: '7003', plan: null, planVersion: null, chainVersion: null, unconfigured: true },
  ];
  const lists = (calls: { method: string; path: string }[]) => calls.filter((c) => c.path.startsWith('/api/portal/ib/commissions?')).map((c) => c.path);
  const table = () => screen.getAllByRole('table').find((el) => !el.closest('[data-testid="cwd"]'))!;

  test('统计卡显示后端按筛选算的成交笔数、计佣手数、我拿合计；每行写按哪版规则；未配返佣写"未配置"、状态"未配返佣·记 0"并附说明', async () => {
    backend({ [D30]: { body: { items: rows, total: 3, size: 20, next: null, stats: STATS } } });
    renderAt();
    expect(await screen.findByTestId('c-stat-deals')).toHaveTextContent('3');
    expect(screen.getByTestId('c-stat-lots')).toHaveTextContent('4.00');
    expect(screen.getByTestId('c-stat-amount')).toHaveTextContent('12.00');
    const rules = within(table()).getAllByTestId('c-rule').map((el) => el.textContent);
    expect(rules).toEqual(['A 方案 v3 · 链路额度 v2', 'A 方案 v3', '未配置']);
    expect(within(table()).getByText('未配返佣·记 0')).toBeInTheDocument();
    expect(screen.getByTestId('c-unconfigured-note')).toHaveTextContent('之后配好只对新成交生效');
  });

  test('统计卡按后端的全部明细写，不是本页行数（有下一页时成交笔数大于本页的行）', async () => {
    backend({ [D30]: { body: { items: rows, total: 25, size: 20, next: 'n1', stats: { ...STATS, deals: 25, lots: '30.00', amount: '150.00' } } } });
    renderAt();
    expect(await screen.findByTestId('c-stat-deals')).toHaveTextContent('25');
    expect(within(table()).getAllByTestId('c-rule')).toHaveLength(3);
    expect(screen.getByTestId('c-stat-lots')).toHaveTextContent('30.00');
    expect(screen.getByTestId('c-stat-amount')).toHaveTextContent('150.00');
  });

  test('按成交号、状态、产品筛：请求带上参数（和时间段一起）；清除筛选全部去掉；坏成交号 400 显示原因、不留旧行和统计', async () => {
    const calls = backend({
      [D30]: { body: { items: rows, total: 3, size: 20, next: null, stats: STATS } },
      [`${D30}&deal=7002`]: { body: { items: [rows[1]], total: 1, size: 20, next: null, stats: { ...STATS, deals: 1, lots: '1.00', amount: '6.00' } } },
      [`${D30}&deal=7002&status=UNCONFIGURED`]: { body: { items: [], total: 0, size: 20, next: null, stats: { ...STATS, deals: 0, lots: '0.00', amount: '0.00' } } },
      [`${D30}&deal=7002&status=UNCONFIGURED&symbol=XAUUSD`]: { body: { items: [], total: 0, size: 20, next: null, stats: { ...STATS, deals: 0, lots: '0.00', amount: '0.00' } } },
      [`${D30}&deal=12a`]: { status: 400, body: { code: 'BAD_FILTER', message: '成交号只能是数字' } },
    });
    renderAt();
    await screen.findByTestId('c-stat-deals');
    const deal = screen.getByTestId('c-deal');
    await userEvent.type(deal, '7002{enter}');
    await waitFor(() => expect(lists(calls)).toContain('/api/portal/ib/commissions?size=20&span=30d&deal=7002'));
    await waitFor(() => expect(screen.getByTestId('c-stat-deals')).toHaveTextContent('1'));
    expect(screen.getByTestId('c-stat-amount')).toHaveTextContent('6.00');
    await userEvent.click(screen.getByRole('combobox', { name: '状态' }));
    await userEvent.click(await screen.findByTitle('未配返佣·记 0'));
    await waitFor(() => expect(lists(calls)).toContain('/api/portal/ib/commissions?size=20&span=30d&deal=7002&status=UNCONFIGURED'));
    await userEvent.click(screen.getByRole('combobox', { name: '产品' }));
    await userEvent.click(await screen.findByTitle('XAUUSD'));
    await waitFor(() => expect(lists(calls)).toContain('/api/portal/ib/commissions?size=20&span=30d&deal=7002&status=UNCONFIGURED&symbol=XAUUSD'));
    expect(await screen.findByTestId('empty-filtered')).toBeInTheDocument();
    await userEvent.click(screen.getByTestId('clear-filters'));
    await waitFor(() => expect(lists(calls).slice(-1)[0]).toBe('/api/portal/ib/commissions?size=20&span=30d'));
    await waitFor(() => expect(screen.getByTestId('c-stat-deals')).toHaveTextContent('3'));
    await userEvent.clear(deal);
    await userEvent.type(deal, '12a{enter}');
    expect(await screen.findByTestId('c-bad-filter')).toHaveTextContent('成交号只能填数字');
    expect(screen.queryByTestId('c-stat-deals')).toBeNull();
    expect(within(table()).queryByText('7003')).toBeNull();
  }, 90_000);

  // crm-flaky-e2e#1（e2e portal-ib-stats.spec.ts:161 时红时绿的根因）：连着改两次筛选，先发的请求后回来，不能盖掉后发的结果
  test('后发先至：先选"待结算"（请求慢）再清掉，清掉后的全部明细先回来；慢的那个后回来也不盖掉——统计、行都停在全部', async () => {
    // crm-latest-request#1（审查 #43 🟢2）：清掉后的那次回的统计（5）和进页面那次（3）不同，等"5"才是等到了新回应——
    // 旧写法等"3"，进页面那次本来就是 3，没等到新回应就往下走了
    let all = 0;
    backend({
      [D30]: () => ({ body: { items: rows, total: 3, size: 20, next: null, stats: all++ === 0 ? STATS : { ...STATS, deals: 5 } } }),
      [`${D30}&status=PENDING`]: { body: { items: [rows[0], rows[1]], total: 2, size: 20, next: null, stats: { ...STATS, deals: 2, lots: '2.00', amount: '12.00' } } },
    });
    // 给"待结算"那次请求加一道闸：放行前不回
    const inner = globalThis.fetch;
    let release!: () => void;
    const gate = new Promise<void>((r) => { release = r; });
    let slowSent = false;
    vi.stubGlobal('fetch', async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      if (url.endsWith('&status=PENDING')) { slowSent = true; await gate; }
      return inner(input, init);
    });
    const { container } = renderAt();
    expect(await screen.findByTestId('c-stat-deals')).toHaveTextContent('3');
    await userEvent.click(screen.getByRole('combobox', { name: '状态' }));
    await userEvent.click(await screen.findByTitle('待结算'));
    await waitFor(() => expect(slowSent).toBe(true));
    // 清掉状态（Select 的清除图标按下即清）→ 发不带筛选的请求，马上回来
    const clear = container.querySelector('[data-testid="c-status"] .ant-select-clear')!;
    expect(clear).not.toBeNull();
    fireEvent.mouseDown(clear);
    await waitFor(() => expect(screen.getByTestId('c-stat-deals')).toHaveTextContent('5'));
    // 放行慢的那次，让它后回来
    release();
    await new Promise((r) => setTimeout(r, 100));
    expect(screen.getByTestId('c-stat-deals')).toHaveTextContent('5');
    expect(within(table()).getByText('7003')).toBeInTheDocument();
    expect(container.querySelector('[data-testid="c-status"] .ant-select-selection-item')).toBeNull();
  }, 90_000);

  test('翻页期间换了筛选：旧筛选的下一页后回来，不接到新结果后面', async () => {
    backend({
      [D30]: { body: { items: rows, total: 25, size: 20, next: 'n1', stats: { ...STATS, deals: 25 } } },
      [`${D30}&after=n1`]: { body: { items: [{ ...rows[0], deal: '7999' }], total: 25, size: 20, next: null, stats: { ...STATS, deals: 25 } } },
      [`${D30}&status=PENDING`]: { body: { items: [rows[0]], total: 1, size: 20, next: null, stats: { ...STATS, deals: 1 } } },
    });
    const inner = globalThis.fetch;
    let release!: () => void;
    const gate = new Promise<void>((r) => { release = r; });
    let pageSent = false;
    vi.stubGlobal('fetch', async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      if (url.endsWith('&after=n1')) { pageSent = true; await gate; }
      return inner(input, init);
    });
    renderAt();
    expect(await screen.findByTestId('c-stat-deals')).toHaveTextContent('25');
    await userEvent.click(screen.getByRole('button', { name: /加载更多/ }));
    await waitFor(() => expect(pageSent).toBe(true));
    await userEvent.click(screen.getByRole('combobox', { name: '状态' }));
    await userEvent.click(await screen.findByTitle('待结算'));
    await waitFor(() => expect(screen.getByTestId('c-stat-deals')).toHaveTextContent('1'));
    release();
    await new Promise((r) => setTimeout(r, 100));
    expect(within(table()).queryByText('7999')).toBeNull();
    expect(within(table()).getAllByTestId('c-rule')).toHaveLength(1);
  }, 90_000);
});
