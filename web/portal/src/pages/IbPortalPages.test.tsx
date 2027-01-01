import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { AppRoutes } from '../App';
import i18n from '../i18n';
import { ME, mockApi, type Reply } from '../test/mockApi';

// B5-10 IB 门户 › 名下客户（打码，AC-36-03、AC-02-57）、我每手拿多少（只给自己，AC-07-57）；只给 IB 显示
vi.setConfig({ testTimeout: 30_000 });

const CLIENTS = {
  items: [
    { account: 5100500, client: 'R**', email: 'r***@example.com', kyc: 'VERIFIED', typeZh: '标准账户', typeEn: 'Standard', source: 'DIRECT', via: null, openedAt: '2026-12-01 10:00:00' },
    { account: 5100600, client: 'G**', email: 'g***@example.com', kyc: 'NOT_VERIFIED', typeZh: '标准账户', typeEn: 'Standard', source: 'SUB', via: 'R**', openedAt: '2026-12-02 10:00:00' },
    { account: null, client: 'D**', email: 'd***@example.com', kyc: 'NOT_VERIFIED', typeZh: null, typeEn: null, source: 'DIRECT', via: null, openedAt: null },
  ],
  stats: { accounts: 2, direct: 2, viaSub: 1 },
};
const RATES = {
  plan: '标准方案 A',
  version: { chainVersion: 3, effectiveFrom: '2026-12-05 10:12:40' },
  columns: [{ kind: 'DIRECT', via: null }, { kind: 'VIA', via: 'R**' }],
  rows: [
    { typeZh: '标准账户', typeEn: 'Standard', product: 'Forex\\Major', single: false, rates: ['6.00', '4.00'] },
    { typeZh: '标准账户', typeEn: 'Standard', product: 'XAUUSD', single: true, rates: [null, null] },
  ],
};

function backend(isIb: boolean, routes: Record<string, Reply> = {}) {
  return mockApi({
    'GET /api/portal/auth/me': { body: { ...ME, isIb } },
    'GET /api/ping': { body: { serverDay: '2027-01-05', serverOffsetHours: 2 } },
    'GET /api/portal/ib/customers': { body: CLIENTS },
    'GET /api/portal/ib/rates': { body: RATES },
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

test('B5-10 不是 IB：导航里没有"名下客户""我每手拿多少"；直接打开看到只对 IB 开放', async () => {
  backend(false, { 'GET /api/portal/ib/customers': { status: 404, body: { code: 'NOT_IB', message: '你还不是 IB' } } });
  renderAt('/ib/clients');
  expect(await screen.findByText('这个页面只对 IB 开放。')).toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '名下客户' })).not.toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '我每手拿多少' })).not.toBeInTheDocument();
});

test('AC-36-03 AC-02-57 名下客户：按交易账号列，客户打码、认证只写已认证、来源直属 / 经 R**；还没开户的也列出', async () => {
  backend(true);
  renderAt('/ib/clients');
  expect(await screen.findByRole('heading', { level: 1, name: '名下客户' })).toBeInTheDocument();
  expect(screen.getByRole('button', { name: '名下客户' })).toBeInTheDocument();
  const table = await screen.findByRole('table');
  expect(within(table).getByText('R**')).toBeInTheDocument();
  expect(within(table).getByText('r***@example.com')).toBeInTheDocument();
  expect(within(table).getByText('已认证')).toBeInTheDocument();
  expect(within(table).getByText('经 R**')).toBeInTheDocument();
  expect(within(table).getByText('还没有账号')).toBeInTheDocument();
  expect(screen.getByTestId('ib-clients-stats')).toHaveTextContent('交易账号 2 · 直属 2 · 经下级 1');
});

