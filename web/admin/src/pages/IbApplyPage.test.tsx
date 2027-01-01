import { render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import { apiError, bodyOf, json, loggedIn, gateFirst, settle } from '../testsupport/api';
import { LONG, setupUser } from '../testsupport/user';
import { MeContext } from '../auth/me';
import { IbApplyButton, IbApplyReviewBlock, rowCheck } from './IbApplyPage';
import { clearListState } from '../listState';

// B6-9d：时间段记在 sessionStorage（LB-6），每条用例从默认近 30 天开始
beforeEach(() => clearListState());

vi.setConfig({ testTimeout: 20_000 });

const SALES = { staffId: 7, name: '销售张三', superAdmin: false, testAdmin: false, perms: ['KH-01', 'KH-14'] };
const OPS = { staffId: 9, name: '运营 O1', superAdmin: false, testAdmin: false, perms: ['SP-01', 'SP-08'] };

const A = { ibNo: 'C-1', name: 'A', level: 1 };
const B = { ibNo: 'C-2', name: 'B', level: 2 };
const C = { ibNo: 'C-3', name: 'C', level: 3 };
const row = (values: (string | null)[], cap = '10.00') => ({
  key: 'real\\std|Forex|', group: 'real\\std', symbolGroup: 'Forex', symbol: '', label: 'real\\std × Forex', cap, values, sum: null, over: false,
});
const PREVIEW = {
  customer: { no: 'C-9', name: 'Rina' }, verified: true, isIb: false, pending: null, defaultParent: C, parent: C, tooDeep: false, level: 4, plans: [],
  plan: { id: 5, name: '标准 A' }, members: [A, B, C], rows: [row(['1.00', '3.00', '6.00', '0.00'])],
  accounts: [{ login: 5100500, group: 'real\\std', follows: true, owner: 'C-3' }], parentChanged: false, uncoveredGroups: [],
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

function renderEl(el: React.ReactElement) {
  return render(
    <MemoryRouter>
      <Providers>{el}</Providers>
    </MemoryRouter>,
  );
}

describe('B5-6 IB 申请', () => {
  it('一行的判断：都空 = 没填；只填一部分 = 要么都填要么都不填；合计超上限标红（AC-07-17：1 + 3 + 4 + 3 = 11.00）', () => {
    expect(rowCheck(['', '', ''], '10.00')).toBe('EMPTY');
    expect(rowCheck(['1', '', '2'], '10.00')).toBe('PARTIAL');
    expect(rowCheck(['1.00', '3.00', '4.00', '3.00'], '10.00')).toBe('OVER');
    expect(rowCheck(['1.00', '3.00', '4.00', '2.00'], '10.00')).toBe('OK');
  });

  it('AC-07-08 没认证：按钮灰"先完成认证"；AC-07-09 已有在审：按钮"申请审核中"，发起人在待领取时能撤回（AC-07-02），已领取的不显示撤回（AC-07-11）', async () => {
    loggedIn({ '/api/admin/ib/apply/preview?customerId=3': () => json({ ...PREVIEW, verified: false }) }, SALES);
    const r1 = renderEl(<IbApplyButton customerId={3} me={SALES as never} />);
    expect(await screen.findByRole('button', { name: '先完成认证' }, LONG)).toBeDisabled();
    r1.unmount();

    const pending = { no: 'SP-1', status: 'PENDING', approvalId: 77, initiatorStaffId: 7 };
    const api = loggedIn({
      '/api/admin/ib/apply/preview?customerId=3': () => json({ ...PREVIEW, pending }),
      '/api/admin/approvals/77/withdraw': () => json({ ok: true }),
    }, SALES);
    const user = setupUser();
    const r2 = renderEl(<IbApplyButton customerId={3} me={SALES as never} />);
    expect(await screen.findByRole('button', { name: '申请审核中' }, LONG)).toBeDisabled();
    await user.click(screen.getByRole('button', { name: '撤回申请' }));
    await waitFor(() => expect(bodyOf(api, '/api/admin/approvals/77/withdraw')).toHaveLength(1), LONG);
    r2.unmount();

    loggedIn({ '/api/admin/ib/apply/preview?customerId=3': () => json({ ...PREVIEW, pending: { ...pending, status: 'CLAIMED' } }) }, SALES);
    renderEl(<IbApplyButton customerId={3} me={SALES as never} />);
    expect(await screen.findByRole('button', { name: '申请审核中' }, LONG)).toBeDisabled();
    expect(screen.queryByRole('button', { name: '撤回申请' })).not.toBeInTheDocument();
  });

  it('AC-07-01 主路径（页面）：向导三步 上级 C → 方案只读"标准 A" → 额度 A 1 / B 3 / C 4 / Rina 2 写原因提交；超上限时提交灰、标红', async () => {
    const user = setupUser();
    const api = loggedIn({
      '/api/admin/ib/apply/preview?customerId=3': () => json(PREVIEW),
      '/api/admin/ib/apply/preview?customerId=3&parent=C-3': () => json(PREVIEW),
      '/api/admin/ib/apply': () => json({ no: 'SP-1', status: 'PENDING' }),
      '/api/admin/customers/3': () => apiError(404, 'CUSTOMER_NOT_FOUND'),
    }, SALES);
    renderAt('/customers/3/ib-apply');
    expect(await screen.findByText('成为 IB 后在第 4 级', {}, LONG)).toBeInTheDocument();
    expect(screen.getByTestId('parent-input')).toHaveValue('C-3');
    await user.click(screen.getByTestId('next'));
    expect(await screen.findByTestId('plan-ro', {}, LONG)).toHaveTextContent('标准 A');
    await user.click(screen.getByTestId('next'));
    const cellsOf = (who: string) => screen.getByRole('textbox', { name: `real\\std × Forex ${who}` });
    await user.clear(cellsOf('C'));
    await user.type(cellsOf('C'), '4.00');
    await user.clear(cellsOf('Rina'));
    await user.type(cellsOf('Rina'), '3.00');
    expect(screen.getByTestId('rows-bad')).toBeInTheDocument();
    await user.type(screen.getByRole('textbox', { name: '原因' }), '做得好');
    expect(screen.getByTestId('submit')).toBeDisabled();
    await user.clear(cellsOf('Rina'));
    await user.type(cellsOf('Rina'), '2.00');
    expect(screen.queryByTestId('rows-bad')).not.toBeInTheDocument();
    await user.click(screen.getByTestId('submit'));
    await waitFor(() => expect(bodyOf(api, '/api/admin/ib/apply')).toHaveLength(1), LONG);
    const body = bodyOf(api, '/api/admin/ib/apply')[0];
    expect(body).toMatchObject({ customerId: 3, parent: 'C-3', reason: '做得好' });
    expect(body.rows[0].values).toEqual(['1.00', '3.00', '4.00', '2.00']);
    expect(typeof body.requestId).toBe('string');
  });

  it('AC-07-10 超过 5 级：选了第 5 级的上级 → 提示"超过 5 级"，不能下一步', async () => {
    const user = setupUser();
    loggedIn({
      '/api/admin/ib/apply/preview?customerId=3': () => json(PREVIEW),
      '/api/admin/ib/apply/preview?customerId=3&parent=C-55': () => json({ ...PREVIEW, parent: { ibNo: 'C-55', name: 'Eko', level: 5 }, tooDeep: true, level: 6 }),
    }, SALES);
    renderAt('/customers/3/ib-apply');
    const input = await screen.findByTestId('parent-input', {}, LONG);
    await user.clear(input);
    await user.type(input, 'C-55');
    await user.click(screen.getByTestId('parent-check'));
    expect(await screen.findByTestId('too-deep', {}, LONG)).toHaveTextContent('超过 5 级');
    expect(screen.getByTestId('next')).toBeDisabled();
  });

  // crm-latest-request#2（审查 #44 🟡2：向导的 load 没测）：先查 C-55（慢，回来是"超过 5 级"），再查 C-66（先回来，第 3 级）；C-55 的后回来不盖掉
  it('向导查上级后发先至：先查的上级后回来，不盖掉后查的', async () => {
    const user = setupUser();
    const g = gateFirst(() => json({ ...PREVIEW, parent: { ibNo: 'C-55', name: 'Eko', level: 5 }, tooDeep: true, level: 6 }));
    loggedIn({
      '/api/admin/ib/apply/preview?customerId=3': () => json(PREVIEW),
      '/api/admin/ib/apply/preview?customerId=3&parent=C-55': g.handler,
      '/api/admin/ib/apply/preview?customerId=3&parent=C-66': () => json({ ...PREVIEW, parent: { ibNo: 'C-66', name: 'Sari', level: 2 }, level: 3 }),
    }, SALES);
    renderAt('/customers/3/ib-apply');
    const input = await screen.findByTestId('parent-input', {}, LONG);
    await user.clear(input);
    await user.type(input, 'C-55');
    await user.click(screen.getByTestId('parent-check'));
    await waitFor(() => expect(g.calls()).toBe(1), LONG);
    await user.clear(input);
    await user.type(input, 'C-66');
    await user.click(screen.getByTestId('parent-check'));
    expect(await screen.findByText('成为 IB 后在第 3 级', {}, LONG)).toBeInTheDocument();
    g.release();
    await settle();
    expect(screen.getByText('成为 IB 后在第 3 级')).toBeInTheDocument();
    expect(screen.queryByTestId('too-deep')).toBeNull();
  });

  it('审核页：有拦着的（客户没认证、有在审的单）→ 列出原因、告诉审批页"通过"要灰；以前被驳回的显示原因（AC-07-12、AC-07-56、AC-07-60）', async () => {
    const detail = {
      ...PREVIEW, no: 'SP-1', customerId: 3, status: 'PENDING', approvalStatus: 'CLAIMED', approvalId: 77, claimedByName: '运营 O1', editable: true, rev: 1,
      source: 'ADMIN', inviter: null, reason: '做得好', rejectReason: null, ib: null, effectiveServer: null, verified: false,
      blockers: [{ code: 'NOT_VERIFIED' }, { code: 'REVIEW_CONFLICT', orderNo: 'SP-9' }],
      rejectedBefore: [{ no: 'SP-0', reason: '资料不全', at: '2026-12-09 10:00:00', by: '运营 O1' }],
    };
    loggedIn({ '/api/admin/ib/applications/SP-1': () => json(detail) }, OPS);
    const blocked = vi.fn();
    renderEl(<IbApplyReviewBlock no="SP-1" onBlocked={blocked} />);
    expect(await screen.findByTestId('blocker-NOT_VERIFIED', {}, LONG)).toHaveTextContent('客户还没认证');
    expect(screen.getByTestId('blocker-REVIEW_CONFLICT')).toHaveTextContent('有在审的单（SP-9），先等它处理完');
    expect(screen.getByTestId('rejected-before')).toHaveTextContent('以前被驳回：资料不全（运营 O1，2026-12-09 10:00:00）');
    await waitFor(() => expect(blocked).toHaveBeenLastCalledWith(true));
  });

  it('返回体按权限点分块：换了上级时黄条列单独挂靠的登录号只给有 KH-15 的人；销售主管（有 KH-14、没有 KH-15）只看到黄条、看不到登录号', async () => {
    const detail = {
      ...PREVIEW, no: 'SP-3', customerId: 3, status: 'PENDING', approvalStatus: 'PENDING', approvalId: 79, claimedByName: null, editable: false, rev: 1,
      source: 'ADMIN', inviter: null, reason: '做得好', rejectReason: null, ib: null, effectiveServer: null, blockers: [], rejectedBefore: [],
      parentChanged: true, accounts: [{ login: 5100777, group: 'real\\std', follows: false, owner: 'C-1' }],
    };
    // 预置角色"销售主管"的真实权限点（presetRoles / V3）；接口就算多给了 accounts 也不显示
    const SLM = { staffId: 11, name: '主管李四', superAdmin: false, testAdmin: false, perms: ['KH-01', 'KH-02', 'KH-10', 'KH-14', 'XS-01', 'XS-03'] };
    loggedIn({ '/api/admin/ib/applications/SP-3': () => json(detail) }, SLM);
    const r = renderEl(<MeContext.Provider value={SLM}><IbApplyReviewBlock no="SP-3" onBlocked={vi.fn()} /></MeContext.Provider>);
    expect(await screen.findByTestId('parent-changed', {}, LONG)).toBeInTheDocument();
    expect(document.body).not.toHaveTextContent('5100777');
    r.unmount();

    const ops = { ...OPS, perms: [...OPS.perms, 'KH-15'] };
    loggedIn({ '/api/admin/ib/applications/SP-3': () => json(detail) }, ops);
    renderEl(<MeContext.Provider value={ops}><IbApplyReviewBlock no="SP-3" onBlocked={vi.fn()} /></MeContext.Provider>);
    await waitFor(() => expect(screen.getByTestId('parent-changed')).toHaveTextContent('5100777'), LONG);
  });

  it('审核页：邀请来的单写来源"IB 邀请 · 邀请人"；注册时改填了推广码 → 写"注册时手填了 B1001"（AC-01-09）', async () => {
    const detail = {
      ...PREVIEW, no: 'SP-2', customerId: 8, status: 'PENDING', approvalStatus: 'CLAIMED', approvalId: 78, claimedByName: '运营 O1', editable: false, rev: 1,
      source: 'INVITE', inviter: { ibNo: 'C-3', name: 'C', level: 3 }, typedPromoCode: 'B1001', reason: 'IB 邀请注册', rejectReason: null, ib: null,
      effectiveServer: null, verified: true, blockers: [], rejectedBefore: [],
    };
    loggedIn({ '/api/admin/ib/applications/SP-2': () => json(detail) }, OPS);
    renderEl(<IbApplyReviewBlock no="SP-2" onBlocked={vi.fn()} />);
    const block = await screen.findByTestId('ib-apply-review', {}, LONG);
    expect(block).toHaveTextContent('IB 邀请');
    expect(block).toHaveTextContent('注册时手填了 B1001');
  });

  it('审核页：领取人改第 3 步并保存（带版本号 PUT），没有拦着的 → "通过"不灰', async () => {
    const user = setupUser();
    const detail = {
      ...PREVIEW, no: 'SP-1', customerId: 3, status: 'PENDING', approvalStatus: 'CLAIMED', approvalId: 77, claimedByName: '运营 O1', editable: true, rev: 4,
      source: 'ADMIN', inviter: null, reason: '做得好', rejectReason: null, ib: null, effectiveServer: null, blockers: [], rejectedBefore: [],
    };
    const api = loggedIn({ '/api/admin/ib/applications/SP-1': () => json(detail), '/api/admin/ib/applications/SP-1/draft': () => json({ ...detail, rev: 5 }) }, OPS);
    const blocked = vi.fn();
    renderEl(<IbApplyReviewBlock no="SP-1" onBlocked={blocked} />);
    await waitFor(() => expect(blocked).toHaveBeenLastCalledWith(false), LONG);
    await user.click(screen.getByTestId('ib-edit'));
    expect(blocked).toHaveBeenLastCalledWith(true);
    const rina = screen.getByRole('textbox', { name: 'real\\std × Forex Rina' });
    await user.clear(rina);
    await user.type(rina, '0.00');
    await user.click(screen.getByTestId('ib-save'));
    await waitFor(() => expect(api.mock.calls.filter(([u, i]) => u === '/api/admin/ib/applications/SP-1/draft' && (i as RequestInit).method === 'PUT')).toHaveLength(1), LONG);
    const put = api.mock.calls.find(([u]) => u === '/api/admin/ib/applications/SP-1/draft');
    expect(JSON.parse(String((put?.[1] as RequestInit).body))).toMatchObject({ parent: 'C-3', rev: 4 });
    await waitFor(() => expect(blocked).toHaveBeenLastCalledWith(false));
  });

  it('IB 申请列表（SP-08）：按状态、来源筛，邀请来的发起人写"系统"，单号点进审批单', async () => {
    // 宽屏：来源、发起人、上级、提交时间这几列手机上不显示（crm-regression-fix-b 🟡16，antd 表格 responsive: ['md']）；matchMedia 对 min-width 回 true
    vi.stubGlobal('matchMedia', vi.fn((q: string) => ({ matches: !q.includes('max-width'), media: q, addEventListener: () => {}, removeEventListener: () => {}, addListener: () => {}, removeListener: () => {}, onchange: null, dispatchEvent: () => false })));
    onTestFinished(() => { vi.unstubAllGlobals(); });
    const item = { no: 'SP-2', status: 'PENDING', approvalStatus: 'PENDING', approvalId: 78, claimedByName: null, source: 'INVITE', customerNo: 'C-8', customerName: 'Dewi',
      initiator: null, parentNo: 'C-3', parentName: 'C', inviterNo: 'C-3', createdAt: '2026-12-09 10:00:00' };
    loggedIn({
      '/api/admin/ib/applications?size=20&span=30d': () => json({ items: [item], total: 1, size: 20, next: null, stats: {} }),
      '/api/admin/approvals/badge': () => json({ count: 0 }),
    }, OPS);
    renderAt('/ibapps');
    expect(await screen.findByRole('link', { name: 'SP-2' }, LONG)).toHaveAttribute('href', '/approvals/78');
    expect(screen.getByText('系统')).toBeInTheDocument();
    expect(screen.getByText('IB 邀请')).toBeInTheDocument();
    expect(screen.getByText('共 1 张')).toBeInTheDocument();
  });
});

// 第 6 批 B6-9d LB-2（AC-35-06 L8）：按发起时间，默认近 30 天、前端显式发（后端不带时间参数不筛）
describe('B6-9d L8 IB 申请时间段', () => {
  const A30 = '/api/admin/ib/applications?size=20&span=30d';
  const A7 = '/api/admin/ib/applications?size=20&span=7d';
  const R30 = { from: '2026-11-10', to: '2026-12-09' };
  const R7 = { from: '2026-12-03', to: '2026-12-09' };
  const it8 = (no: string) => ({ no, status: 'PENDING', approvalStatus: 'PENDING', approvalId: 78, claimedByName: null, source: 'ADMIN', customerNo: 'C-8', customerName: 'Dewi',
    initiator: '运营 O1', parentNo: null, parentName: null, inviterNo: null, createdAt: '2026-12-09 10:00:00' });
  const pg = (items: object[], r: object) => json({ items, total: items.length, size: 20, next: null, stats: r });
  const lists = (f: ReturnType<typeof loggedIn>) => f.mock.calls.map(([u]) => String(u)).filter((u) => u.startsWith('/api/admin/ib/applications?'));
  const BADGE = { '/api/admin/approvals/badge': () => json({ count: 0 }) };
  const pick = async (user: ReturnType<typeof setupUser>, title: string) => {
    await user.click(screen.getByRole('combobox', { name: '日期范围' }));
    await user.click(await screen.findByTitle(title, {}, LONG));
  };

  it('首次请求就带 span=30d、下拉显示"近 30 天"、写后端回的起止；选"近 7 天"发 span=7d', async () => {
    const user = setupUser();
    const f = loggedIn({ ...BADGE, [A30]: () => pg([it8('SP-3')], R30), [A7]: () => pg([], R7) }, OPS);
    renderAt('/ibapps');
    expect(await screen.findByRole('link', { name: 'SP-3' }, LONG)).toBeInTheDocument();
    expect(lists(f)[0]).toBe(A30);
    expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('近 30 天');
    expect(screen.getByTestId('range-hint')).toHaveTextContent('2026-11-10 至 2026-12-09');
    await pick(user, '近 7 天');
    await waitFor(() => expect(lists(f)).toContain(A7), LONG);
    await waitFor(() => expect(screen.getByTestId('range-hint')).toHaveTextContent('2026-12-03 至 2026-12-09'), LONG);
  });

  it('空状态：默认时间段下没有 → 说明只显示所选时间段；近 7 天 + 状态没有 → 清除筛选（时间段、状态一起）回到 span=30d', async () => {
    const user = setupUser();
    const f = loggedIn({ ...BADGE, [A30]: () => pg([], R30), [A7]: () => pg([], R7), [`${A7}&status=REJECTED`]: () => pg([], R7) }, OPS);
    renderAt('/ibapps');
    expect(await screen.findByTestId('empty-span', {}, LONG)).toHaveTextContent('只显示所选时间段');
    expect(screen.getByTestId('empty-never')).toHaveTextContent('没有 IB 申请');
    await pick(user, '近 7 天');
    await user.click(screen.getByRole('combobox', { name: '状态' }));
    await user.click(await screen.findByTitle('已驳回', {}, LONG));
    await waitFor(() => expect(lists(f)).toContain(`${A7}&status=REJECTED`), LONG);
    await user.click(await screen.findByTestId('clear-filters', {}, LONG));
    await waitFor(() => expect(lists(f).slice(-1)[0]).toBe(A30), LONG);
    expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('近 30 天');
  });

  it('选"自定义"没填日期仍发 span=30d；自定义超 12 个月前端拦（不发请求、写提示、不留旧行）；时间段记 sessionStorage；出错不留旧行和范围提示', async () => {
    const user = setupUser();
    let fail = false;
    const f = loggedIn({ ...BADGE, [A30]: () => (fail ? apiError(500, 'BOOM') : pg([it8('SP-3')], R30)), [A7]: () => pg([it8('SP-2')], R7) }, OPS);
    const { unmount } = renderAt('/ibapps');
    expect(await screen.findByRole('link', { name: 'SP-3' }, LONG)).toBeInTheDocument();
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
    expect(screen.queryByRole('link', { name: 'SP-3' })).toBeNull();
    expect(screen.queryByTestId('range-hint')).toBeNull();
    await pick(user, '近 7 天');
    expect(await screen.findByRole('link', { name: 'SP-2' }, LONG)).toBeInTheDocument();
    unmount();
    renderAt('/ibapps');
    expect(await screen.findByRole('link', { name: 'SP-2' }, LONG)).toBeInTheDocument();
    expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('近 7 天');
    fail = true;
    await pick(user, '近 30 天');
    await waitFor(() => expect(screen.queryByRole('link', { name: 'SP-2' })).toBeNull(), LONG);
    expect(screen.queryByTestId('range-hint')).toBeNull();
    expect(document.querySelector('.ant-alert-error')).not.toBeNull();
  });
}, 25_000);

test('crm-proto-gap-2 H11 IB 申请列表：统计卡 申请 / 待审 / 已通过 / 已驳回 / 已撤回照后端按当前筛选算的全部（不是本页行数）；按状态筛后跟着变；后端没给统计（旧版本）不显示卡片', async () => {
  const item = { no: 'SP-2', status: 'PENDING', approvalStatus: 'PENDING', approvalId: 78, claimedByName: null, source: 'INVITE', customerNo: 'C-8', customerName: 'Dewi',
    initiator: null, parentNo: 'C-3', parentName: 'C', inviterNo: 'C-3', createdAt: '2026-12-09 10:00:00' };
  const L = '/api/admin/ib/applications?size=20&span=30d';
  loggedIn({
    [L]: () => json({ items: [item], total: 31, size: 20, next: 'n', stats: { from: '2026-11-10', to: '2026-12-09', total: 31, pending: 4, approved: 18, rejected: 6, withdrawn: 3 } }),
    [`${L}&status=REJECTED`]: () => json({ items: [], total: 6, size: 20, next: null, stats: { total: 6, pending: 0, approved: 0, rejected: 6, withdrawn: 0 } }),
    '/api/admin/approvals/badge': () => json({ count: 0 }),
  }, OPS);
  renderAt('/ibapps');
  expect(await screen.findByTestId('kpi-ia-total', {}, LONG)).toHaveTextContent('申请31');
  expect(screen.getByTestId('kpi-ia-pending')).toHaveTextContent('待审4');
  expect(screen.getByTestId('kpi-ia-approved')).toHaveTextContent('已通过18');
  expect(screen.getByTestId('kpi-ia-rejected')).toHaveTextContent('已驳回6');
  expect(screen.getByTestId('kpi-ia-withdrawn')).toHaveTextContent('已撤回3');
  const user = setupUser();
  await user.click(screen.getByRole('combobox', { name: '状态' }));
  await user.click(await screen.findByTitle('已驳回', {}, LONG));
  await waitFor(() => expect(screen.getByTestId('kpi-ia-total')).toHaveTextContent('申请6'), LONG);
  expect(screen.getByTestId('kpi-ia-pending')).toHaveTextContent('待审0');
});

test('crm-proto-gap-2 H11：后端没给统计数（只有时间范围）不显示统计卡', async () => {
  const item = { no: 'SP-2', status: 'PENDING', approvalStatus: 'PENDING', approvalId: 78, claimedByName: null, source: 'INVITE', customerNo: 'C-8', customerName: 'Dewi',
    initiator: null, parentNo: 'C-3', parentName: 'C', inviterNo: 'C-3', createdAt: '2026-12-09 10:00:00' };
  loggedIn({
    '/api/admin/ib/applications?size=20&span=30d': () => json({ items: [item], total: 1, size: 20, next: null, stats: { from: '2026-11-10', to: '2026-12-09' } }),
    '/api/admin/approvals/badge': () => json({ count: 0 }),
  }, OPS);
  renderAt('/ibapps');
  expect(await screen.findByRole('link', { name: 'SP-2' }, LONG)).toBeInTheDocument();
  expect(screen.queryByTestId('kpi-ia-total')).toBeNull();
});
