import { render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import { apiError, bodyOf, json, loggedIn } from '../testsupport/api';
import { clearListState } from '../listState';
import { LONG, setupUser } from '../testsupport/user';
import { IbMoveReviewBlock, chainsBlocked } from './IbTreePage';

vi.setConfig({ testTimeout: 20_000 });

const OPS = { staffId: 9, name: '运营 O1', superAdmin: false, testAdmin: false, perms: ['IB-01', 'IB-02'] };
const VIEW = { staffId: 10, name: '财务', superAdmin: false, testAdmin: false, perms: ['IB-01'] };

const A = { ibNo: 'C-1', name: 'A', level: 1 };
const B = { ibNo: 'C-2', name: 'B', level: 2 };
const C = { ibNo: 'C-3', name: 'C', level: 3 };
const E = { ibNo: 'C-5', name: 'E', level: 1 };
const row = (values: (string | null)[], cap = '12.00') => ({
  key: 'real\\std|Forex|', group: 'real\\std', symbolGroup: 'Forex', symbol: '', label: 'real\\std × Forex', cap, values, sum: null, over: false,
});
const ROW_B = { ibNo: 'C-2', name: 'B', level: 2, status: 'ACTIVE', promoCode: 'B1', parentNo: 'C-1', parentName: 'A', plan: '标准 A', customers: 3, subIbs: 1, sales: '销售张三' };
const DETAIL_B = { ...ROW_B, breadcrumb: [{ ibNo: 'C-1', name: 'A' }, { ibNo: 'C-2', name: 'B' }], pending: [] };
const PREVIEW = {
  ib: B, oldParent: A, newParent: E, withSubtree: true, plan: { id: 7, name: '标准 B' }, crossTree: true,
  affected: [{ ...B, from: 2, to: 2, parentChanged: true }, { ...C, from: 3, to: 3, parentChanged: false }],
  chains: [
    { bottom: B, members: [E, B], rows: [row(['5.00', '9.00'])] },
    { bottom: C, members: [E, B, C], rows: [row(['5.00', '3.00', '6.00'])] },
  ],
  pending: [],
};

function renderAt(path: string) {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <Providers>
        <App />
      </Providers>
    </MemoryRouter>,
  );
}

