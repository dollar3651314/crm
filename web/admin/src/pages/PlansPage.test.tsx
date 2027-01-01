import { render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import { apiError, bodyOf, gateFirst, json, loggedIn, settle } from '../testsupport/api';
import { LONG, setupUser } from '../testsupport/user';
import { RebateReviewBlock, rowState } from './PlansPage';
import { clearListState } from '../listState';

vi.setConfig({ testTimeout: 20_000 });

const ME = { staffId: 7, name: '运营 O1', superAdmin: false, testAdmin: false, perms: ['FY-01', 'FY-02', 'FY-03'] };

const cell = (cap: string, rates: Record<string, string> = {}) => ({
  key: 'real\\std|Forex|', group: 'real\\std', symbolGroup: 'Forex', symbol: '', label: 'real\\std × Forex', cap, rates, filled: Object.keys(rates).length > 0, sum: null,
});
const A = { id: 11, name: 'A' };
const B = { id: 12, name: 'B' };
const C = { id: 13, name: 'C' };
const D = { id: 14, name: 'D' };
const chain = (members: { id: number; name: string }[], rates: string[], cap = '10.00') => ({
  bottomIbId: members[members.length - 1].id, versionNo: 1, effectiveFrom: '2026-12-09 10:00:00', members,
  cells: [cell(cap, Object.fromEntries(members.map((m, i) => [String(m.id), rates[i]])))], status: 'ACTIVE', pendingNo: null,
});

const plan = { id: 5, name: '标准 D', status: 'DRAFT', active: null, open: { id: 9, no: 1, status: 'DRAFT', approvalNo: null, effectiveFrom: null, cells: [cell('10.00')] }, chainCount: 0 };

function renderAt(path: string) {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <Providers>
        <App />
      </Providers>
    </MemoryRouter>,
  );
}

