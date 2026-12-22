import { act, render, screen, within } from '@testing-library/react';
import { MemoryRouter, useLocation } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { ME, apiError, bodyOf, json, loggedIn } from '../testsupport/api';
import { LONG, setupUser } from '../testsupport/user';
import { clearListState } from '../listState';

vi.setConfig({ testTimeout: 20_000 });

function Where() {
  const { pathname } = useLocation();
  return <output data-testid="where">{pathname}</output>;
}
function renderAt(path: string) {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <Providers>
        <App />
        <Where />
      </Providers>
    </MemoryRouter>,
  );
}

const e39 = (id: number, over: object = {}, params: object = {}) => ({
  id,
  type: 'APPROVAL',
  event: 'E-39',
  params: JSON.stringify({ no: `APR-2026-000${id}`, type: 'TEST', typeZh: '测试审批', typeEn: 'Test approval', result: 'APPROVED', ...params }),
  objectType: 'approval',
  objectId: String(id),
  at: '2026-12-10 09:00:00',
  read: false,
  ...over,
});
const page = (items: object[], over: object = {}) => ({
  items,
  total: items.length,
  size: 10,
  next: null,
  stats: { all: items.length, unread: items.filter((x) => !(x as { read: boolean }).read).length, today: 1, from: '2026-11-11', to: '2026-12-10' },
  ...over,
});
const LIST = '/api/admin/notices?size=10&sort=desc';

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
  clearListState();
});
afterEach(() => vi.unstubAllGlobals());

test('TZ-8 铃铛：未读数来自 /notices/badge，读屏念"通知中心（N 条未读）"；点铃铛进通知中心', async () => {
  const f = loggedIn({ '/api/admin/notices/badge': () => json({ unread: 3 }), [LIST]: () => json(page([e39(1)])) });
  renderAt('/home');
  const bell = await screen.findByRole('link', { name: '通知中心（3 条未读）' }, LONG);
  await setupUser().click(bell);
  await vi.waitFor(() => expect(screen.getByTestId('where')).toHaveTextContent('/notices'), LONG);
  expect(await screen.findByText('你发起的测试审批 APR-2026-0001 已通过', {}, LONG)).toBeInTheDocument();
  expect(f.mock.calls.some(([u]) => u === LIST)).toBe(true);
});

test('TZ-9 列表：统计卡 未读 / 今天 / 全部；未读加粗、驳回带原因；点未读的一条 → 标已读、铃铛重取、打开那张审批单', async () => {
  let badge = 0;
  const f = loggedIn({
    '/api/admin/notices/badge': () => json({ unread: 2 - Math.min(badge++, 1) }),
    [LIST]: () => json(page([e39(5), e39(6, { read: true }, { result: 'REJECTED', reason: '资料不全' })])),
    '/api/admin/notices/5/read': () => json({}),
    '/api/admin/approvals/5': () => apiError(404, 'NOT_FOUND'),
  });
  renderAt('/notices');
  const table = await screen.findByRole('table', {}, LONG);
  expect(screen.getByTestId('kpi-unread')).toHaveTextContent('1');
  expect(screen.getByTestId('kpi-all')).toHaveTextContent('2');
  expect(within(table).getByText('你发起的测试审批 APR-2026-0006 被驳回：资料不全')).toBeInTheDocument();
  const unread = within(table).getByText('你发起的测试审批 APR-2026-0005 已通过');
  expect(unread.closest('tr')).toHaveClass('nt-unread');
  expect(within(table).getByText('你发起的测试审批 APR-2026-0006 被驳回：资料不全').closest('tr')).not.toHaveClass('nt-unread');
  const before = f.mock.calls.filter(([u]) => u === '/api/admin/notices/badge').length;
  await setupUser().click(unread);
  await vi.waitFor(() => expect(screen.getByTestId('where')).toHaveTextContent('/approvals/5'), LONG);
  expect(bodyOf(f, '/api/admin/notices/5/read')).toEqual([{}]);
  await vi.waitFor(() => expect(f.mock.calls.filter(([u]) => u === '/api/admin/notices/badge').length).toBeGreaterThan(before), LONG);
});

