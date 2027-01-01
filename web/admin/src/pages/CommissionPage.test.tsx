import { render, screen, waitFor, within } from '@testing-library/react';
import { LONG, setupUser } from '../testsupport/user';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import { apiError, bodyOf, json, loggedIn, gateFirst, settle } from '../testsupport/api';
import { money } from './CommissionPage';
import { clearListState } from '../listState';

// 整个文件统一 25 秒超时（#132 审查 🟡1：负载高时 5 秒默认值会误红；原来逐条写的 25_000 收到这里）
vi.setConfig({ testTimeout: 25_000 });

// B6-9c：时间段记在 sessionStorage（LB-6），每条用例从默认近 30 天开始
beforeEach(() => clearListState());

const ME = { staffId: 7, name: '运营 O1', superAdmin: false, testAdmin: false, perms: ['FY-05'] };

const row = (ib: number, layer: number, amount: string, over: object = {}) => ({
  deal: 5001, login: 880001, timeUtc: '2027-01-05T09:56:00', serverDay: '2027-01-05', ibId: ib, ibNo: `C00000${ib}`, ibName: `IB${ib}`, layer,
  group: 'real\\std', symbolGroup: 'Forex\\Major', symbol: '', lots: '1', rate: amount, amount, reason: null, status: 'PENDING', ...over,
});

function renderAt(path: string) {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <Providers>
        <App />
      </Providers>
    </MemoryRouter>,
  );
}

describe('B5-2 佣金明细', () => {
  it('千分位、两位小数，不经浮点', () => {
    expect(money('1234567.5')).toBe('1,234,567.50');
    expect(money('0.00')).toBe('0.00');
    expect(money('-1000')).toBe('-1,000.00');
    expect(money(null)).toBe('—');
  });

  it('列出这笔成交链上每个 IB 的佣金，统计卡是当前筛选合计；按账号筛选带上 login', async () => {
    const user = setupUser();
    const items = [row(3, 3, '6.00'), row(2, 2, '3.00'), row(1, 1, '1.00', { reason: 'UNCONFIGURED' })];
    loggedIn({
      '/api/admin/commission/items?size=20&span=30d': () => json({ items, total: 3, size: 20, next: null, stats: { items: 3, deals: 1, amount: '1234.50' } }),
      '/api/admin/commission/items?size=20&span=30d&login=880001': () => json({ items: items.slice(0, 1), total: 1, size: 20, next: null,
        stats: { items: 1, deals: 1, amount: '6.00' } }),
    }, ME);
    renderAt('/commission');
    expect(await screen.findByText('C000003 · IB3', {}, LONG)).toBeInTheDocument();
    const table = screen.getByRole('table');
    expect(within(table).getAllByText('待结算')).toHaveLength(3);
    expect(within(table).getByText('未配返佣')).toBeInTheDocument();
    expect(within(screen.getByTestId('comm-stats')).getByText('1,234.50')).toBeInTheDocument();

    await user.type(screen.getAllByLabelText('交易账号')[0], '880001');
    await user.click(screen.getByRole('button', { name: '查询' }));
    await waitFor(() => expect(within(screen.getByTestId('comm-stats')).getByText('6.00')).toBeInTheDocument(), LONG);
  });

  it('没有 FY-05 看不到', async () => {
    loggedIn({}, { ...ME, perms: ['FY-01'] });
    renderAt('/commission');
    expect(await screen.findByText('没有权限', {}, LONG)).toBeInTheDocument();
  });
});