describe('B5-7 IB 列表、换上级', () => {
  it('IB 列表（IB-01）：每行 IB、层级、上级、方案、直属客户数、下级 IB 数、销售；点 IB 进详情（用客户号，不带内部 id）', async () => {
    loggedIn({
      '/api/admin/ib/list?size=20': () => json({ items: [ROW_B], total: 1, size: 20, next: null, stats: { plans: [{ id: 5, name: '标准 A' }] } }),
      '/api/admin/approvals/badge': () => json({ count: 0 }),
    }, VIEW);
    renderAt('/ibtree');
    expect(await screen.findByRole('link', { name: 'B C-2' }, LONG)).toHaveAttribute('href', '/ibtree/C-2');
    expect(screen.getByText('A C-1')).toBeInTheDocument();
    expect(screen.getByText('共 1 个')).toBeInTheDocument();
  });

  it('IB 详情：面包屑顶级 → 本人（上一段能点回去）、下级 IB 标签点一行继续下钻；只有 IB-01 的看不到"换上级"', async () => {
    loggedIn({
      '/api/admin/ib/C-2': () => json(DETAIL_B),
      '/api/admin/ib/C-2/sub-ibs?size=20': () => json({ items: [{ ...ROW_B, ibNo: 'C-3', name: 'C', level: 3, parentNo: 'C-2', parentName: 'B' }], total: 1, size: 20, next: null, stats: {} }),
      '/api/admin/ib/C-2/customers?size=20': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
      '/api/admin/approvals/badge': () => json({ count: 0 }),
    }, VIEW);
    renderAt('/ibtree/C-2');
    const crumbs = await screen.findByTestId('ib-breadcrumb', {}, LONG);
    await waitFor(() => expect(crumbs).toHaveTextContent('A C-1'), LONG);
    expect(screen.getByRole('link', { name: 'A C-1' })).toHaveAttribute('href', '/ibtree/C-1');
    expect(await screen.findByRole('link', { name: 'C C-3' }, LONG)).toHaveAttribute('href', '/ibtree/C-3');
    expect(screen.queryByRole('button', { name: '换上级' })).not.toBeInTheDocument();
  });

  it('换上级主路径（AC-10-51）：选新上级 E、连同下线 → 弹窗写影响 2 个 IB、跨树换方案 → 每条链一张表，超上限标红不能提交 → 改好写原因提交', async () => {
    const user = setupUser();
    const api = loggedIn({
      '/api/admin/ib/C-2': () => json(DETAIL_B),
      '/api/admin/ib/C-2/sub-ibs?size=20': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
      '/api/admin/ib/C-2/customers?size=20': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
      '/api/admin/ib/move/preview?ib=C-2&parent=C-5&withSubtree=true': () => json(PREVIEW),
      '/api/admin/ib/move': () => json({ no: 'SP-9', status: 'PENDING' }),
      '/api/admin/approvals/badge': () => json({ count: 0 }),
    }, OPS);
    renderAt('/ibtree/C-2');
    await user.click(await screen.findByRole('button', { name: '换上级' }, LONG));
    await user.type(screen.getByRole('textbox', { name: '新上级' }), 'C-5');
    await user.click(screen.getByRole('button', { name: '下一步' }));
    expect(await screen.findByTestId('move-impact', {}, LONG)).toHaveTextContent('影响 2 个 IB');
    expect(screen.getByTestId('move-impact')).toHaveTextContent('标准 B');
    await user.type(screen.getByRole('textbox', { name: '原因' }), '团队调整');
    // 预填 E 5 + B 9 = 14 > 12：标红、提交灰
    expect(screen.getByRole('button', { name: '提交审核' })).toBeDisabled();
    const cellB = screen.getAllByRole('textbox', { name: 'real\\std × Forex E' })[0];
    await user.clear(cellB);
    await user.type(cellB, '2.00');
    const cellC = screen.getAllByRole('textbox', { name: 'real\\std × Forex E' })[1];
    await user.clear(cellC);
    await user.type(cellC, '2.00');
    expect(screen.getByRole('button', { name: '提交审核' })).toBeEnabled();
    await user.click(screen.getByRole('button', { name: '提交审核' }));
    await waitFor(() => expect(bodyOf(api, '/api/admin/ib/move')).toHaveLength(1), LONG);
    const body = bodyOf(api, '/api/admin/ib/move')[0];
    expect(body).toMatchObject({ ib: 'C-2', parent: 'C-5', withSubtree: true, reason: '团队调整' });
    expect(body.chains).toEqual([
      { bottom: 'C-2', rows: [{ group: 'real\\std', symbolGroup: 'Forex', symbol: '', values: ['2.00', '9.00'] }] },
      { bottom: 'C-3', rows: [{ group: 'real\\std', symbolGroup: 'Forex', symbol: '', values: ['2.00', '3.00', '6.00'] }] },
    ]);
    expect(typeof body.requestId).toBe('string');
    expect(await screen.findByText('已提交换上级单 SP-9，等 O2 在审批中心批准', {}, LONG)).toBeInTheDocument();
  });

  it('换上级单列表：单号点进审批单；审批页的换上级块写原上级、新上级和每条链的额度（只读）', async () => {
    const order = { no: 'SP-9', status: 'PENDING', ibNo: 'C-2', ibName: 'B', oldParentNo: 'C-1', newParentNo: 'C-5', withSubtree: true, initiator: '运营 O1',
      approvalId: 88, effectiveServer: null, createdAt: '2026-12-21 10:00:00' };
    loggedIn({
      '/api/admin/ib/move-orders?size=20': () => json({ items: [order], total: 1, size: 20, next: null, stats: {} }),
      '/api/admin/approvals/badge': () => json({ count: 0 }),
    }, VIEW);
    const r = renderAt('/ibtree?tab=orders');
    expect(await screen.findByRole('link', { name: 'SP-9' }, LONG)).toHaveAttribute('href', '/approvals/88');
    r.unmount();

    loggedIn({
      '/api/admin/ib/move-orders/SP-9': () => json({ ...PREVIEW, no: 'SP-9', status: 'PENDING', reason: '团队调整', rejectReason: null, initiator: '运营 O1',
        createdAt: '2026-12-21 10:00:00', effectiveServer: null, approvalId: 88, approvalStatus: 'PENDING' }),
    }, VIEW);
    render(<MemoryRouter><Providers><IbMoveReviewBlock no="SP-9" /></Providers></MemoryRouter>);
    const block = await screen.findByTestId('ib-move-review', {}, LONG);
    expect(block).toHaveTextContent('A（C-1）');
    expect(block).toHaveTextContent('E（C-5）');
    expect(screen.getByTestId('chain-C-3')).toHaveTextContent('E → B → C');
    expect(screen.queryAllByRole('textbox')).toHaveLength(0);
  });

  it('提交前判断：任何一条链有格子超上限 / 只填一部分 → 不能提交', () => {
    const chains = PREVIEW.chains;
    expect(chainsBlocked(chains, { 'C-2': { 'real\\std|Forex|': ['2', '9'] }, 'C-3': { 'real\\std|Forex|': ['2', '3', '6'] } })).toBe(false);
    expect(chainsBlocked(chains, { 'C-2': { 'real\\std|Forex|': ['5', '9'] }, 'C-3': { 'real\\std|Forex|': ['2', '3', '6'] } })).toBe(true);
    expect(chainsBlocked(chains, { 'C-2': { 'real\\std|Forex|': ['2', '9'] }, 'C-3': { 'real\\std|Forex|': ['2', '', '6'] } })).toBe(true);
  });
});