test('点已读的一条：不再发标已读，直接打开', async () => {
  const f = loggedIn({ [LIST]: () => json(page([e39(6, { read: true })])), '/api/admin/approvals/6': () => apiError(404, 'NOT_FOUND') });
  renderAt('/notices');
  await setupUser().click(await screen.findByText('你发起的测试审批 APR-2026-0006 已通过', {}, LONG));
  await vi.waitFor(() => expect(screen.getByTestId('where')).toHaveTextContent('/approvals/6'), LONG);
  expect(f.mock.calls.some(([u]) => u === '/api/admin/notices/6/read')).toBe(false);
});

test('全部标已读：页面里二次确认，取消不发；确认后发一次并提示条数', async () => {
  const f = loggedIn({ [LIST]: () => json(page([e39(1), e39(2)])), '/api/admin/notices/read-all': () => json({ marked: 2 }) });
  renderAt('/notices');
  const user = setupUser();
  await user.click(await screen.findByTestId('read-all', {}, LONG));
  await user.click(await screen.findByRole('button', { name: '取消', hidden: true }, LONG));
  expect(bodyOf(f, '/api/admin/notices/read-all')).toEqual([]);
  await user.click(screen.getByTestId('read-all'));
  const pop = await screen.findByText('把所有未读通知都标为已读？', {}, LONG);
  const ok = within(pop.closest('.ant-popover') as HTMLElement).getAllByRole('button', { hidden: true }).find((b) => b.textContent?.includes('全部标已读'))!;
  await user.click(ok);
  expect(await screen.findByTestId('done', {}, LONG)).toHaveTextContent('已把 2 条标为已读');
  expect(bodyOf(f, '/api/admin/notices/read-all')).toEqual([{}]);
});

test('没有未读时不显示"全部标已读"；🟡4 从来没有通知：写"还没有通知。…"，没有"清除筛选"；🟡6 默认全部时间', async () => {
  loggedIn({ [LIST]: () => json(page([], { stats: { all: 0, unread: 0, today: 0, from: null, to: '2026-12-10' } })) });
  renderAt('/notices');
  expect(await screen.findByTestId('empty-never', {}, LONG)).toHaveTextContent('还没有通知。你发起的审批被通过或驳回时会出现在这里。');
  expect(screen.getByTestId('range-hint')).toHaveTextContent('全部时间（服务器日期，到 2026-12-10）');
  expect(screen.queryByTestId('clear-filters')).toBeNull();
  expect(screen.queryByTestId('read-all')).toBeNull();
});

test('🟡6 时间默认"全部"（不发时间参数）；快捷选项 全部 / 今天 / 近 7 天 / 近 30 天 / 自定义；选近 7 天发 span=7d', async () => {
  const d7 = `${LIST}&span=7d`;
  const f = loggedIn({ [LIST]: () => json(page([e39(1)])), [d7]: () => json(page([])) });
  renderAt('/notices');
  await screen.findByRole('table', {}, LONG);
  expect(f.mock.calls.some(([u]) => String(u).includes('span=') || String(u).includes('from='))).toBe(false);
  const user = setupUser();
  await user.click(screen.getByRole('combobox', { name: '日期范围' }));
  await screen.findByRole('listbox', {}, LONG);
  const shown = () => Array.from(document.querySelectorAll('.ant-select-dropdown:not(.ant-select-dropdown-hidden) .ant-select-item-option')).map((o) => o.getAttribute('title'));
  await vi.waitFor(() => expect(shown()).toEqual(['全部', '今天', '近 7 天', '近 30 天', '自定义']), LONG);
  await user.click(await screen.findByTitle('近 7 天', {}, LONG));
  await vi.waitFor(() => expect(f.mock.calls.some(([u]) => u === d7)).toBe(true), LONG);
});

test('🟡5 搜索：占位写"搜单号、类型、驳回原因"；1 个字就近提示、不发请求；2 个字带上 q；🟡4 筛选后没结果给"清除筛选"', async () => {
  const q = `${LIST}&q=${encodeURIComponent('驳回')}`;
  const f = loggedIn({ [LIST]: () => json(page([e39(1)])), [q]: () => json(page([])) });
  renderAt('/notices');
  await screen.findByRole('table', {}, LONG);
  const user = setupUser();
  const box = screen.getByRole('searchbox', { name: '搜单号、类型、驳回原因' });
  expect(box).toHaveAttribute('placeholder', '搜单号、类型、驳回原因');
  await user.type(box, '驳{Enter}');
  expect(await screen.findByTestId('q-err', {}, LONG)).toHaveTextContent('搜索至少输 2 个字');
  expect(f.mock.calls.some(([u]) => String(u).includes('q='))).toBe(false);
  await user.type(box, '回{Enter}');
  expect(await screen.findByTestId('empty-filtered', {}, LONG)).toHaveTextContent('没有符合筛选条件的结果');
  await user.click(screen.getByTestId('clear-filters'));
  expect(await screen.findByText('你发起的测试审批 APR-2026-0001 已通过', {}, LONG)).toBeInTheDocument();
  expect(box).toHaveValue('');
});