describe('B5-3 日结单', () => {
  const st = (id: number, ib: number, amount: string, over: object = {}) => ({
    id, serverDay: '2027-01-05', ibId: ib, ibNo: `C00000${ib}`, ibName: `IB${ib}`, status: 'CREDITED', items: 2, deals: 2, lots: '2.00', amount,
    lateDeals: 0, repaid: '0.00', fundTxNo: `COM-270106-00000${id}`, settledAtUtc: '2027-01-05T22:20:00', ...over,
  });

  it('AC-11-01：日结单每个 IB 一张，已入账 / 已冻结、迟到成交、资金单号；统计卡是当前筛选合计；按状态筛选带上 status', async () => {
    const user = setupUser();
    const items = [st(3, 3, '12.00', { lateDeals: 1 }), st(2, 2, '6.00', { status: 'FROZEN', fundTxNo: null }), st(1, 1, '2.00')];
    loggedIn({
      '/api/admin/commission/settlements?size=20&span=30d': () => json({ items, total: 3, size: 20, next: null, stats: { settlements: 3, amount: '20.00', frozen: 1 } }),
      '/api/admin/commission/settlements?size=20&span=30d&status=FROZEN': () => json({ items: items.slice(1, 2), total: 1, size: 20, next: null,
        stats: { settlements: 1, amount: '6.00', frozen: 1 } }),
    }, ME);
    renderAt('/commission?tab=settlements');
    expect(await screen.findByText('C000003 · IB3', {}, LONG)).toBeInTheDocument();
    const table = screen.getByRole('table');
    expect(within(table).getAllByText('已入账')).toHaveLength(2);
    expect(within(table).getByText('已冻结')).toBeInTheDocument();
    expect(within(table).getByText('含迟到成交 1 笔')).toBeInTheDocument();
    expect(within(table).getByText('COM-270106-000003')).toBeInTheDocument();
    expect(within(screen.getByTestId('settle-stats')).getByText('20.00')).toBeInTheDocument();

    await user.click(screen.getByRole('combobox', { name: '状态' }));
    await user.click(await screen.findByTitle('已冻结'));
    await user.click(screen.getByRole('button', { name: '查询' }));
    await waitFor(() => expect(within(screen.getByTestId('settle-stats')).getByText('6.00')).toBeInTheDocument(), LONG);
  });

  it('从佣金明细切到日结单', async () => {
    const user = setupUser();
    loggedIn({
      '/api/admin/commission/items?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: { items: 0, deals: 0, amount: '0.00' } }),
      '/api/admin/commission/settlements?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: { settlements: 0, amount: '0.00', frozen: 0 } }),
    }, ME);
    renderAt('/commission');
    expect(await screen.findByText('没有佣金明细', {}, LONG)).toBeInTheDocument();
    await user.click(screen.getByText('日结单'));
    expect(await screen.findByText('没有日结单', {}, LONG)).toBeInTheDocument();
  });
});