// 第 6 批 B6-9g（AC-35-06 L19）：IB 列表按成为 IB 的时间；目录类，默认"全部"不带时间参数（LB-2 例外，同 L11 员工）
describe('B6-9g L19 IB 列表时间段', () => {
  beforeEach(() => clearListState());
  const ALL = '/api/admin/ib/list?size=20';
  const D30 = '/api/admin/ib/list?size=20&span=30d';
  const page = (items: object[], stats: object = { plans: [] }) => json({ items, total: items.length, size: 20, next: null, stats });
  const lists = (f: ReturnType<typeof loggedIn>) => f.mock.calls.map(([u]) => String(u)).filter((u) => u.startsWith('/api/admin/ib/list'));
  const pick = async (user: ReturnType<typeof setupUser>, title: string) => {
    await user.click(screen.getByRole('combobox', { name: '日期范围' }));
    await user.click(await screen.findByTitle(title, {}, LONG));
  };

  it('默认"全部（不限时间）"、不带时间参数；选近 30 天带 span=30d、写起止；没有 → 筛选后为空 + 清除筛选回到不带时间参数', async () => {
    const user = setupUser();
    const f = loggedIn({
      [ALL]: () => page([ROW_B]),
      [D30]: () => page([], { plans: [], from: '2026-11-10', to: '2026-12-09' }),
      '/api/admin/approvals/badge': () => json({ count: 0 }),
    }, VIEW);
    renderAt('/ibtree');
    expect(await screen.findByRole('link', { name: 'B C-2' }, LONG)).toBeInTheDocument();
    expect(lists(f)[0]).toBe(ALL);
    expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('全部（不限时间）');
    expect(screen.queryByTestId('range-hint')).toBeNull();
    await pick(user, '近 30 天');
    expect(await screen.findByTestId('range-hint', {}, LONG)).toHaveTextContent('2026-11-10 至 2026-12-09');
    expect(lists(f)).toContain(D30);
    expect(screen.queryByRole('link', { name: 'B C-2' })).toBeNull();
    await user.click(screen.getByRole('button', { name: '清除筛选' }));
    await waitFor(() => expect(lists(f).slice(-1)[0]).toBe(ALL), LONG);
    expect(await screen.findByRole('link', { name: 'B C-2' }, LONG)).toBeInTheDocument();
  });

  it('自定义没填日期仍是全部（不带时间参数）；超 12 个月不发请求、写提示、不留旧行；换近 7 天出错不留旧行', async () => {
    const user = setupUser();
    const f = loggedIn({
      [ALL]: () => page([ROW_B]),
      '/api/admin/ib/list?size=20&span=7d': () => apiError(500, 'BOOM'),
      '/api/admin/approvals/badge': () => json({ count: 0 }),
    }, VIEW);
    renderAt('/ibtree');
    expect(await screen.findByRole('link', { name: 'B C-2' }, LONG)).toBeInTheDocument();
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
    expect(screen.queryByRole('link', { name: 'B C-2' })).toBeNull();
    await pick(user, '全部（不限时间）');
    expect(await screen.findByRole('link', { name: 'B C-2' }, LONG)).toBeInTheDocument();
    await pick(user, '近 7 天');
    await waitFor(() => expect(document.querySelector('.ant-alert-error')).not.toBeNull(), LONG);
    expect(screen.queryByRole('link', { name: 'B C-2' })).toBeNull();
  }, 90_000);
});