test('LB-5 分页（测试审查 🟡2 游标）：下一页把上一页给的 next 原样带到 after、不发 page / asOf；"上一页"回到第 1 页不带 after；底部"共 N 条 · 第 x / y 页"', async () => {
  const items = Array.from({ length: 10 }, (_, i) => e39(i + 1, { read: true }));
  const p2 = '/api/admin/notices?size=10&sort=desc&after=1765357200000_1';
  const f = loggedIn({ [LIST]: () => json(page(items, { total: 11, next: '1765357200000_1' })), [p2]: () => json(page([e39(11, { read: true })], { total: 11 })) });
  renderAt('/notices');
  expect(await screen.findByText('共 11 条 · 第 1 / 2 页', {}, LONG)).toBeInTheDocument();
  expect(screen.getByTestId('pager-prev')).toBeDisabled();
  const user = setupUser();
  await user.click(screen.getByTestId('pager-next'));
  expect(await screen.findByText('你发起的测试审批 APR-2026-00011 已通过', {}, LONG)).toBeInTheDocument();
  expect(screen.getByTestId('pager-total')).toHaveTextContent('共 11 条 · 第 2 / 2 页');
  expect(f.mock.calls.some(([u]) => u === p2)).toBe(true);
  expect(f.mock.calls.some(([u]) => /[?&](page|asOf)=/.test(String(u)))).toBe(false);
  // 最后一页 next 是 null："下一页"不能点
  expect(screen.getByTestId('pager-next')).toBeDisabled();
  const before = f.mock.calls.filter(([u]) => u === LIST).length;
  await user.click(screen.getByTestId('pager-prev'));
  expect(await screen.findByText('你发起的测试审批 APR-2026-0001 已通过', {}, LONG)).toBeInTheDocument();
  expect(f.mock.calls.filter(([u]) => u === LIST).length).toBe(before + 1);
});

test('PR #18 复审 🟡2：第 1 → 2 → 3 页再点"上一页"，带的是第 2 页的游标、显示"第 2 / 3 页"、"下一页"能点；🟡1 第 3 页起有"回第 1 页"', async () => {
  const p = (from: number, n: number) => Array.from({ length: n }, (_, i) => e39(from + i, { read: true }));
  const c1 = '1765357200000_11';
  const c2 = '1765357100000_21';
  const p2 = `${LIST}&after=${c1}`;
  const p3 = `${LIST}&after=${c2}`;
  const f = loggedIn({
    [LIST]: () => json(page(p(1, 10), { total: 23, next: c1 })),
    [p2]: () => json(page(p(11, 10), { total: 23, next: c2 })),
    [p3]: () => json(page(p(21, 3), { total: 23 })),
  });
  renderAt('/notices');
  const user = setupUser();
  await screen.findByText('共 23 条 · 第 1 / 3 页', {}, LONG);
  expect(screen.queryByTestId('pager-first')).toBeNull();
  await user.click(screen.getByTestId('pager-next'));
  await screen.findByText('共 23 条 · 第 2 / 3 页', {}, LONG);
  expect(screen.queryByTestId('pager-first')).toBeNull();
  await user.click(screen.getByTestId('pager-next'));
  await screen.findByText('你发起的测试审批 APR-2026-00023 已通过', {}, LONG);
  expect(screen.getByTestId('pager-total')).toHaveTextContent('第 3 / 3 页');
  expect(screen.getByTestId('pager-next')).toBeDisabled();
  const n2 = f.mock.calls.filter(([u]) => u === p2).length;
  await user.click(screen.getByTestId('pager-prev'));
  await screen.findByText('你发起的测试审批 APR-2026-00011 已通过', {}, LONG);
  expect(f.mock.calls.filter(([u]) => u === p2).length).toBe(n2 + 1);
  expect(screen.getByTestId('pager-total')).toHaveTextContent('共 23 条 · 第 2 / 3 页');
  expect(screen.getByTestId('pager-next')).toBeEnabled();
  // 再到第 3 页，点"回第 1 页"：发不带 after 的第 1 页
  await user.click(screen.getByTestId('pager-next'));
  await screen.findByText('你发起的测试审批 APR-2026-00023 已通过', {}, LONG);
  const n1 = f.mock.calls.filter(([u]) => u === LIST).length;
  await user.click(screen.getByTestId('pager-first'));
  await screen.findByText('你发起的测试审批 APR-2026-0001 已通过', {}, LONG);
  expect(f.mock.calls.filter(([u]) => u === LIST).length).toBe(n1 + 1);
  expect(screen.getByTestId('pager-total')).toHaveTextContent('共 23 条 · 第 1 / 3 页');
  expect(screen.queryByTestId('pager-first')).toBeNull();
});

