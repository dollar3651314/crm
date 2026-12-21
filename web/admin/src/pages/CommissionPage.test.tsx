import { render, screen, waitFor, within } from '@testing-library/react';
import { LONG, setupUser } from '../testsupport/user';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import { apiError, bodyOf, json, loggedIn } from '../testsupport/api';
import { money } from './CommissionPage';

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
      '/api/admin/commission/items?size=20': () => json({ items, total: 3, size: 20, next: null, stats: { items: 3, deals: 1, amount: '1234.50' } }),
      '/api/admin/commission/items?size=20&login=880001': () => json({ items: items.slice(0, 1), total: 1, size: 20, next: null,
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
  }, 25_000);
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
      '/api/admin/commission/settlements?size=20': () => json({ items, total: 3, size: 20, next: null, stats: { settlements: 3, amount: '20.00', frozen: 1 } }),
      '/api/admin/commission/settlements?size=20&status=FROZEN': () => json({ items: items.slice(1, 2), total: 1, size: 20, next: null,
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
  }, 25_000);

  it('从佣金明细切到日结单', async () => {
    const user = setupUser();
    loggedIn({
      '/api/admin/commission/items?size=20': () => json({ items: [], total: 0, size: 20, next: null, stats: { items: 0, deals: 0, amount: '0.00' } }),
      '/api/admin/commission/settlements?size=20': () => json({ items: [], total: 0, size: 20, next: null, stats: { settlements: 0, amount: '0.00', frozen: 0 } }),
    }, ME);
    renderAt('/commission');
    expect(await screen.findByText('没有佣金明细', {}, LONG)).toBeInTheDocument();
    await user.click(screen.getByText('日结单'));
    expect(await screen.findByText('没有日结单', {}, LONG)).toBeInTheDocument();
  }, 25_000);
});

describe('B5-5 跳过·数据不完整', () => {
  const sk = (deal: number, over: object = {}) => ({
    deal, login: 880001, symbol: 'EURUSD', lots: '1.00', timeUtc: '2027-01-05T09:56:00', timeServer: '2027-01-05T11:56:00', serverOffset: 2,
    dstHour: false, serverDay: '2027-01-05', ...over,
  });
  const LIST = '/api/admin/commission/skipped-deals?size=20';
  const RECALC = '/api/admin/commission/deals/7001/recalc';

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
  }, 25_000);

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
  }, 25_000);

  it('只有 FY-05 没有 FY-07：能看，不能重新计算', async () => {
    loggedIn({ [LIST]: () => json({ items: [sk(7001)], total: 1, size: 20, next: null }) }, ME);
    renderAt('/commission?tab=skipped');
    expect(await screen.findByText('没有重新计算权限', {}, LONG)).toBeInTheDocument();
    expect(screen.queryByTestId('recalc-7001')).not.toBeInTheDocument();
  }, 25_000);

  it('T-12：明细里夏令时结束那一小时的成交带上服务器时间和 GMT', async () => {
    loggedIn({
      '/api/admin/commission/items?size=20': () => json({ items: [row(3, 1, '6.00', { dstServerTime: '2027-11-07T08:30:00', dstGmt: 2 })], total: 1, size: 20,
        next: null, stats: { items: 1, deals: 1, amount: '6.00' } }),
    }, ME);
    renderAt('/commission');
    expect(await screen.findByText('服务器 2027-11-07 08:30:00（GMT+2）', {}, LONG)).toBeInTheDocument();
  }, 25_000);
});