describe('B5-1 返佣方案', () => {
  it('合计 / 上限的判断：都空 = 没填、只填一部分 = 要么都填要么都不填、超上限标红（R-09-13、AC-09-10）', () => {
    expect(rowState({}, [1, 2], '10.00')).toBe('EMPTY');
    expect(rowState({ 1: '3', 2: '' }, [1, 2], '10.00')).toBe('PARTIAL');
    expect(rowState({ 1: '6', 2: '5' }, [1, 2], '10.00')).toBe('OVER');
    expect(rowState({ 1: '6', 2: '4' }, [1, 2], '10.00')).toBe('OK');
    expect(rowState({ 1: '0', 2: '0' }, [1, 2], '10.00')).toBe('OK');
  });

  it('方案列表：名字点进方案页', async () => {
    loggedIn({
      '/api/admin/rebate/plans?size=20': () => json({ items: [plan], total: 1, size: 20, next: null, stats: { plans: 1 } }),
    }, ME);
    renderAt('/plans');
    expect(await screen.findByRole('link', { name: '标准 D' }, LONG)).toHaveAttribute('href', '/plans/5');
    expect(screen.getByText('共 1 个方案')).toBeInTheDocument();
  });

  it('AC-09-07 没人用的方案：使用这个方案的 IB 链显示空状态"还没有 IB 用这个方案，点应用到 IB"', async () => {
    loggedIn({
      '/api/admin/rebate/plans/5': () => json(plan),
      '/api/admin/rebate/options': () => json({ groups: ['real\\std'], symbolGroups: ['Forex'], symbols: ['EURUSD'], tops: [A] }),
      '/api/admin/rebate/plans/5/chains?size=20': () => json({ items: [], total: 0, size: 20, next: null, stats: { chains: 0 } }),
    }, ME);
    renderAt('/plans/5/chains');
    expect(await screen.findByText('还没有 IB 用这个方案，点应用到 IB', {}, LONG)).toBeInTheDocument();
  });

  it('AC-09-56 主路径：草稿方案应用到顶级 A，编辑器 3 张表、上限预填 10.00；写原因提交，3 条链一起发给后端', async () => {
    const user = setupUser();
    const api = loggedIn({
      '/api/admin/rebate/plans/5/apply-preview?topIbId=11': () => json({
        plan: { id: 5, name: '标准 D', draft: true }, top: A, ibCount: 4, cells: [cell('10.00')],
        chains: [chain([A, B], ['3.00', '7.00']), chain([A, B, C], ['1.00', '3.00', '6.00']), chain([A, D], ['1.00', '7.00'])],
        blocked: null,
      }),
      '/api/admin/rebate/plans/5/apply': () => json({ approvalNo: 'APR-20261209-0001', versionId: 9 }),
      '/api/admin/rebate/plans/5': () => json(plan),
      '/api/admin/rebate/options': () => json({ groups: ['real\\std'], symbolGroups: ['Forex'], symbols: ['EURUSD'], tops: [A] }),
    }, ME);
    renderAt('/plans/5/apply/11');
    expect(await screen.findByText('把 标准 D 应用到 A 的 IB 链', {}, LONG)).toBeInTheDocument();
    expect(screen.getAllByTestId(/^apply-chain-/)).toHaveLength(3);
    expect(screen.getByText('草稿方案：和链路额度一起复核、一起生效')).toBeInTheDocument();
    const submit = screen.getByRole('button', { name: '提交复核' });
    expect(submit).toBeDisabled();
    await user.type(screen.getByLabelText('原因（必填，复核人能看到）'), '上线');
    expect(submit).toBeEnabled();
    await user.click(submit);
    await waitFor(() => expect(bodyOf(api, '/api/admin/rebate/plans/5/apply')).toHaveLength(1), LONG);
    const body = bodyOf(api, '/api/admin/rebate/plans/5/apply')[0];
    expect(body.topIbId).toBe(11);
    expect(body.reason).toBe('上线');
    expect(body.chains.map((c: { bottomIbId: number }) => c.bottomIbId)).toEqual([12, 13, 14]);
    expect(body.chains[1].rates).toEqual([
      { group: 'real\\std', symbolGroup: 'Forex', symbol: '', ib: 11, rate: '1.00' },
      { group: 'real\\std', symbolGroup: 'Forex', symbol: '', ib: 12, rate: '3.00' },
      { group: 'real\\std', symbolGroup: 'Forex', symbol: '', ib: 13, rate: '6.00' },
    ]);
  });

  it('AC-09-08 / AC-09-10 新上限 8.00 下以 B、以 C 为链底两张表这一行标红，提交按钮灰', async () => {
    const user = setupUser();
    loggedIn({
      '/api/admin/rebate/plans/5/apply-preview?topIbId=11': () => json({
        plan: { id: 5, name: '标准 B', draft: false }, top: A, ibCount: 4, cells: [cell('8.00')],
        chains: [chain([A, B], ['3.00', '7.00'], '8.00'), chain([A, B, C], ['1.00', '3.00', '6.00'], '8.00'), chain([A, D], ['1.00', '7.00'], '8.00')],
        blocked: null,
      }),
    }, ME);
    renderAt('/plans/5/apply/11');
    await screen.findByText('把 标准 B 应用到 A 的 IB 链', {}, LONG);
    expect(screen.getByText('还有 2 条链超上限或只填了一部分')).toBeInTheDocument();
    expect(within(screen.getByTestId('apply-chain-13')).getByText('超上限')).toBeInTheDocument();
    expect(within(screen.getByTestId('apply-chain-14')).queryByText('超上限')).toBeNull();
    await user.type(screen.getByLabelText('原因（必填，复核人能看到）'), '换方案');
    expect(screen.getByRole('button', { name: '提交复核' })).toBeDisabled();
  });

  const OPTS = { groups: ['real\\std'], symbolGroups: ['Forex'], symbols: ['EURUSD'], tops: [A] };
  const activePlan = {
    id: 5, name: '标准 A', status: 'ACTIVE', open: null, chainCount: 3,
    active: { id: 8, no: 1, status: 'ACTIVE', approvalNo: 'APR-20261209-0001', effectiveFrom: '2026-12-09 10:00:00', cells: [cell('10.00')] },
  };
  const page = (items: object[], over: object = {}) => ({ items, total: items.length, size: 20, next: null, stats: { chains: items.length, active: items.length, pending: 0, over: 0 }, ...over });

  it('AC-09-02 使用这个方案的 IB 链（3 条）：每条链的人、每人额度、合计 / 上限、状态"生效中"；按 IB 搜"D"只剩以 D 为链底那条', async () => {
    const user = setupUser();
    const all = [chain([A, B, C], ['1.00', '3.00', '6.00']), chain([A, B], ['1.00', '9.00']), chain([A, D], ['1.00', '7.00'])];
    const api = loggedIn({
      '/api/admin/rebate/plans/5': () => json(activePlan),
      '/api/admin/rebate/options': () => json(OPTS),
      '/api/admin/rebate/plans/5/chains?size=20': () => json(page(all)),
      '/api/admin/rebate/plans/5/chains?size=20&q=D': () => json(page([all[2]])),
    }, ME);
    renderAt('/plans/5/chains');
    const c = await screen.findByTestId('chain-13', {}, LONG);
    expect(screen.getAllByTestId(/^chain-\d+$/)).toHaveLength(3);
    expect(screen.getByText('链 3 条：生效中 3，待复核 0，超上限 0')).toBeInTheDocument();
    expect(within(c).getByText('A → B → C')).toBeInTheDocument();
    expect(within(c).getByText('生效中')).toBeInTheDocument();
    expect(within(c).getByText('6.00')).toBeInTheDocument();
    expect(within(c).getByText('10.00', { selector: 'b' })).toBeInTheDocument();
    expect(within(screen.getByTestId('chain-14')).getByText('8.00', { selector: 'b' })).toBeInTheDocument();
    await user.type(screen.getByLabelText('搜链上任何一个 IB 的姓名或 IB 号'), 'D{Enter}');
    await waitFor(() => expect(screen.getAllByTestId(/^chain-\d+$/)).toHaveLength(1), LONG);
    expect(screen.getByTestId('chain-14')).toBeInTheDocument();
    expect(api.mock.calls.some(([u]) => u === '/api/admin/rebate/plans/5/chains?size=20&q=D')).toBe(true);
  });

  it('AC-09-06 / AC-09-11 上限改成 8.00：同一页列出 2 条超额链（以 C、以 B 为链底，以 D 为链底不列），上限预填 8.00；只改了以 C 为链底那条 → 提交按钮灰、写"还有 1 条链超上限"；两条都改好才能提交，链一起发给后端', async () => {
    const user = setupUser();
    let submits = 0;
    const api = loggedIn({
      '/api/admin/rebate/plans/5': () => json(activePlan),
      '/api/admin/rebate/options': () => json(OPTS),
      '/api/admin/rebate/plans/5/chains?size=20': () => json(page([])),
      '/api/admin/rebate/plans/5/chains?size=50': () => json(page([chain([A, B, C], ['1.00', '3.00', '6.00']), chain([A, B], ['1.00', '9.00']), chain([A, D], ['1.00', '7.00'])], { size: 50 })),
      '/api/admin/rebate/plans/5/submit': () => (submits++ === 0
        ? apiError(400, 'OVER_CHAINS', '还有 2 条链超上限', { chains: [{ bottomIbId: 13, chain: 'A → B → C', cells: [] }, { bottomIbId: 12, chain: 'A → B', cells: [] }] })
        : json({ approvalNo: 'APR-20261209-0007', versionId: 10 })),
    }, ME);
    renderAt('/plans/5');
    await user.click(await screen.findByRole('button', { name: '改上限' }, LONG));
    const cap = screen.getByLabelText('上限');
    await user.clear(cap);
    await user.type(cap, '8');
    await user.type(screen.getByLabelText('原因（必填，复核人能看到）'), '调低');
    await user.click(screen.getByRole('button', { name: '提交复核' }));
    const box = await screen.findByTestId('over-chains', {}, LONG);
    expect(within(box).getByText('上限调低后超额的链（2 条）：一起改')).toBeInTheDocument();
    expect(within(box).getByTestId('over-chain-13')).toBeInTheDocument();
    expect(within(box).getByTestId('over-chain-12')).toBeInTheDocument();
    expect(within(box).queryByTestId('over-chain-14')).toBeNull();
    expect(within(screen.getByTestId('over-chain-13')).getAllByText(/\/ 8\.00/).length).toBeGreaterThan(0);
    expect(within(box).getByText('还有 2 条链超上限')).toBeInTheDocument();
    const submit = screen.getByRole('button', { name: '提交复核' });
    expect(submit).toBeDisabled();
    const cC = screen.getByLabelText('A→B→C real\\std × Forex C');
    await user.clear(cC);
    await user.type(cC, '4.00');
    expect(within(box).getByText('还有 1 条链超上限')).toBeInTheDocument();
    expect(submit).toBeDisabled();
    const bB = screen.getByLabelText('A→B real\\std × Forex B');
    await user.clear(bB);
    await user.type(bB, '7.00');
    expect(within(box).queryByText(/还有 \d 条链超上限/)).toBeNull();
    expect(submit).toBeEnabled();
    await user.click(submit);
    await waitFor(() => expect(bodyOf(api, '/api/admin/rebate/plans/5/submit')).toHaveLength(2), LONG);
    const body = bodyOf(api, '/api/admin/rebate/plans/5/submit')[1];
    expect(body.cells).toEqual([{ group: 'real\\std', symbolGroup: 'Forex', symbol: '', cap: '8.00' }]);
    expect(body.chains.map((x: { bottomIbId: number }) => x.bottomIbId)).toEqual([13, 12]);
    expect(body.chains[0].rates.map((r: { rate: string }) => r.rate)).toEqual(['1.00', '3.00', '4.00']);
    expect(body.chains[1].rates.map((r: { rate: string }) => r.rate)).toEqual(['1.00', '7.00']);
    expect(await screen.findByText('已提交复核，单号 APR-20261209-0007；复核通过那一刻生效', {}, LONG)).toBeInTheDocument();
  });

  it('AC-09-09 / AC-09-59 子树里有在审的单：应用页红条是统一的"有在审的单（单号），先等它处理完"（和提交被拒同一句），提交按钮灰；AC-09-60 选顶级 IB 的下拉只有顶级', async () => {
    const user = setupUser();
    loggedIn({
      '/api/admin/rebate/plans/5/apply-preview?topIbId=11': () => json({
        plan: { id: 5, name: '标准 B', draft: false }, top: A, ibCount: 4, cells: [cell('12.00')],
        chains: [chain([A, B, C], ['1.00', '3.00', '6.00'], '12.00')],
        blocked: '有在审的单（APR-20261209-0003），先等它处理完', blockedOrderNo: 'APR-20261209-0003',
      }),
      '/api/admin/rebate/plans/5': () => json({ ...activePlan, name: '标准 B' }),
      '/api/admin/rebate/options': () => json(OPTS),
      '/api/admin/rebate/plans/5/chains?size=20': () => json(page([])),
    }, ME);
    renderAt('/plans/5/apply/11');
    expect(await screen.findByText('有在审的单（APR-20261209-0003），先等它处理完', {}, LONG)).toBeInTheDocument();
    expect(screen.queryByText(/子树里有待复核/)).toBeNull();
    await user.type(screen.getByLabelText('原因（必填，复核人能看到）'), '换方案');
    expect(screen.getByRole('button', { name: '提交复核' })).toBeDisabled();
  });

  it('AC-09-60 选顶级 IB 的下拉只列顶级（options.tops），B 不在里面', async () => {
    const user = setupUser();
    loggedIn({
      '/api/admin/rebate/plans/5': () => json(activePlan),
      '/api/admin/rebate/options': () => json(OPTS),
      '/api/admin/rebate/plans/5/chains?size=20': () => json(page([])),
    }, ME);
    renderAt('/plans/5');
    await user.click(await screen.findByRole('combobox', { name: '选顶级 IB' }, LONG));
    expect(await screen.findByText('A（11）', {}, LONG)).toBeInTheDocument();
    expect(screen.queryByText('B（12）')).toBeNull();
  });

  it('AC-38-23 改链路额度：合计 11.00 的行标红、提交置灰；改回 10.00 后可提交', async () => {
    const user = setupUser();
    loggedIn({
      '/api/admin/rebate/plans/5/chains?size=50&q=13': () => json(page([chain([A, B, C], ['1.00', '3.00', '6.00'])], { size: 50 })),
    }, ME);
    renderAt('/plans/5/quota/13');
    const cC = await screen.findByLabelText('A→B→C real\\std × Forex C', {}, LONG);
    await user.type(screen.getByLabelText('原因（必填，复核人能看到）'), '调整');
    const submit = screen.getByRole('button', { name: '提交复核' });
    expect(submit).toBeEnabled();
    await user.clear(cC);
    await user.type(cC, '7.00');
    expect(screen.getByText('11.00', { selector: 'b' })).toHaveClass('text-danger');
    expect(cC.closest('tr')).toHaveClass('row-danger');
    expect(submit).toBeDisabled();
    await user.clear(cC);
    await user.type(cC, '6.00');
    expect(screen.getByText('10.00', { selector: 'b' })).not.toHaveClass('text-danger');
    expect(cC.closest('tr')).not.toHaveClass('row-danger');
    expect(submit).toBeEnabled();
  });

  it('AC-09-57 复核页（审批单详情里的返佣块）：每条链改前、改后、合计、上限——以 C 为链底 6.00 → 4.00、合计 8.00、上限 8.00', async () => {
    const before = chain([A, B, C], ['1.00', '3.00', '6.00']);
    const after = chain([A, B, C], ['1.00', '3.00', '4.00'], '8.00');
    loggedIn({
      '/api/admin/rebate/reviews/APR-20261209-0007': () => json({
        plan: { id: 5, name: '标准 A' },
        planBefore: activePlan.active,
        planAfter: { ...activePlan.active, id: 10, no: 2, status: 'PENDING', approvalNo: 'APR-20261209-0007', effectiveFrom: null, cells: [cell('8.00')] },
        chains: [{ before, after }],
      }),
    }, ME);
    render(
      <MemoryRouter>
        <Providers>
          <RebateReviewBlock no="APR-20261209-0007" />
        </Providers>
      </MemoryRouter>,
    );
    const block = await screen.findByTestId('rebate-review', {}, LONG);
    expect(within(block).getByText('返佣方案：标准 A')).toBeInTheDocument();
    const box = within(block).getByText('A → B → C').closest('.chain-box') as HTMLElement;
    const [was, now] = Array.from(box.querySelectorAll('.grid-2 > div')) as HTMLElement[];
    expect(within(was).getByText('改前')).toBeInTheDocument();
    expect(within(was).getByText('6.00')).toBeInTheDocument();
    expect(within(was).getByText('10.00', { selector: 'b' })).toBeInTheDocument();
    expect(within(now).getByText('改后')).toBeInTheDocument();
    expect(within(now).getByText('4.00')).toBeInTheDocument();
    expect(within(now).getByText('8.00', { selector: 'b' })).toBeInTheDocument();
    expect(within(now).getByText(/\/ 8\.00/)).toBeInTheDocument();
  });

  it('AC-08-53 方案里配过的产品 MT5 删了：方案设置里那一格标"失效"；改上限时产品下拉里没有它', async () => {
    const user = setupUser();
    const gbp = { key: 'real\\std||GBPUSD', group: 'real\\std', symbolGroup: '', symbol: 'GBPUSD', label: 'real\\std × GBPUSD', cap: '8.00', invalid: true };
    loggedIn({
      '/api/admin/rebate/plans/5': () => json({ ...activePlan, active: { ...activePlan.active, cells: [cell('10.00'), gbp] } }),
      '/api/admin/rebate/options': () => json(OPTS),
      '/api/admin/rebate/plans/5/chains?size=20': () => json(page([])),
    }, ME);
    renderAt('/plans/5');
    const row = (await screen.findByText('GBPUSD', {}, LONG)).closest('tr') as HTMLElement;
    expect(within(row).getByText('失效')).toBeInTheDocument();
    expect(within(screen.getByText('Forex').closest('tr') as HTMLElement).queryByText('失效')).toBeNull();
    await user.click(screen.getByRole('button', { name: '改上限' }));
    await user.click(screen.getAllByRole('combobox', { name: '产品组 / 产品' })[1]);
    expect((await screen.findAllByRole('option', { name: 'EURUSD' }, LONG)).length).toBeGreaterThan(0);
    expect(screen.queryAllByRole('option', { name: 'GBPUSD' })).toHaveLength(0);
  });

  it('返佣读权限：只有复核权限 FY-04 的员工也能打开方案页（Amos 2026-12-20 定"FY-01～04 任一即可查看"），但没有改上限、应用到 IB 的按钮', async () => {
    loggedIn({
      '/api/admin/rebate/plans/5': () => json(activePlan),
      '/api/admin/rebate/options': () => json(OPTS),
      '/api/admin/rebate/plans/5/chains?size=20': () => json(page([])),
    }, { ...ME, perms: ['FY-04'] });
    renderAt('/plans/5');
    expect(await screen.findByRole('heading', { name: '标准 A', level: 1 }, LONG)).toBeInTheDocument();
    expect(screen.queryByText('你没有这个权限')).toBeNull();
    expect(screen.queryByRole('button', { name: '改上限' })).toBeNull();
    expect(screen.queryByRole('combobox', { name: '选顶级 IB' })).toBeNull();
  });
});