test('PR #18 复审 🟢3：换页的请求还没回来时表格转圈，不让旧的行配着新的页码', async () => {
  const c1 = '1765357200000_11';
  let release: (v: Response) => void = () => {};
  const slow = new Promise<Response>((r) => { release = r; });
  loggedIn({ [LIST]: () => json(page(Array.from({ length: 10 }, (_, i) => e39(i + 1, { read: true })), { total: 11, next: c1 })), [`${LIST}&after=${c1}`]: () => slow });
  renderAt('/notices');
  await screen.findByText('共 11 条 · 第 1 / 2 页', {}, LONG);
  expect(document.querySelector('.ant-table-wrapper .ant-spin-spinning')).toBeNull();
  await setupUser().click(screen.getByTestId('pager-next'));
  await vi.waitFor(() => expect(document.querySelector('.ant-table-wrapper .ant-spin-spinning')).not.toBeNull(), LONG);
  await act(async () => {
    release(json(page([e39(11, { read: true })], { total: 11 })));
    await new Promise((r) => setTimeout(r, 50));
  });
  await screen.findByText('你发起的测试审批 APR-2026-00011 已通过', {}, LONG);
  await vi.waitFor(() => expect(document.querySelector('.ant-table-wrapper .ant-spin-spinning')).toBeNull(), LONG);
});

test('🟢5 连着换筛选：先发的请求后回来，不覆盖后发的结果', async () => {
  const typed = `${LIST}&type=APPROVAL`;
  let release: (v: Response) => void = () => {};
  const slow = new Promise<Response>((r) => { release = r; });
  loggedIn({ [LIST]: () => slow, [typed]: () => json(page([e39(2)])) });
  renderAt('/notices');
  const user = setupUser();
  // 第一次（不带类型）还没回来，就选了类型
  await user.click(await screen.findByRole('combobox', { name: '类型' }, LONG));
  await user.click(await screen.findByTitle('审批', {}, LONG));
  expect(await screen.findByText('你发起的测试审批 APR-2026-0002 已通过', {}, LONG)).toBeInTheDocument();
  await act(async () => {
    release(json(page([e39(3)])));
    await new Promise((r) => setTimeout(r, 50));
  });
  expect(screen.queryByText('你发起的测试审批 APR-2026-0003 已通过')).toBeNull();
  expect(screen.getByText('你发起的测试审批 APR-2026-0002 已通过')).toBeInTheDocument();
});

test('🟢4 搜索至少 2 个字按"字"算：一个表情是 1 个字（不按 UTF-16 算成 2）', async () => {
  const f = loggedIn({ [LIST]: () => json(page([e39(1)])) });
  renderAt('/notices');
  await screen.findByRole('table', {}, LONG);
  await setupUser().type(screen.getByRole('searchbox', { name: '搜单号、类型、驳回原因' }), '😀{Enter}');
  expect(await screen.findByTestId('q-err', {}, LONG)).toHaveTextContent('搜索至少输 2 个字');
  expect(f.mock.calls.some(([u]) => String(u).includes('q='))).toBe(false);
});