describe('B5-5 跳过·数据不完整', () => {
  const sk = (deal: number, over: object = {}) => ({
    deal, login: 880001, symbol: 'EURUSD', lots: '1.00', timeUtc: '2027-01-05T09:56:00', timeServer: '2027-01-05T11:56:00', serverOffset: 2,
    dstHour: false, serverDay: '2027-01-05', ...over,
  });
  const LIST = '/api/admin/commission/skipped-deals?size=20';
  const RECALC = '/api/admin/commission/deals/7001/recalc';

  // crm-latest-request#1：进页面那次（不带账号）压住不回，按账号查的先回来；等只在新回应里的 7009，再放行旧的——7001 不被盖回来
  it('后发先至：进页面那次后回来，不盖掉按账号查的结果', async () => {
    const user = setupUser();
    const g = gateFirst(() => json({ items: [sk(7001)], total: 1, size: 20, next: null }));
    loggedIn({
      [LIST]: g.handler,
      [`${LIST}&login=880009`]: () => json({ items: [sk(7009, { login: 880009 })], total: 1, size: 20, next: null }),
    }, { ...ME, perms: ['FY-05', 'FY-07'] });
    renderAt('/commission?tab=skipped');
    await waitFor(() => expect(g.calls()).toBe(1), LONG);
    await user.type(screen.getAllByLabelText('交易账号')[0], '880009');
    await user.click(screen.getByRole('button', { name: '查询' }));
    expect(await screen.findByTestId('recalc-7009', {}, LONG)).toBeInTheDocument();
    g.release();
    await settle();
    expect(screen.getByTestId('recalc-7009')).toBeInTheDocument();
    expect(screen.queryByTestId('recalc-7001')).toBeNull();
  });

  it('AC-11-64：列出跳过的成交，按账号筛选带 login；重新计算要原因 + 二次确认，发出 {reason, confirm:true}，成功后刷新', async () => {
    const user = setupUser();
    let listed = [sk(7001), sk(7002, { dstHour: true, timeUtc: '2027-11-07T06:30:00', timeServer: '2027-11-07T08:30:00', serverOffset: 2 })];
    const f = loggedIn({
      [LIST]: () => json({ items: listed, total: listed.length, size: 20, next: null }),
      [`${LIST}&login=880001`]: () => json({ items: listed.slice(0, 1), total: 1, size: 20, next: null }),
      [RECALC]: () => { listed = listed.slice(1); return json({ ok: true, result: 'DONE', items: 3 }); },
    }, { ...ME, perms: ['FY-05', 'FY-07'] });
    renderAt('/commission?tab=skipped');
    expect(await screen.findByTestId('recalc-7001', {}, LONG)).toBeInTheDocument();
    expect(screen.getAllByText('跳过·数据不完整').length).toBeGreaterThanOrEqual(2);
    expect(screen.getByText('服务器 2027-11-07 08:30:00（GMT+2）')).toBeInTheDocument();

    await user.type(screen.getAllByLabelText('交易账号')[0], '880001');
    await user.click(screen.getByRole('button', { name: '查询' }));
    await waitFor(() => expect(screen.queryByTestId('recalc-7002')).not.toBeInTheDocument(), LONG);
    await user.click(screen.getByRole('button', { name: /^重\s*置$/ }));
    await screen.findByTestId('recalc-7002', {}, LONG);

    await user.click(screen.getByTestId('recalc-7001'));
    const dialog = await screen.findByRole('dialog');
    const ok = within(dialog).getByRole('button', { name: /重新计算/ });
    await user.click(ok);
    expect(await within(dialog).findByText('请写原因')).toBeInTheDocument();
    await user.type(within(dialog).getByLabelText('原因（必填，最多 200 字）'), '  补了 IB 关系  ');
    await user.click(ok);
    expect(await within(dialog).findByText('请勾选二次确认')).toBeInTheDocument();
    expect(bodyOf(f, RECALC)).toEqual([]);
    await user.click(within(dialog).getByRole('checkbox'));
    await user.click(ok);
    expect(await screen.findByText('成交 7001 已重新计算', {}, LONG)).toBeInTheDocument();
    expect(bodyOf(f, RECALC)).toEqual([{ reason: '补了 IB 关系', confirm: true }]);
    await waitFor(() => expect(screen.queryByTestId('recalc-7001')).not.toBeInTheDocument(), LONG);
  });

  it('B191：后端说没算成（还不完整 / 已不是跳过）就报错，不报成功', async () => {
    const user = setupUser();
    loggedIn({
      [LIST]: () => json({ items: [sk(7001)], total: 1, size: 20, next: null }),
      [RECALC]: () => apiError(409, 'STILL_INCOMPLETE', 'x'),
    }, { ...ME, perms: ['FY-05', 'FY-07'] });
    renderAt('/commission?tab=skipped');
    await user.click(await screen.findByTestId('recalc-7001', {}, LONG));
    const dialog = await screen.findByRole('dialog');
    await user.type(within(dialog).getByLabelText('原因（必填，最多 200 字）'), '补数据');
    await user.click(within(dialog).getByRole('checkbox'));
    await user.click(within(dialog).getByRole('button', { name: /重新计算/ }));
    expect(await within(dialog).findByText('数据还是不完整，这笔仍标「跳过·数据不完整」；请先补好数据', {}, LONG)).toBeInTheDocument();
    expect(screen.queryByText('成交 7001 已重新计算')).not.toBeInTheDocument();
  });

  it('只有 FY-05 没有 FY-07：能看，不能重新计算', async () => {
    loggedIn({ [LIST]: () => json({ items: [sk(7001)], total: 1, size: 20, next: null }) }, ME);
    renderAt('/commission?tab=skipped');
    expect(await screen.findByText('没有重新计算权限', {}, LONG)).toBeInTheDocument();
    expect(screen.queryByTestId('recalc-7001')).not.toBeInTheDocument();
  });

  it('T-12：明细里夏令时结束那一小时的成交带上服务器时间和 GMT', async () => {
    loggedIn({
      '/api/admin/commission/items?size=20&span=30d': () => json({ items: [row(3, 1, '6.00', { dstServerTime: '2027-11-07T08:30:00', dstGmt: 2 })], total: 1, size: 20,
        next: null, stats: { items: 1, deals: 1, amount: '6.00' } }),
    }, ME);
    renderAt('/commission');
    expect(await screen.findByText('服务器 2027-11-07 08:30:00（GMT+2）', {}, LONG)).toBeInTheDocument();
  });
});