test('AC-07-57 我每手拿多少：直属客户 6.00、经 R** 的客户 4.00；没填的格子写未配置', async () => {
  backend(true);
  renderAt('/ib/rates');
  expect(await screen.findByRole('heading', { level: 1, name: '我每手拿多少' })).toBeInTheDocument();
  const table = await screen.findByRole('table');
  expect(within(table).getAllByText('直属客户').length).toBeGreaterThan(0);
  expect(within(table).getAllByText('经 R** 的客户').length).toBeGreaterThan(0);
  expect(within(table).getByText('6.00')).toBeInTheDocument();
  expect(within(table).getByText('4.00')).toBeInTheDocument();
  expect(within(table).getAllByText('未配置，成交记 0')).toHaveLength(2);
  expect(screen.getByTestId('ib-rates-version')).toHaveTextContent('标准方案 A · 链路额度 v3 · 2026-12-05 10:12:40 起生效（服务器时间）');
});

// 第 6 批 B6-9g LB-2（AC-35-06 L17）：名下客户按开户时间；IB 自己的客户目录，默认"全部"不带时间参数（LB-2 例外，同管理后台 L11 员工）
describe('B6-9g L17 名下客户时间段', () => {
  const D30 = 'GET /api/portal/ib/customers?span=30d';
  const lists = (calls: { method: string; path: string }[]) => calls.filter((c) => c.path.startsWith('/api/portal/ib/customers')).map((c) => `${c.method} ${c.path}`);
  const pick = async (title: string) => {
    await userEvent.click(screen.getByRole('combobox', { name: '日期范围' }));
    await userEvent.click(await screen.findByTitle(title));
  };

  test('默认"全部（不限时间）"、不带时间参数；选近 30 天带 span=30d、写起止、统计按筛完的；没有 → 筛选后为空 + 清除筛选回到不带时间参数', async () => {
    const calls = backend(true, { [D30]: { body: { items: [], stats: { accounts: 0, direct: 0, viaSub: 0, from: '2026-12-07', to: '2027-01-05' } } } });
    renderAt('/ib/clients');
    expect(await within(await screen.findByRole('table')).findByText('R**')).toBeInTheDocument();
    expect(lists(calls)[0]).toBe('GET /api/portal/ib/customers');
    expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('全部（不限时间）');
    expect(screen.queryByTestId('range-hint')).toBeNull();
    await pick('近 30 天');
    expect(await screen.findByTestId('empty-filtered')).toHaveTextContent('没有符合筛选条件的结果');
    expect(lists(calls)).toContain(D30);
    expect(screen.getByTestId('range-hint')).toHaveTextContent('2026-12-07 至 2027-01-05');
    expect(screen.getByTestId('ib-clients-stats')).toHaveTextContent('交易账号 0 · 直属 0 · 经下级 0');
    await userEvent.click(screen.getByTestId('clear-filters'));
    await waitFor(() => expect(lists(calls).slice(-1)[0]).toBe('GET /api/portal/ib/customers'));
    expect(await within(screen.getByRole('table')).findByText('R**')).toBeInTheDocument();
  }, 90_000);

  // crm-latest-request#1：先选近 30 天（请求慢），再选近 7 天（先回来）；等只在近 7 天回应里的 N**，再放行慢的——不把 S** 盖回来
  test('后发先至：近 30 天的请求后回来，不盖掉近 7 天的结果', async () => {
    const row = (client: string, account: number) => ({ ...CLIENTS.items[0], client, account });
    backend(true, {
      [D30]: { body: { items: [row('S**', 5100701)], stats: { accounts: 1, direct: 1, viaSub: 0, from: '2026-12-07', to: '2027-01-05' } } },
      'GET /api/portal/ib/customers?span=7d': { body: { items: [row('N**', 5100702)], stats: { accounts: 1, direct: 1, viaSub: 0, from: '2026-12-30', to: '2027-01-05' } } },
    });
    const inner = globalThis.fetch;
    let release!: () => void;
    const gate = new Promise<void>((r) => { release = r; });
    let slowSent = false;
    vi.stubGlobal('fetch', async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      if (url.endsWith('?span=30d')) { slowSent = true; await gate; }
      return inner(input, init);
    });
    renderAt('/ib/clients');
    expect(await within(await screen.findByRole('table')).findByText('R**')).toBeInTheDocument();
    await pick('近 30 天');
    await waitFor(() => expect(slowSent).toBe(true));
    await pick('近 7 天');
    expect(await within(screen.getByRole('table')).findByText('N**')).toBeInTheDocument();
    release();
    await new Promise((r) => setTimeout(r, 100));
    expect(within(screen.getByRole('table')).getByText('N**')).toBeInTheDocument();
    expect(screen.queryByText('S**')).toBeNull();
    expect(screen.getByTestId('range-hint')).toHaveTextContent('2026-12-30 至 2027-01-05');
  }, 90_000);

  test('自定义超 12 个月不发请求、写提示、不留旧行', async () => {
    const calls = backend(true);
    renderAt('/ib/clients');
    expect(await within(await screen.findByRole('table')).findByText('R**')).toBeInTheDocument();
    await pick('自定义');
    const start = await screen.findByPlaceholderText('开始日期');
    const before = lists(calls).length;
    await userEvent.click(start);
    await userEvent.type(start, '2025-01-01');
    const end = screen.getByPlaceholderText('结束日期');
    await userEvent.click(end);
    await userEvent.type(end, '2026-12-09{enter}');
    expect(await screen.findByTestId('range-err')).toHaveTextContent('最长 12 个月');
    expect(lists(calls).length).toBe(before);
    expect(within(screen.getByRole('table')).queryByText('R**')).toBeNull();
  }, 90_000);
});