test('运维安全审查 🟢3：通知里用户填的字（驳回原因）隔离显示，方向控制符、零宽字符显示成 \\uXXXX', async () => {
  loggedIn({ [LIST]: () => json(page([e39(6, { read: true }, { result: 'REJECTED', reason: '资料\u202E不全\u200B' })])) });
  renderAt('/notices');
  const cell = await screen.findByText('你发起的测试审批 APR-2026-0006 被驳回：资料\\u202E不全\\u200B', {}, LONG);
  expect(cell.closest('bdi')).not.toBeNull();
  // 🟢1：后面跟灰色小标签"含隐藏字符"，编码照样保留
  expect(within(cell.closest('tr') as HTMLElement).getByTestId('hidden-chars')).toHaveTextContent('含隐藏字符');
});

test('没有控制符的通知不显示"含隐藏字符"', async () => {
  loggedIn({ [LIST]: () => json(page([e39(6, { read: true }, { result: 'REJECTED', reason: '资料不全' })])) });
  renderAt('/notices');
  await screen.findByText('你发起的测试审批 APR-2026-0006 被驳回：资料不全', {}, LONG);
  expect(screen.queryByTestId('hidden-chars')).toBeNull();
});

test('LB-6 Q8 筛选只在这次浏览器会话里记：换页回来还在；回到登录页就清掉', async () => {
  const typed = '/api/admin/notices?size=10&sort=desc&type=APPROVAL';
  const f = loggedIn({ [LIST]: () => json(page([])), [typed]: () => json(page([])) });
  const { unmount } = renderAt('/notices');
  const user = setupUser();
  await screen.findByTestId('empty-never', {}, LONG);
  await user.click(screen.getByRole('combobox', { name: '类型' }));
  await user.click(await screen.findByTitle('审批', {}, LONG));
  await vi.waitFor(() => expect(f.mock.calls.some(([u]) => u === typed)).toBe(true), LONG);
  unmount();
  f.mockClear();
  const r2 = renderAt('/notices');
  await screen.findByTestId('empty-filtered', {}, LONG);
  expect(f.mock.calls.map(([u]) => u)).toContain(typed);
  expect(f.mock.calls.map(([u]) => u)).not.toContain(LIST);
  r2.unmount();
  // 退出 / 会话过期都会回到登录页：登录页一出现就清
  loggedIn({ '/api/admin/me': () => apiError(401, 'UNAUTHENTICATED') });
  const r3 = renderAt('/login');
  await screen.findByLabelText('邮箱', {}, LONG);
  r3.unmount();
  const f2 = loggedIn({ [LIST]: () => json(page([])) });
  renderAt('/notices');
  await screen.findByTestId('empty-never', {}, LONG);
  expect(f2.mock.calls.map(([u]) => u)).toContain(LIST);
  expect(f2.mock.calls.map(([u]) => u)).not.toContain(typed);
});

test('sessionStorage 不能用（隐私模式）：页面照常用默认筛选', async () => {
  const get = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new Error('denied');
  });
  const set = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new Error('denied');
  });
  try {
    loggedIn({ [LIST]: () => json(page([e39(1)])) });
    renderAt('/notices');
    expect(await screen.findByText('你发起的测试审批 APR-2026-0001 已通过', {}, LONG)).toBeInTheDocument();
  } finally {
    get.mockRestore();
    set.mockRestore();
  }
});

test('英文：类型、内容按英文拼（类型名用 typeEn）；后端错误码按当前语言显示', async () => {
  await act(() => i18n.changeLanguage('en'));
  loggedIn({ [LIST]: () => json(page([e39(1, {}, { result: 'REJECTED', reason: 'missing docs' })])) });
  renderAt('/notices');
  expect(await screen.findByText('Your Test approval APR-2026-0001 was rejected: missing docs', {}, LONG)).toBeInTheDocument();
  expect(screen.getAllByText('Approval').length).toBeGreaterThan(0);
});

test('后端拒绝（例如日期范围超过 12 个月）：显示错误码对应的话；🟡4 点"重试"重新取', async () => {
  let n = 0;
  loggedIn({ [LIST]: () => (++n === 1 ? apiError(400, 'RANGE_TOO_LONG') : json(page([e39(1)]))) });
  renderAt('/notices');
  expect(await screen.findByTestId('error', {}, LONG)).toHaveTextContent('日期范围最长 12 个月，请缩短');
  await setupUser().click(screen.getByTestId('retry'));
  expect(await screen.findByText('你发起的测试审批 APR-2026-0001 已通过', {}, LONG)).toBeInTheDocument();
  expect(screen.queryByTestId('error')).toBeNull();
});