// 第 6 批 B6-9c LB-2（AC-35-06 L5）：按成交时间，默认近 30 天、前端显式发（后端不带时间参数不筛）
describe('B6-9c L5 佣金明细时间段', () => {
  const I30 = '/api/admin/commission/items?size=20&span=30d';
  const I7 = '/api/admin/commission/items?size=20&span=7d';
  const pg = (items: object[], extra: object = {}) => json({ items, total: items.length, size: 20, next: null, stats: { items: items.length, deals: 1, amount: '6.00', ...extra } });
  const R30 = { from: '2026-11-10', to: '2026-12-09' };
  const R7 = { from: '2026-12-03', to: '2026-12-09' };
  const lists = (f: ReturnType<typeof loggedIn>) => f.mock.calls.map(([u]) => String(u)).filter((u) => u.startsWith('/api/admin/commission/items?'));

  it('首次请求就带 span=30d、下拉显示"近 30 天"、写后端回的起止；选"近 7 天"发 span=7d；原来的"从 / 到"输入框没了', async () => {
    const user = setupUser();
    const f = loggedIn({ [I30]: () => pg([row(3, 1, '6.00')], R30), [I7]: () => pg([], R7) }, ME);
    renderAt('/commission');
    expect(await screen.findByText('C000003 · IB3', {}, LONG)).toBeInTheDocument();
    expect(lists(f)[0]).toBe(I30);
    const box = screen.getByRole('combobox', { name: '日期范围' });
    expect(box.closest('.ant-select')).toHaveTextContent('近 30 天');
    expect(screen.getByTestId('range-hint')).toHaveTextContent('2026-11-10 至 2026-12-09');
    expect(screen.queryByPlaceholderText('YYYY-MM-DD')).toBeNull();
    await user.click(box);
    await user.click(await screen.findByTitle('近 7 天', {}, LONG));
    await waitFor(() => expect(lists(f)).toContain(I7), LONG);
    await waitFor(() => expect(screen.getByTestId('range-hint')).toHaveTextContent('2026-12-03 至 2026-12-09'), LONG);
  });

  it('空状态：默认时间段下没有 → 说明只显示所选时间段；近 7 天 + 账号没有 →"没有符合筛选的结果"，清除筛选（时间段、账号一起）回到 span=30d', async () => {
    const user = setupUser();
    const f = loggedIn({ [I30]: () => pg([], R30), [I7]: () => pg([], R7), '/api/admin/commission/items?size=20&span=7d&login=1': () => pg([], R7) }, ME);
    renderAt('/commission');
    expect(await screen.findByTestId('empty-span', {}, LONG)).toHaveTextContent('只显示所选时间段');
    expect(screen.getByTestId('empty-never')).toHaveTextContent('没有佣金明细');
    await user.click(screen.getByRole('combobox', { name: '日期范围' }));
    await user.click(await screen.findByTitle('近 7 天', {}, LONG));
    await user.type(screen.getAllByLabelText('交易账号')[0], '1');
    await user.click(screen.getByRole('button', { name: '查询' }));
    await waitFor(() => expect(lists(f)).toContain('/api/admin/commission/items?size=20&span=7d&login=1'), LONG);
    await user.click(await screen.findByTestId('clear-filters', {}, LONG));
    await waitFor(() => expect(lists(f).slice(-1)[0]).toBe(I30), LONG);
    expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('近 30 天');
    expect(screen.getAllByLabelText('交易账号')[0]).toHaveValue('');
  });

  it('选"自定义"没填日期仍发 span=30d；自定义超 12 个月前端拦（不发请求、写提示、不留旧行）；时间段记 sessionStorage；出错不留旧行和范围提示', async () => {
    const user = setupUser();
    let fail = false;
    const f = loggedIn({ [I30]: () => (fail ? apiError(500, 'BOOM') : pg([row(3, 1, '6.00')], R30)), [I7]: () => pg([row(2, 2, '3.00')], R7) }, ME);
    const { unmount } = renderAt('/commission');
    expect(await screen.findByText('C000003 · IB3', {}, LONG)).toBeInTheDocument();
    await user.click(screen.getByRole('combobox', { name: '日期范围' }));
    await user.click(await screen.findByTitle('自定义', {}, LONG));
    const start = await screen.findByPlaceholderText('开始日期', {}, LONG);
    for (const u of lists(f)) expect(u, '每个列表请求都带时间参数').toMatch(/[?&](span|from|to)=/);
    const before = lists(f).length;
    await user.click(start);
    await user.type(start, '2025-01-01');
    const end = screen.getByPlaceholderText('结束日期');
    await user.click(end);
    await user.type(end, '2026-12-09{enter}');
    expect(await screen.findByTestId('range-err', {}, LONG)).toHaveTextContent('最长 12 个月');
    expect(lists(f).length).toBe(before);
    expect(screen.queryByText('C000003 · IB3')).toBeNull();
    expect(screen.queryByTestId('range-hint')).toBeNull();
    await user.click(screen.getByRole('combobox', { name: '日期范围' }));
    await user.click(await screen.findByTitle('近 7 天', {}, LONG));
    expect(await screen.findByText('C000002 · IB2', {}, LONG)).toBeInTheDocument();
    unmount();
    renderAt('/commission');
    expect(await screen.findByText('C000002 · IB2', {}, LONG)).toBeInTheDocument();
    expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('近 7 天');
    fail = true;
    await user.click(screen.getByRole('combobox', { name: '日期范围' }));
    await user.click(await screen.findByTitle('近 30 天', {}, LONG));
    await waitFor(() => expect(screen.queryByText('C000002 · IB2')).toBeNull(), LONG);
    expect(screen.queryByTestId('range-hint')).toBeNull();
    expect(document.querySelector('.ant-alert-error')).not.toBeNull();
  });
});