// crm-proto-gap-2 H2：名下客户的"用户组"（账号类型名）、"本月手数"列和统计，来源 / 用户组筛选发参数（后端筛、统计跟着变）
describe('crm-proto-gap-2 H2 名下客户本月手数、筛选', () => {
  const withLots = {
    items: [
      { ...CLIENTS.items[0], typeCode: 'STD', lots: '2.75' },
      { ...CLIENTS.items[1], typeCode: 'STD', lots: '0.00' },
      { ...CLIENTS.items[2], lots: null },
    ],
    stats: { accounts: 2, direct: 2, viaSub: 1, lots: '2.75' },
    types: [{ code: 'STD', zh: '标准账户', en: 'Standard' }],
  };
  test('列：用户组、本月手数（没开户写 —）；统计写本月手数；按来源、用户组筛发参数，统计跟着后端回的', async () => {
    const calls = backend(true, {
      'GET /api/portal/ib/customers': { body: withLots },
      'GET /api/portal/ib/customers?source=SUB': { body: { items: [withLots.items[1]], stats: { accounts: 1, direct: 0, viaSub: 1, lots: '0.00' }, types: withLots.types } },
      'GET /api/portal/ib/customers?source=SUB&type=STD': { body: { items: [withLots.items[1]], stats: { accounts: 1, direct: 0, viaSub: 1, lots: '0.00' }, types: withLots.types } },
    });
    renderAt('/ib/clients');
    const table = await screen.findByRole('table');
    expect(within(table).getAllByRole('columnheader').map((el) => el.textContent)).toEqual(expect.arrayContaining(['用户组', '本月手数']));
    expect(within(table).queryByText('账号类型')).toBeNull();
    expect(within(table).getAllByTestId('ib-client-lots').map((el) => el.textContent)).toEqual(['2.75', '0.00']);
    expect(screen.getByTestId('ib-clients-stats')).toHaveTextContent('交易账号 2 · 直属 2 · 经下级 1 · 本月手数 2.75');
    await userEvent.click(screen.getByRole('combobox', { name: '来源' }));
    await userEvent.click(await screen.findByTitle('经下级'));
    await waitFor(() => expect(screen.getByTestId('ib-clients-stats')).toHaveTextContent('交易账号 1 · 直属 0 · 经下级 1 · 本月手数 0.00'));
    await userEvent.click(screen.getByRole('combobox', { name: '用户组' }));
    await userEvent.click(await screen.findByTitle('标准账户'));
    await waitFor(() => expect(calls.some((c) => c.path === '/api/portal/ib/customers?source=SUB&type=STD')).toBe(true));
  });
});