test('测试管理员不取铃铛未读数（没有员工号）', async () => {
  const f = loggedIn({}, { ...ME, testAdmin: true });
  renderAt('/home');
  await screen.findByRole('link', { name: '通知中心（0 条未读）' }, LONG);
  expect(f.mock.calls.some(([u]) => u === '/api/admin/notices/badge')).toBe(false);
});

test('第 1 批 D4-2 手机宽度（≤ 860）每条一张卡片（LB-13，以前是小号表格）：类型 + 时间、内容、已读状态；未读的加 nt-unread；点卡片标已读并打开审批单', async () => {
  const orig = window.matchMedia;
  window.matchMedia = ((q: string) => ({
    matches: q.includes('860px'), media: q, onchange: null, addListener: () => {}, removeListener: () => {},
    addEventListener: () => {}, removeEventListener: () => {}, dispatchEvent: () => false,
  })) as typeof window.matchMedia;
  try {
    const f = loggedIn({
      [LIST]: () => json(page([e39(5), e39(6, { read: true })])),
      '/api/admin/notices/5/read': () => json({ ok: true }),
      '/api/admin/notices/badge': () => json({ unread: 1 }),
    });
    renderAt('/notices');
    const cards = await screen.findAllByTestId('nt-card', {}, LONG);
    expect(cards).toHaveLength(2);
    expect(screen.queryByRole('table')).toBeNull();
    expect(Array.from(cards[0].children).map((c) => c.textContent)).toEqual(['审批2026-12-10 09:00:00', '你发起的测试审批 APR-2026-0005 已通过', '未读']);
    expect(cards[0]).toHaveClass('nt-unread');
    expect(cards[1]).not.toHaveClass('nt-unread');
    expect(cards[1]).toHaveAttribute('aria-label', '你发起的测试审批 APR-2026-0006 已通过');
    await setupUser().click(cards[0]);
    await vi.waitFor(() => expect(screen.getByTestId('where')).toHaveTextContent('/approvals/5'), LONG);
    expect(bodyOf(f, '/api/admin/notices/5/read')).toHaveLength(1);
  } finally {
    window.matchMedia = orig;
  }
});

const rbCell = (id: number, over: object = {}) => ({
  id,
  type: 'REBATE',
  event: 'RB-CELL',
  params: JSON.stringify({ no: `APR-2026-000${id}`, plan: '标准 A', cells: 'real\\std × Metals、real\\std × Forex', chains: '3' }),
  objectType: 'rebate_plan',
  objectId: '42',
  at: '2026-12-10 09:00:00',
  read: false,
  ...over,
});

test('AC-09-63 返佣汇总提醒 RB-CELL：通知中心显示"方案标准 A 新加格子 …，3 条链没填"（中英文）；点开去这个方案的链列表', async () => {
  const f = loggedIn({
    [LIST]: () => json(page([rbCell(7)])),
    '/api/admin/notices/7/read': () => json({ ok: true }),
    '/api/admin/notices/badge': () => json({ unread: 1 }),
    '/api/admin/rebate/plans/42': () => apiError(404, 'PLAN_NOT_FOUND'),
  });
  renderAt('/notices');
  const table = await screen.findByRole('table', {}, LONG);
  const zh = within(table).getByText('方案标准 A 新加格子 real\\std × Metals、real\\std × Forex，3 条链没填');
  expect(zh.closest('tr')).toHaveTextContent('返佣');
  expect(within(table).queryByText(/通知 RB-CELL/)).toBeNull();
  await act(async () => {
    await i18n.changeLanguage('en');
  });
  expect(await within(table).findByText('Plan 标准 A added cells real\\std × Metals, real\\std × Forex; 3 chains not filled', {}, LONG)).toBeInTheDocument();
  await act(async () => {
    await i18n.changeLanguage('zh-CN');
  });
  await setupUser().click(within(table).getByText('方案标准 A 新加格子 real\\std × Metals、real\\std × Forex，3 条链没填'));
  await vi.waitFor(() => expect(screen.getByTestId('where')).toHaveTextContent('/plans/42/chains'), LONG);
  expect(bodyOf(f, '/api/admin/notices/7/read')).toHaveLength(1);
});