// 第 6 批 B6-9d LB-2（AC-35-06 L6 日结单、L7 提佣单）：两张表同一套写法，按 #127 审查"同一套代码抄 N 份，用例覆盖每一份"表格驱动
const S30 = '/api/admin/commission/settlements?size=20&span=30d';
const W30 = '/api/admin/commission/withdrawals?size=20&span=30d';
describe.each([
  {
    name: 'L6 日结单', tab: 'settlements', base: '/api/admin/commission/settlements?size=20', key: 'commission.settlements', empty: '没有日结单',
    item: (n: number) => ({ id: n, serverDay: '2026-12-01', ibId: 3, ibNo: `C00000${n}`, ibName: `IB${n}`, status: 'CREDITED', items: 1, deals: 1, lots: '1',
      amount: '6.00', lateDeals: 0, repaid: '0.00', fundTxNo: null, settledAtUtc: '2026-12-01T00:20:00' }),
    stats: { settlements: 1, amount: '6.00', frozen: 0 },
  },
  {
    name: 'L7 提佣单', tab: 'withdrawals', base: '/api/admin/commission/withdrawals?size=20', key: 'commission.withdrawals', empty: '没有提佣单',
    item: (n: number) => ({ id: n, txNo: `CWD-${n}`, ibNo: `C00000${n}`, ibName: `IB${n}`, status: 'PENDING', amount: '6.00', createdAt: '2026-12-01T08:00:00', updatedAt: '2026-12-01T08:00:00' }),
    stats: {},
  },
])('B6-9d $name 时间段', ({ tab, base, empty, item, stats }) => {
  const ME2 = { ...ME, perms: ['FY-05', 'SP-07'] };
  const U30 = `${base}&span=30d`;
  const U7 = `${base}&span=7d`;
  const R30 = { from: '2026-11-10', to: '2026-12-09' };
  const R7 = { from: '2026-12-03', to: '2026-12-09' };
  const pg = (items: object[], r: object) => json({ items, total: items.length, size: 20, next: null, stats: { ...stats, ...r } });
  const lists = (f: ReturnType<typeof loggedIn>) => f.mock.calls.map(([u]) => String(u)).filter((u) => u.startsWith(`${base}&`) || u === base);
  const pick = async (user: ReturnType<typeof setupUser>, title: string) => {
    await user.click(screen.getByRole('combobox', { name: '日期范围' }));
    await user.click(await screen.findByTitle(title, {}, LONG));
  };

  it('首次请求就带 span=30d、下拉显示"近 30 天"、写后端回的起止；选"近 7 天"发 span=7d', async () => {
    const user = setupUser();
    const f = loggedIn({ [U30]: () => pg([item(3)], R30), [U7]: () => pg([], R7) }, ME2);
    renderAt(`/commission?tab=${tab}`);
    expect(await screen.findByText('C000003 · IB3', {}, LONG)).toBeInTheDocument();
    expect(lists(f)[0]).toBe(U30);
    expect([S30, W30]).toContain(lists(f)[0]);
    expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('近 30 天');
    expect(screen.getByTestId('range-hint')).toHaveTextContent('2026-11-10 至 2026-12-09');
    expect(screen.queryByPlaceholderText('YYYY-MM-DD')).toBeNull();
    await pick(user, '近 7 天');
    await waitFor(() => expect(lists(f)).toContain(U7), LONG);
    await waitFor(() => expect(screen.getByTestId('range-hint')).toHaveTextContent('2026-12-03 至 2026-12-09'), LONG);
  });

  it('空状态：默认时间段下没有 → 说明只显示所选时间段；近 7 天 + 客户号没有 → 清除筛选（时间段、客户号一起）回到 span=30d', async () => {
    const user = setupUser();
    const f = loggedIn({ [U30]: () => pg([], R30), [U7]: () => pg([], R7), [`${U7}&ibNo=C1`]: () => pg([], R7) }, ME2);
    renderAt(`/commission?tab=${tab}`);
    expect(await screen.findByTestId('empty-span', {}, LONG)).toHaveTextContent('只显示所选时间段');
    expect(screen.getByTestId('empty-never')).toHaveTextContent(empty);
    await pick(user, '近 7 天');
    await user.type(screen.getByLabelText('IB 客户号'), 'C1');
    await user.click(screen.getByRole('button', { name: '查询' }));
    await waitFor(() => expect(lists(f)).toContain(`${U7}&ibNo=C1`), LONG);
    await user.click(await screen.findByTestId('clear-filters', {}, LONG));
    await waitFor(() => expect(lists(f).slice(-1)[0]).toBe(U30), LONG);
    expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('近 30 天');
    expect(screen.getByLabelText('IB 客户号')).toHaveValue('');
  });

  it('"重置"按钮也把时间段一起复位到近 30 天', async () => {
    const user = setupUser();
    const f = loggedIn({ [U30]: () => pg([item(3)], R30), [U7]: () => pg([item(2)], R7) }, ME2);
    renderAt(`/commission?tab=${tab}`);
    expect(await screen.findByText('C000003 · IB3', {}, LONG)).toBeInTheDocument();
    await pick(user, '近 7 天');
    expect(await screen.findByText('C000002 · IB2', {}, LONG)).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: '重置' }));
    await waitFor(() => expect(lists(f).slice(-1)[0]).toBe(U30), LONG);
    expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('近 30 天');
  });

  it('选"自定义"没填日期仍发 span=30d；自定义超 12 个月前端拦（不发请求、写提示、不留旧行）；时间段记 sessionStorage；出错不留旧行和范围提示', async () => {
    const user = setupUser();
    let fail = false;
    const f = loggedIn({ [U30]: () => (fail ? apiError(500, 'BOOM') : pg([item(3)], R30)), [U7]: () => pg([item(2)], R7) }, ME2);
    const { unmount } = renderAt(`/commission?tab=${tab}`);
    expect(await screen.findByText('C000003 · IB3', {}, LONG)).toBeInTheDocument();
    await pick(user, '自定义');
    const start = await screen.findByPlaceholderText('开始日期', {}, LONG);
    for (const u of lists(f)) expect(u, '每个列表请求都带时间参数').toMatch(/[?&](span|from|to)=/);
    const before = lists(f).length;
    await user.click(start);
    await user.type(start, '2025-01-01');
    const end = screen.getByPlaceholderText('结束日期');
    await user.click(end);
    await user.type(end, '2026-12-09{enter}');
    expect(await screen.findByTestId('range-err', {}, LONG)).toHaveTextContent('最长 12 个月');
    expect(lists(f).length).toBe(before);
    expect(screen.queryByText('C000003 · IB3')).toBeNull();
    expect(screen.queryByTestId('range-hint')).toBeNull();
    await pick(user, '近 7 天');
    expect(await screen.findByText('C000002 · IB2', {}, LONG)).toBeInTheDocument();
    unmount();
    renderAt(`/commission?tab=${tab}`);
    expect(await screen.findByText('C000002 · IB2', {}, LONG)).toBeInTheDocument();
    expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('近 7 天');
    fail = true;
    await pick(user, '近 30 天');
    await waitFor(() => expect(screen.queryByText('C000002 · IB2')).toBeNull(), LONG);
    expect(screen.queryByTestId('range-hint')).toBeNull();
    expect(document.querySelector('.ant-alert-error')).not.toBeNull();
  });
});