// 第 6 批 B6-9g（AC-35-06 L21）：使用这个方案的 IB 链按额度生效时间；目录类，默认"全部"不带时间参数（LB-2 例外，同 L11 员工）
describe('B6-9g L21 方案的 IB 链时间段', () => {
  beforeEach(() => clearListState());
  const plan = {
    id: 5, name: '标准 A', status: 'ACTIVE', open: null, chainCount: 1,
    active: { id: 8, no: 1, status: 'ACTIVE', approvalNo: 'APR-20261209-0001', effectiveFrom: '2026-12-09 10:00:00', cells: [] },
  };
  const ALL = '/api/admin/rebate/plans/5/chains?size=20';
  const D30 = '/api/admin/rebate/plans/5/chains?size=20&span=30d';
  const page = (items: object[], extra: object = {}) => json({ items, total: items.length, size: 20, next: null, stats: { chains: items.length, active: items.length, pending: 0, over: 0, ...extra } });
  const lists = (f: ReturnType<typeof loggedIn>) => f.mock.calls.map(([u]) => String(u)).filter((u) => u.startsWith('/api/admin/rebate/plans/5/chains'));
  const pick = async (user: ReturnType<typeof setupUser>, title: string) => {
    await user.click(screen.getByRole('combobox', { name: '日期范围' }));
    await user.click(await screen.findByTitle(title, {}, LONG));
  };

  it('默认"全部（不限时间）"、不带时间参数；选近 30 天带 span=30d、写起止；没有 → 筛选后为空 + 清除筛选回到不带时间参数', async () => {
    const user = setupUser();
    const f = loggedIn({
      '/api/admin/rebate/plans/5': () => json(plan),
      '/api/admin/rebate/options': () => json({ groups: [], symbolGroups: [], symbols: [], tops: [] }),
      [ALL]: () => page([chain([A, B], ['1.00', '3.00'])]),
      [D30]: () => page([], { from: '2026-11-10', to: '2026-12-09' }),
    }, ME);
    renderAt('/plans/5/chains');
    expect(await screen.findByTestId('chain-12', {}, LONG)).toBeInTheDocument();
    expect(lists(f)[0]).toBe(ALL);
    expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('全部（不限时间）');
    expect(screen.queryByTestId('range-hint')).toBeNull();
    await pick(user, '近 30 天');
    expect(await screen.findByTestId('empty-filtered', {}, LONG)).toHaveTextContent('没有符合筛选条件的结果');
    expect(screen.getByTestId('range-hint')).toHaveTextContent('2026-11-10 至 2026-12-09');
    expect(lists(f)).toContain(D30);
    expect(screen.queryByTestId('chain-12')).toBeNull();
    await user.click(screen.getByTestId('clear-filters'));
    expect(await screen.findByTestId('chain-12', {}, LONG)).toBeInTheDocument();
    expect(lists(f).slice(-1)[0]).toBe(ALL);
  });

  it('自定义超 12 个月不发请求、写提示、不留旧链；换近 7 天出错不留旧链', async () => {
    const user = setupUser();
    const f = loggedIn({
      '/api/admin/rebate/plans/5': () => json(plan),
      '/api/admin/rebate/options': () => json({ groups: [], symbolGroups: [], symbols: [], tops: [] }),
      [ALL]: () => page([chain([A, B], ['1.00', '3.00'])]),
      '/api/admin/rebate/plans/5/chains?size=20&span=7d': () => apiError(500, 'BOOM'),
    }, ME);
    renderAt('/plans/5/chains');
    expect(await screen.findByTestId('chain-12', {}, LONG)).toBeInTheDocument();
    await pick(user, '自定义');
    const start = await screen.findByPlaceholderText('开始日期', {}, LONG);
    await waitFor(() => expect(lists(f).slice(-1)[0]).toBe(ALL), LONG);
    const before = lists(f).length;
    await user.click(start);
    await user.type(start, '2025-01-01');
    const end = screen.getByPlaceholderText('结束日期');
    await user.click(end);
    await user.type(end, '2026-12-09{enter}');
    expect(await screen.findByTestId('range-err', {}, LONG)).toHaveTextContent('最长 12 个月');
    expect(lists(f).length).toBe(before);
    expect(screen.queryByTestId('chain-12')).toBeNull();
    await pick(user, '全部（不限时间）');
    expect(await screen.findByTestId('chain-12', {}, LONG)).toBeInTheDocument();
    await pick(user, '近 7 天');
    await waitFor(() => expect(document.querySelector('.ant-alert-error')).not.toBeNull(), LONG);
    expect(screen.queryByTestId('chain-12')).toBeNull();
  }, 90_000);

  // crm-latest-request#1：进页面那次（全部）压住不回，选近 30 天（没有）先回来；等"筛选后为空"（只有新回应才会带来），再放行旧的——不把链盖回来
  it('后发先至：进页面那次后回来，不盖掉近 30 天的结果', async () => {
    const user = setupUser();
    const g = gateFirst(() => page([chain([A, B], ['1.00', '3.00'])]));
    loggedIn({
      '/api/admin/rebate/plans/5': () => json(plan),
      '/api/admin/rebate/options': () => json({ groups: [], symbolGroups: [], symbols: [], tops: [] }),
      [ALL]: g.handler,
      [D30]: () => page([], { from: '2026-11-10', to: '2026-12-09' }),
    }, ME);
    renderAt('/plans/5/chains');
    await waitFor(() => expect(g.calls()).toBe(1), LONG);
    await pick(user, '近 30 天');
    expect(await screen.findByTestId('empty-filtered', {}, LONG)).toBeInTheDocument();
    g.release();
    await settle();
    expect(screen.getByTestId('empty-filtered')).toBeInTheDocument();
    expect(screen.queryByTestId('chain-12')).toBeNull();
  });
});