test('B5-3 漏入账高级提醒 RB-STUCK：通知中心显示"【高级】… 还有 2 个 IB 的佣金没入账"（中英文），不显示"通知 RB-STUCK"', async () => {
  loggedIn({
    [LIST]: () =>
      json(page([{ ...rbCell(8), event: 'RB-STUCK', params: JSON.stringify({ count: '2', day: '2026-12-20' }), objectType: 'settle_run', objectId: '2026-12-20' }])),
    '/api/admin/notices/badge': () => json({ unread: 1 }),
  });
  renderAt('/notices');
  const table = await screen.findByRole('table', {}, LONG);
  expect(within(table).getByText('【高级】2026-12-20 日结后还有 2 个 IB 的佣金没入账，这天的闸没关、每分钟重试，请尽快排查')).toBeInTheDocument();
  expect(within(table).queryByText(/通知 RB-STUCK/)).toBeNull();
  await act(async () => {
    await i18n.changeLanguage('en');
  });
  expect(await within(table).findByText(/\[High\] 2 IB\(s\) still have unsettled commission for 2026-12-20/, {}, LONG)).toBeInTheDocument();
  await act(async () => {
    await i18n.changeLanguage('zh-CN');
  });
});

const crmNote = (id: number, event: string, params: object, objectType: string | null = 'customer', objectId: string | null = '501') => ({
  id,
  type: 'CUSTOMER',
  event,
  params: JSON.stringify(params),
  objectType,
  objectId,
  at: '2026-12-10 09:00:00',
  read: false,
});

test('B6-10 给销售的客户类站内信 E-03 / E-05 / E-06 / E-11 / E-33 / E-34：中英文都有文案、不显示"通知 E-xx"；E-06 原因随语言；点客户类的打开客户详情', async () => {
  const f = loggedIn({
    [LIST]: () =>
      json(
        page([
          crmNote(31, 'E-03', { customerNo: 'C-00000501', source: 'PROMO' }),
          crmNote(32, 'E-05', { customerNo: 'C-00000502', result: 'APPROVED' }),
          crmNote(33, 'E-06', { customerNo: 'C-00000503', result: 'REJECTED', reason: '照片看不清', reasonEn: 'Unreadable' }),
          crmNote(34, 'E-11', { customerNo: 'C-00000504', amount: '100.00', fundTxNo: 'DEP-1' }),
          crmNote(35, 'E-33', { customerNo: 'C-00000505' }),
          crmNote(36, 'E-34', { from: '张三', customers: '2', ibs: '1' }, null, null),
        ]),
      ),
    '/api/admin/notices/31/read': () => json({ ok: true }),
    '/api/admin/notices/badge': () => json({ unread: 6 }),
    '/api/admin/customers/501': () => apiError(404, 'NOT_FOUND'),
  });
  renderAt('/notices');
  const table = await screen.findByRole('table', {}, LONG);
  for (const text of [
    '客户 C-00000501 分给了你（推广码所属销售）',
    '你名下的客户 C-00000502 认证已通过',
    '你名下的客户 C-00000503 认证未通过：照片看不清',
    '你名下的客户 C-00000504 首次入金 100.00 USDT（DEP-1）',
    '客户 C-00000505 改到了你名下',
    '张三 的 2 个客户、1 个 IB 交接给了你',
  ])
    expect(within(table).getByText(text)).toBeInTheDocument();
  expect(within(table).queryByText(/通知 E-/)).toBeNull();
  await act(async () => {
    await i18n.changeLanguage('en');
  });
  expect(await within(table).findByText('Customer C-00000501 was assigned to you (promo code owner)', {}, LONG)).toBeInTheDocument();
  expect(within(table).getByText('Your customer C-00000503 was not verified: Unreadable')).toBeInTheDocument();
  expect(within(table).getByText('Customer C-00000505 has been moved to you')).toBeInTheDocument();
  expect(within(table).getByText('2 customers and 1 IBs of 张三 have been handed over to you')).toBeInTheDocument();
  await act(async () => {
    await i18n.changeLanguage('zh-CN');
  });
  await setupUser().click(within(table).getByText('客户 C-00000501 分给了你（推广码所属销售）'));
  await vi.waitFor(() => expect(screen.getByTestId('where')).toHaveTextContent('/customers/501'), LONG);
  expect(bodyOf(f, '/api/admin/notices/31/read')).toHaveLength(1);
});