describe('crm-proto-gap-2 H10 佣金与日结', () => {
  it('统计卡：成交笔数、手数合计、佣金合计、未配返佣都照后端给的当前筛选合计（不是本页行数）；"未配返佣"标签发 unconfigured=true，只列未配返佣，标题换成"未配返佣的成交"', async () => {
    const user = setupUser();
    const items = [row(3, 3, '6.00'), row(2, 2, '3.00')];
    const nr = [row(1, 1, '0.00', { reason: 'UNCONFIGURED', deal: 5002 })];
    const f = loggedIn({
      '/api/admin/commission/items?size=20&span=30d': () => json({ items, total: 40, size: 20, next: 'x', stats: { items: 40, deals: 25, amount: '312.00', lots: '37.50', unconfigured: 4 } }),
      '/api/admin/commission/items?size=20&span=30d&unconfigured=true': () => json({ items: nr, total: 4, size: 20, next: null, stats: { items: 4, deals: 4, amount: '0.00', lots: '6.25', unconfigured: 4 } }),
    }, ME);
    renderAt('/commission');
    const stats = await screen.findByTestId('comm-stats', {}, LONG);
    await waitFor(() => expect(stats).toHaveTextContent('成交笔数：25'), LONG);
    expect(screen.getByTestId('comm-stat-lots')).toHaveTextContent('手数合计：37.50');
    expect(stats).toHaveTextContent('佣金合计 USDT：312.00');
    expect(screen.getByTestId('comm-stat-norule')).toHaveTextContent('未配返佣：4');
    await user.click(screen.getByText('未配返佣', { selector: '.ant-segmented-item-label' }));
    expect(await screen.findByRole('heading', { name: '未配返佣的成交' }, LONG)).toBeInTheDocument();
    await waitFor(() => expect(screen.getByTestId('comm-stat-lots')).toHaveTextContent('手数合计：6.25'), LONG);
    expect(screen.getByTestId('comm-stats')).toHaveTextContent('成交笔数：4');
    expect(f.mock.calls.map(([u]) => String(u))).toContain('/api/admin/commission/items?size=20&span=30d&unconfigured=true');
  });

  it('打开 /commission?tab=norule 直接是未配返佣标签；后端没回 lots / unconfigured（旧版本）显示 0', async () => {
    loggedIn({
      '/api/admin/commission/items?size=20&span=30d&unconfigured=true': () => json({ items: [], total: 0, size: 20, next: null, stats: { items: 0, deals: 0, amount: '0.00' } }),
    }, ME);
    renderAt('/commission?tab=norule');
    expect(await screen.findByRole('heading', { name: '未配返佣的成交' }, LONG)).toBeInTheDocument();
    await waitFor(() => expect(screen.getByTestId('comm-stat-lots')).toHaveTextContent('手数合计：0.00'), LONG);
    expect(screen.getByTestId('comm-stat-norule')).toHaveTextContent('未配返佣：0');
    expect(await screen.findByText('没有未配返佣的成交', {}, LONG)).toBeInTheDocument();
  });
});

// #270 CI commission.spec 第 1 次：一进页面的第一页（不带筛选）比按成交号查的回来得晚，把筛选结果盖掉了
test('一进页面的请求比按成交号查的回来得晚：只认最后一次请求，筛选结果不被盖掉', async () => {
  const user = setupUser();
  let release: () => void = () => {};
  const gate = new Promise<void>((r) => { release = r; });
  const I30 = '/api/admin/commission/items?size=20&span=30d';
  const pg = (items: object[]) => json({ items, total: items.length, size: 20, next: null, stats: { items: items.length, deals: items.length, amount: '0.00' } });
  loggedIn({
    [I30]: () => gate.then(() => pg([1, 2, 3, 4, 5, 6, 7, 8].map((i) => row(i, 1, '1.00', { deal: 7000 + i })))),
    [`${I30}&deal=5001`]: () => pg([row(1, 1, '1.00'), row(2, 2, '3.00'), row(3, 3, '6.00')]),
  }, { ...ME, perms: ['FY-05'] });
  renderAt('/commission');
  const box = await screen.findByLabelText('MT5 成交号', {}, LONG);
  await user.type(box, '5001');
  await user.click(screen.getByRole('button', { name: /^查\s?询$/ }));
  expect(await screen.findByText('C000003 · IB3', {}, LONG)).toBeInTheDocument();
  release();
  await new Promise((r) => setTimeout(r, 50));
  const rows = screen.getAllByRole('row').filter((r) => r.closest('tbody'));
  expect(rows).toHaveLength(3);
  expect(screen.queryByText('C000008 · IB8')).toBeNull();
});

// #268 CI e2e：未配返佣标签 1440 宽"层""手数"被挤窄——时间只到秒、这个标签里不重复打"未配返佣"
test('成交时刻只到秒（后端带毫秒）；"未配返佣"标签页状态列不重复打"未配返佣"，"佣金明细"标签页照打', async () => {
  const U = '/api/admin/commission/items?size=20&span=30d';
  const items = [row(3, 1, '0.00', { reason: 'UNCONFIGURED', timeUtc: '2027-01-05T09:56:07.486' })];
  const pg = () => json({ items, total: 1, size: 20, next: null, stats: { items: 1, deals: 1, amount: '0.00' } });
  loggedIn({ [`${U}&unconfigured=true`]: pg, [U]: pg }, ME);
  const first = renderAt('/commission?tab=norule');
  expect(await screen.findByText('C000003 · IB3', {}, LONG)).toBeInTheDocument();
  let table = screen.getByRole('table');
  expect(within(table).getByText('2027-01-05 09:56:07')).toBeInTheDocument();
  expect(within(table).queryByText(/\.486/)).toBeNull();
  expect(within(table).getByText('待结算')).toBeInTheDocument();
  expect(within(table).queryByText('未配返佣')).toBeNull();
  first.unmount();
  renderAt('/commission');
  expect(await screen.findByText('C000003 · IB3', {}, LONG)).toBeInTheDocument();
  table = screen.getByRole('table');
  expect(within(table).getByText('未配返佣')).toBeInTheDocument();
});

test('第 7 批 B7-2 ④（crm-batch-b#5）提佣单"审批通过·等恢复确认"（APPROVED_WAITING）：列表写中文、状态筛选里有这一项并按它发请求', async () => {
  const user = setupUser();
  const base = '/api/admin/commission/withdrawals?size=20&span=30d';
  const pg = (items: object[]) => json({ items, total: items.length, size: 20, next: null, stats: { from: '2026-11-10', to: '2026-12-09' } });
  const item = { id: 5, txNo: 'CWD-5', ibNo: 'C000005', ibName: 'IB5', status: 'APPROVED_WAITING', amount: '6.00', createdAt: '2026-12-01T08:00:00', updatedAt: '2026-12-01T08:00:00' };
  const f = loggedIn({ [base]: () => pg([item]), [`${base}&status=APPROVED_WAITING`]: () => pg([item]) }, { ...ME, perms: ['FY-05', 'SP-07'] });
  renderAt('/commission?tab=withdrawals');
  expect(await screen.findByText('已通过·等执行（恢复数据确认后自动执行）', {}, LONG)).toBeInTheDocument();
  expect(screen.queryByText('APPROVED_WAITING')).toBeNull();
  await user.click(screen.getByRole('combobox', { name: '状态' }));
  const opts = await screen.findAllByTitle('已通过·等执行（恢复数据确认后自动执行）', {}, LONG);
  await user.click(opts[opts.length - 1]);
  await user.click(screen.getByRole('button', { name: /查\s*询/ }));
  await waitFor(() => expect(f.mock.calls.map(([u]) => String(u))).toContain(`${base}&status=APPROVED_WAITING`), LONG);
});
