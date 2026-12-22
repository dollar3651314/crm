import { act, render, screen, waitFor, within } from '@testing-library/react';
import { Providers } from '../Providers';
import i18n from '../i18n';
import { MeContext, type Me } from '../auth/me';
import { ME, apiError, json, stubApi } from '../testsupport/api';
import { LONG, setupUser } from '../testsupport/user';
import { clearListState, useListState } from '../listState';
import { DataList, dataScopeColumn, rangeTooLong, Q_MAX_BYTES, Q_MAX_CHARS, Q_MAX_CJK, type DataListProps, type FilterDef, type ListState } from './DataList';
import { DEFAULT_SPAN, explicitSpanParams, spanParams } from './ListFilters';

// 通用列表组件 DataList（第 1 批 D4-2，任务书 D4-a2；说明书 35 的 LB-1～LB-13）：每条要求至少一个用例。
// 接口用 stubApi 按网址给假回应（网址一字不差，参数顺序也算）；排版（长串不撑宽、整页不横滑）jsdom 量不了，在 e2e datalist-layout.spec.ts 量。

vi.setConfig({ testTimeout: 20_000 });

interface Row {
  id: number;
  name: string;
  at: string;
  scope: string;
}
interface Stats {
  total: number;
  from: string | null;
  to: string;
}
interface F extends ListState {
  q: string;
  status?: string;
  no?: string;
}

const row = (id: number, over: Partial<Row> = {}): Row => ({ id, name: `客户${id}`, at: '2026-12-10 09:00:00', scope: 'OWN', ...over });
const rows = (from: number, n: number) => Array.from({ length: n }, (_, i) => row(from + i));
const page = (items: Row[], over: object = {}) => ({ items, total: items.length, size: 10, next: null, stats: { total: items.length, from: '2026-11-11', to: '2026-12-10' }, ...over });
const BASE = '/api/admin/x?size=10&sort=desc';

const url = (f: F, after: string | null) => {
  const ps = new URLSearchParams({ size: String(f.size), sort: f.sort });
  if (f.status) ps.set('status', f.status);
  if (f.q.trim()) ps.set('q', f.q.trim());
  const sp = spanParams(f);
  for (const k of ['span', 'from', 'to'] as const) {
    const v = sp[k];
    if (v) ps.set(k, v);
  }
  if (after) ps.set('after', after);
  return `/api/admin/x?${ps}`;
};
const FILTERS: FilterDef<F>[] = [
  { kind: 'search', key: 'q', label: '搜姓名', minChars: 2 },
  { kind: 'select', key: 'status', label: '状态', options: [{ value: 'A', label: '甲' }, { value: 'B', label: '乙' }] },
  { kind: 'span' },
];

function props(over: Partial<DataListProps<Row, Stats, F>> = {}): DataListProps<Row, Stats, F> {
  return {
    id: 'dl-test',
    url,
    columns: [
      { title: '姓名', dataIndex: 'name' },
      dataScopeColumn<Row>('数据范围', (r) => r.scope),
      { title: '时间', dataIndex: 'at', sortable: true },
    ],
    filters: FILTERS,
    card: { render: (r) => (<><b className="c-name">{r.name}</b><div className="subtle">{r.at}</div></>) },
    rowKey: (r) => r.id,
    defaults: { q: '', sort: 'desc', size: 10 },
    cleared: { q: '', status: undefined, span: undefined, from: undefined, to: undefined },
    kpis: (s) => [{ id: 'total', k: '共计', v: s.total }],
    range: (s) => ({ from: s.from, to: s.to }),
    empty: { title: '还没有客户', desc: '客户注册后出现在这里', action: <button type="button">去邀请</button> },
    ...over,
  };
}

function show(over: Partial<DataListProps<Row, Stats, F>> = {}, me: Me = { ...ME, dataScope: 'OWN' }) {
  return render(
    <Providers>
      <MeContext.Provider value={me}>
        <DataList<Row, Stats, F> {...props(over)} />
      </MeContext.Provider>
    </Providers>,
  );
}

const total = () => screen.getByTestId('pager-total').textContent;
const calls = (f: ReturnType<typeof stubApi>) => f.mock.calls.map(([u]) => String(u));

/** 手机宽度（≤ 860px）：useNarrow 读 matchMedia */
function narrow() {
  const orig = window.matchMedia;
  window.matchMedia = ((q: string) => ({
    matches: q.includes('860px'), media: q, onchange: null, addListener: () => {}, removeListener: () => {},
    addEventListener: () => {}, removeEventListener: () => {}, dispatchEvent: () => false,
  })) as typeof window.matchMedia;
  return () => {
    window.matchMedia = orig;
  };
}

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
  clearListState();
});
afterEach(() => vi.unstubAllGlobals());

test('LB-1 五层：统计卡、筛选条、表格、分页依次排；没有导出按钮（LB-10）', async () => {
  stubApi({ [BASE]: () => json(page(rows(1, 3))) });
  show();
  await screen.findByRole('table', {}, LONG);
  const root = screen.getByTestId('datalist');
  const order = ['kpi-total', 'pager'].map((id) => screen.getByTestId(id));
  const filters = root.querySelector('.filters') as HTMLElement;
  const table = root.querySelector('.ant-table-wrapper') as HTMLElement;
  // 统计卡 → 筛选条 → 表格 → 分页（文档顺序）
  const pos = (a: Node, b: Node) => a.compareDocumentPosition(b) & Node.DOCUMENT_POSITION_FOLLOWING;
  expect(pos(order[0], filters)).toBeTruthy();
  expect(pos(filters, table)).toBeTruthy();
  expect(pos(table, order[1])).toBeTruthy();
  expect(screen.getByTestId('kpi-total')).toHaveTextContent('共计3');
  expect(screen.queryByRole('button', { name: /导出|export/i })).toBeNull();
  // 没有批量动作的列表没有批量条、没有勾选框
  expect(screen.queryByTestId('batch-bar')).toBeNull();
  expect(root.querySelector('.ant-table-selection-column')).toBeNull();
});

test('游标翻页：下一页带上一页的 next 作 after；第 3 页起有"回第 1 页"；往回翻用记住的第 2 页游标；不发 page / offset / asOf', async () => {
  const c1 = '1765357200000_91';
  const c2 = '1765357100000_81';
  const f = stubApi({
    [BASE]: () => json(page(rows(100, 10), { total: 23, next: c1 })),
    [`${BASE}&after=${c1}`]: () => json(page(rows(200, 10), { total: 23, next: c2 })),
    [`${BASE}&after=${c2}`]: () => json(page(rows(300, 3), { total: 23 })),
  });
  show();
  await screen.findByText('客户100', {}, LONG);
  const user = setupUser();
  expect(total()).toBe('共 23 条 · 第 1 / 3 页');
  expect(screen.getByTestId('pager-prev')).toBeDisabled();
  await user.click(screen.getByTestId('pager-next'));
  await screen.findByText('客户200', {}, LONG);
  expect(total()).toBe('共 23 条 · 第 2 / 3 页');
  expect(screen.queryByTestId('pager-first')).toBeNull();
  await user.click(screen.getByTestId('pager-next'));
  await screen.findByText('客户300', {}, LONG);
  expect(total()).toBe('共 23 条 · 第 3 / 3 页');
  expect(screen.getByTestId('pager-next')).toBeDisabled();
  expect(screen.getByTestId('pager-first')).toHaveTextContent('回第 1 页');
  // 往回翻：第 2 页用记住的游标 c1 再取一次（不是从头数）
  const n2 = calls(f).filter((u) => u === `${BASE}&after=${c1}`).length;
  await user.click(screen.getByTestId('pager-prev'));
  await screen.findByText('客户200', {}, LONG);
  expect(calls(f).filter((u) => u === `${BASE}&after=${c1}`).length).toBe(n2 + 1);
  expect(total()).toBe('共 23 条 · 第 2 / 3 页');
  await waitFor(() => expect(screen.getByTestId('pager-next')).toBeEnabled());
  await user.click(screen.getByTestId('pager-next'));
  await screen.findByText('客户300', {}, LONG);
  await user.click(screen.getByTestId('pager-first'));
  await screen.findByText('客户100', {}, LONG);
  expect(total()).toBe('共 23 条 · 第 1 / 3 页');
  expect(calls(f).filter((u) => /[?&](page|offset|asOf)=/.test(u))).toEqual([]);
});

test('LB-5 筛选一变回第 1 页：第 2 页上换"状态"，请求不带 after、显示第 1 页', async () => {
  const c1 = '1765357200000_91';
  const f = stubApi({
    [BASE]: () => json(page(rows(100, 10), { total: 12, next: c1 })),
    [`${BASE}&after=${c1}`]: () => json(page(rows(200, 2), { total: 12 })),
    [`${BASE}&status=A`]: () => json(page(rows(500, 1))),
  });
  show();
  await screen.findByText('客户100', {}, LONG);
  const user = setupUser();
  await user.click(screen.getByTestId('pager-next'));
  await screen.findByText('客户200', {}, LONG);
  await user.click(screen.getByRole('combobox', { name: '状态' }));
  await user.click(await screen.findByTitle('甲', {}, LONG));
  await screen.findByText('客户500', {}, LONG);
  expect(total()).toBe('共 1 条 · 第 1 / 1 页');
  expect(calls(f).some((u) => u.includes('status=A&after='))).toBe(false);
});

test('LB-5 每页 10 / 20 / 50：选 20 发 size=20、回第 1 页；LB-4 点时间表头按升序取、回第 1 页', async () => {
  const c1 = '1765357200000_91';
  const f = stubApi({
    [BASE]: () => json(page(rows(100, 10), { total: 12, next: c1 })),
    [`${BASE}&after=${c1}`]: () => json(page(rows(200, 2), { total: 12 })),
    '/api/admin/x?size=20&sort=desc': () => json(page(rows(100, 12), { size: 20 })),
    '/api/admin/x?size=20&sort=asc': () => json(page(rows(700, 12), { size: 20 })),
  });
  show();
  await screen.findByText('客户100', {}, LONG);
  const user = setupUser();
  await user.click(screen.getByTestId('pager-next'));
  await screen.findByText('客户200', {}, LONG);
  await user.click(screen.getByRole('combobox', { name: '每页条数' }));
  await screen.findByRole('listbox', {}, LONG);
  const shown = Array.from(document.querySelectorAll('.ant-select-dropdown:not(.ant-select-dropdown-hidden) .ant-select-item-option')).map((o) => o.getAttribute('title'));
  expect(shown).toEqual(['10 条/页', '20 条/页', '50 条/页']);
  await user.click(await screen.findByTitle('20 条/页', {}, LONG));
  await screen.findByText('客户111', {}, LONG);
  expect(total()).toBe('共 12 条 · 第 1 / 1 页');
  await user.click(screen.getByText('时间', { selector: '.ant-table-column-title' }));
  await screen.findByText('客户700', {}, LONG);
  expect(calls(f)).toContain('/api/admin/x?size=20&sort=asc');
});

test('LB-6 筛选记在 sessionStorage：卸载再打开用记住的筛选；退出登录（clearListState）后回到默认', async () => {
  const typed = `${BASE}&status=B`;
  const f = stubApi({ [BASE]: () => json(page(rows(1, 2))), [typed]: () => json(page([row(9)])) });
  const r1 = show();
  await screen.findByText('客户1', {}, LONG);
  const user = setupUser();
  await user.click(screen.getByRole('combobox', { name: '状态' }));
  await user.click(await screen.findByTitle('乙', {}, LONG));
  await screen.findByText('客户9', {}, LONG);
  r1.unmount();
  f.mockClear();
  const r2 = show();
  await screen.findByText('客户9', {}, LONG);
  expect(calls(f)).toContain(typed);
  expect(calls(f)).not.toContain(BASE);
  r2.unmount();
  clearListState();
  f.mockClear();
  show();
  await screen.findByText('客户1', {}, LONG);
  expect(calls(f)).toContain(BASE);
  expect(calls(f)).not.toContain(typed);
});

test('LB-2 时间默认近 30 天（不发时间参数，后端默认 30 天）；下拉 全部 / 今天 / 近 7 天 / 近 30 天 / 自定义', async () => {
  const f = stubApi({ [BASE]: () => json(page(rows(1, 1))) });
  show();
  await screen.findByText('客户1', {}, LONG);
  expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('近 30 天');
  expect(screen.getByTestId('range-hint')).toHaveTextContent('2026-11-11 至 2026-12-10（服务器日期）');
  expect(calls(f).filter((u) => u.startsWith('/api/admin/x')).every((u) => !/[?&](span|from|to)=/.test(u))).toBe(true);
});

test('LB-2 / AC-35-02 自定义最长 12 个月：刚好 12 个月照常查；多 1 天就近提示"最长 12 个月"、不发请求', () => {
  // 和后端 DayRange 同一条：开始日不早于"结束日往前推 12 个月"
  expect(rangeTooLong({ span: 'custom', from: '2025-12-09', to: '2026-12-09' })).toBe(false);
  expect(rangeTooLong({ span: 'custom', from: '2025-12-08', to: '2026-12-09' })).toBe(true);
  expect(rangeTooLong({ span: 'custom', from: '2025-12-01', to: '2026-12-09' })).toBe(true);
  // 只填一头、快捷选项：前端不判（后端按今天算）
  expect(rangeTooLong({ span: 'custom', from: '2020-01-01' })).toBe(false);
  expect(rangeTooLong({ span: 'all' })).toBe(false);
});

test('AC-35-02 页面：记住的自定义范围超过 12 个月时不发列表请求，显示"自定义时间最长 12 个月"；刚好 12 个月照常发', async () => {
  const over = `${BASE}&from=2025-12-01&to=2026-12-09`;
  const edge = `${BASE}&from=2025-12-09&to=2026-12-09`;
  sessionStorage.setItem('crm.list.dl-test', JSON.stringify({ span: 'custom', from: '2025-12-01', to: '2026-12-09' }));
  const f = stubApi({ [over]: () => json(page([])), [edge]: () => json(page(rows(1, 1))) });
  const r = show();
  expect(await screen.findByTestId('range-err', {}, LONG)).toHaveTextContent('自定义时间最长 12 个月，请缩短（没有查）');
  await act(async () => {
    await new Promise((ok) => setTimeout(ok, 50));
  });
  expect(calls(f)).not.toContain(over);
  r.unmount();
  sessionStorage.setItem('crm.list.dl-test', JSON.stringify({ span: 'custom', from: '2025-12-09', to: '2026-12-09' }));
  show();
  await screen.findByText('客户1', {}, LONG);
  expect(calls(f)).toContain(edge);
  expect(screen.queryByTestId('range-err')).toBeNull();
});

test('AC-35-02 先有数据、再改成超过 12 个月：旧的行、统计、范围小字、分页都不显示（不能翻），只有就近提示；改回 12 个月内照常查（PR #27 联合审查 🟡2）', async () => {
  const edge = `${BASE}&from=2025-12-09&to=2026-12-09`;
  const over = `${BASE}&from=2025-12-01&to=2026-12-09`;
  const f = stubApi({ [BASE]: () => json(page(rows(1, 10), { total: 23, next: '1765357200000_10' })), [edge]: () => json(page(rows(31, 1))), [over]: () => json(page(rows(41, 1))) });
  let set: (p: Partial<F>) => void = () => {};
  function Host() {
    const st = useListState<F>('dl-test', { q: '', sort: 'desc', size: 10 });
    set = st[1];
    return <DataList<Row, Stats, F> {...props({ state: st })} />;
  }
  render(
    <Providers>
      <MeContext.Provider value={{ ...ME, dataScope: 'OWN' }}>
        <Host />
      </MeContext.Provider>
    </Providers>,
  );
  await screen.findByText('客户1', {}, LONG);
  expect(total()).toBe('共 23 条 · 第 1 / 3 页');
  expect(screen.getByTestId('kpi-total')).toBeInTheDocument();
  act(() => set({ span: 'custom', from: '2025-12-01', to: '2026-12-09' }));
  expect(await screen.findByTestId('range-err', {}, LONG)).toHaveTextContent('自定义时间最长 12 个月，请缩短（没有查）');
  expect(screen.queryByText('客户1')).toBeNull();
  expect(screen.queryByTestId('kpi-total')).toBeNull();
  expect(screen.queryByTestId('range-hint')).toBeNull();
  expect(screen.queryByTestId('pager-total')).toBeNull();
  expect(screen.queryByRole('button', { name: /下一页/ })).toBeNull();
  expect(calls(f)).not.toContain(over);
  act(() => set({ from: '2025-12-09' }));
  await screen.findByText('客户31', {}, LONG);
  expect(screen.queryByTestId('range-err')).toBeNull();
  expect(calls(f)).toContain(edge);
});

test('LB-8 空状态一："还没有数据"——页面给的说明和去做的按钮，没有"清除筛选"', async () => {
  stubApi({ [BASE]: () => json(page([])) });
  show();
  const e = await screen.findByTestId('empty-never', {}, LONG);
  expect(e).toHaveTextContent('还没有客户客户注册后出现在这里只显示所选时间段里的记录（见上方日期），更早的可在“日期范围”里选更长的时间去邀请');
  expect(screen.getByTestId('empty-span'), 'B6-9 #123 审查：没有筛选的空列表也说明只显示所选时间段，免得以为没有数据').toBeInTheDocument();
  expect(within(e).getByRole('button', { name: '去邀请' })).toBeInTheDocument();
  expect(screen.queryByTestId('clear-filters')).toBeNull();
  expect(screen.queryByTestId('empty-filtered')).toBeNull();
});

test('LB-8 空状态二："筛选后没结果"给"清除筛选"，点了回到不带筛选的请求', async () => {
  const typed = `${BASE}&status=A`;
  const f = stubApi({ [BASE]: () => json(page(rows(1, 2))), [typed]: () => json(page([])) });
  show();
  await screen.findByText('客户1', {}, LONG);
  const user = setupUser();
  await user.click(screen.getByRole('combobox', { name: '状态' }));
  await user.click(await screen.findByTitle('甲', {}, LONG));
  expect(await screen.findByTestId('empty-filtered', {}, LONG)).toHaveTextContent('没有符合筛选条件的结果');
  expect(screen.queryByTestId('empty-never')).toBeNull();
  f.mockClear();
  await user.click(screen.getByTestId('clear-filters'));
  await screen.findByText('客户1', {}, LONG);
  expect(calls(f)).toContain(BASE);
});

test('LB-8 第一次取数是骨架屏（没有表格）；回来后骨架屏没了、出表格', async () => {
  let release: (r: Response) => void = () => {};
  stubApi({ [BASE]: () => new Promise<Response>((ok) => { release = ok; }) });
  show();
  expect(await screen.findByTestId('list-skeleton', {}, LONG)).toHaveAttribute('aria-busy', 'true');
  expect(screen.queryByRole('table')).toBeNull();
  await act(async () => {
    release(json(page(rows(1, 1))));
  });
  await screen.findByText('客户1', {}, LONG);
  expect(screen.queryByTestId('list-skeleton')).toBeNull();
});

test('LB-8 出错给"重试"：写后端的原因；点重试再取，出数据、提示没了', async () => {
  let n = 0;
  stubApi({ [BASE]: () => (n++ === 0 ? apiError(400, 'RANGE_TOO_LONG') : json(page(rows(1, 1)))) });
  show();
  expect(await screen.findByTestId('error', {}, LONG)).toHaveTextContent('日期范围最长 12 个月，请缩短');
  expect(screen.queryByTestId('list-skeleton')).toBeNull();
  await setupUser().click(screen.getByTestId('retry'));
  await screen.findByText('客户1', {}, LONG);
  expect(screen.queryByTestId('error')).toBeNull();
});

test('先有数据、换时间段后接口出错：旧的行、统计、范围小字、分页都不留（不然看着像新时间段的结果），只有出错提示和重试（#135 审查 🟡1）', async () => {
  const d7 = `${BASE}&span=7d`;
  stubApi({ [BASE]: () => json(page(rows(1, 10), { total: 23, next: '1765357200000_10' })), [d7]: () => apiError(500, 'BOOM') });
  let set: (p: Partial<F>) => void = () => {};
  function Host() {
    const st = useListState<F>('dl-test', { q: '', sort: 'desc', size: 10 });
    set = st[1];
    return <DataList<Row, Stats, F> {...props({ state: st })} />;
  }
  render(
    <Providers>
      <MeContext.Provider value={{ ...ME, dataScope: 'OWN' }}>
        <Host />
      </MeContext.Provider>
    </Providers>,
  );
  await screen.findByText('客户1', {}, LONG);
  expect(screen.getByTestId('range-hint')).toBeInTheDocument();
  expect(screen.getByTestId('kpi-total')).toBeInTheDocument();
  act(() => set({ span: '7d' }));
  await screen.findByTestId('error', {}, LONG);
  expect(screen.queryByText('客户1')).toBeNull();
  expect(screen.queryByTestId('range-hint')).toBeNull();
  expect(screen.queryByTestId('kpi-total')).toBeNull();
  expect(screen.queryByTestId('pager-total')).toBeNull();
  expect(screen.getByTestId('retry')).toBeInTheDocument();
});

test('关键字至少 2 个字（按字算，表情 1 个字）：少了就近提示、不发请求；够了带 q 回第 1 页', async () => {
  const q = `${BASE}&q=%E5%AE%A2%E6%88%B7`;
  const f = stubApi({ [BASE]: () => json(page(rows(1, 1))), [q]: () => json(page([row(3)])) });
  show();
  await screen.findByText('客户1', {}, LONG);
  const user = setupUser();
  const box = screen.getByRole('searchbox', { name: '搜姓名' });
  await user.type(box, '😀{Enter}');
  expect(await screen.findByTestId('q-err', {}, LONG)).toHaveTextContent('搜索至少输 2 个字');
  expect(calls(f).some((u) => u.includes('q='))).toBe(false);
  await user.clear(box);
  await user.type(box, '客户{Enter}');
  await screen.findByText('客户3', {}, LONG);
  expect(screen.queryByTestId('q-err')).toBeNull();
});

test('PR #29 第 4 轮 🟢2、第 5 轮 🟡2：关键字按网址编码后超过字节上限就近提示、不发请求（Nginx 一行请求头最长 2 KB）；提示里的数字 = 输入框的 maxLength 和字节上限常量（插值）；上限以内照常查', async () => {
  const q = `${BASE}&q=${encodeURIComponent('客'.repeat(Q_MAX_CJK))}`;
  const f = stubApi({ [BASE]: () => json(page(rows(1, 1))), [q]: () => json(page([row(3)])) });
  show();
  await screen.findByText('客户1', {}, LONG);
  const box = screen.getByRole('searchbox', { name: '搜姓名' });
  expect(box).toHaveAttribute('maxlength', String(Q_MAX_CHARS));
  // showCount：上限看得见
  expect(box.closest('.ant-input-affix-wrapper')?.querySelector('.ant-input-show-count-suffix')?.textContent).toBe(`0 / ${Q_MAX_CHARS}`);
  const user = setupUser();
  // 多 1 个汉字（每个编码后 9 字节）就超
  await user.click(box);
  await user.paste('客'.repeat(Q_MAX_CJK + 1));
  await user.keyboard('{Enter}');
  const err = await screen.findByTestId('q-err', {}, LONG);
  expect(err).toHaveTextContent(`搜索内容太长：每个框最多 ${Q_MAX_CHARS} 字，所有搜索框合起来最多约 ${Math.floor(Q_MAX_BYTES / 9)} 个汉字，请删减（没有查）`);
  expect(calls(f).some((u) => u.includes('q='))).toBe(false);
  await user.clear(box);
  await user.paste('客'.repeat(Q_MAX_CJK));
  await user.keyboard('{Enter}');
  await screen.findByText('客户3', {}, LONG);
  expect(screen.queryByTestId('q-err')).toBeNull();
  expect(calls(f)).toContain(q);
});

test('PR #29 第 5 轮 🟢1：合起来算字节时，别的框里还没回车的字也算——编号框先填一半不回车，姓名框再填一半回车，合起来超了就提示、不发请求', async () => {
  const f = stubApi({ [BASE]: () => json(page(rows(1, 1))) });
  show({ filters: [...FILTERS, { kind: 'text', key: 'no', label: '编号' }] });
  await screen.findByText('客户1', {}, LONG);
  const user = setupUser();
  const half = Math.ceil(Q_MAX_CJK / 2) + 1;
  await user.click(screen.getByRole('searchbox', { name: '编号' }));
  await user.paste('客'.repeat(half)); // 不回车：筛选里还没有它
  await user.click(screen.getByRole('searchbox', { name: '搜姓名' }));
  await user.paste('客'.repeat(half));
  await user.keyboard('{Enter}');
  expect(await screen.findByTestId('q-err', {}, LONG)).toHaveTextContent('搜索内容太长');
  expect(calls(f).some((u) => u.includes('q='))).toBe(false);
});

test('LB-9 批量：只勾当前页；确认写清条数；结果"成功 1 条，失败 1 条"和失败原因；换页清掉勾选', async () => {
  const c1 = '1765357200000_91';
  stubApi({
    [BASE]: () => json(page(rows(1, 3), { total: 4, next: c1 })),
    [`${BASE}&after=${c1}`]: () => json(page([row(4)], { total: 4 })),
  });
  const run = vi.fn(async (rs: Row[]) => ({ ok: rs.length - 1, failed: [{ id: rs[1].id, reason: '已关闭的不能改' }] }));
  show({ batch: [{ key: 'tag', label: '打标签', run }] });
  await screen.findByText('客户1', {}, LONG);
  const user = setupUser();
  expect(screen.queryByTestId('batch-bar')).toBeNull();
  const boxes = () => within(screen.getByRole('table')).getAllByRole('checkbox');
  // 表头一个"全选这一页" + 3 行
  expect(boxes()).toHaveLength(4);
  await user.click(boxes()[1]);
  await user.click(boxes()[2]);
  expect(screen.getByTestId('batch-bar')).toHaveTextContent('已选 2 条');
  await user.click(screen.getByTestId('batch-tag'));
  expect(await screen.findByTestId('batch-confirm', {}, LONG)).toHaveTextContent('确定对选中的 2 条执行"打标签"？只处理这一页勾选的。');
  expect(run).not.toHaveBeenCalled();
  const dialog = screen.getByRole('dialog');
  await user.click(within(dialog).getByRole('button', { name: /确\s*认/ }));
  const done = await screen.findByTestId('batch-result', {}, LONG);
  expect(run).toHaveBeenCalledTimes(1);
  expect(run.mock.calls[0][0].map((r) => r.id)).toEqual([1, 2]);
  expect(done).toHaveTextContent('成功 1 条，失败 1 条');
  expect(done).toHaveTextContent('2：已关闭的不能改');
  // 全选只选这一页
  await user.click(boxes()[0]);
  expect(screen.getByTestId('batch-bar')).toHaveTextContent('已选 3 条');
  await user.click(screen.getByTestId('pager-next'));
  await screen.findByText('客户4', {}, LONG);
  expect(screen.queryByTestId('batch-bar')).toBeNull();
});

test('LB-9 批量全部成功写"成功 N 条"；取消确认不执行', async () => {
  stubApi({ [BASE]: () => json(page(rows(1, 2))) });
  const run = vi.fn(async (rs: Row[]) => ({ ok: rs.length, failed: [] }));
  show({ batch: [{ key: 'tag', label: '打标签', run }] });
  await screen.findByText('客户1', {}, LONG);
  const user = setupUser();
  await user.click(within(screen.getByRole('table')).getAllByRole('checkbox')[0]);
  await user.click(screen.getByTestId('batch-tag'));
  await screen.findByTestId('batch-confirm', {}, LONG);
  await user.click(within(screen.getByRole('dialog')).getByRole('button', { name: /取\s*消/ }));
  expect(run).not.toHaveBeenCalled();
  await user.click(screen.getByTestId('batch-tag'));
  await user.click(within(await screen.findByRole('dialog', {}, LONG)).getByRole('button', { name: /确\s*认/ }));
  expect(await screen.findByTestId('batch-result', {}, LONG)).toHaveTextContent('成功 2 条');
  expect(screen.getByTestId('batch-result')).not.toHaveTextContent('失败');
});

test('LB-13 手机宽度（≤ 860）每行一张卡片、没有表格；统计一行小字；筛选收进"筛选"按钮；卡片可勾选', async () => {
  const restore = narrow();
  try {
    stubApi({ [BASE]: () => json(page(rows(1, 3), { total: 3 })) });
    show({ batch: [{ key: 'tag', label: '打标签', run: async () => ({ ok: 1, failed: [] }) }] });
    const cards = await screen.findAllByTestId('dl-card', {}, LONG);
    expect(cards).toHaveLength(3);
    expect(screen.queryByRole('table')).toBeNull();
    expect(cards[0].querySelector('.c-name')).toHaveTextContent('客户1');
    expect(screen.getByTestId('kpi-line')).toHaveTextContent('共计 3');
    expect(document.getElementById('dl-test-filters')).not.toBeVisible();
    const user = setupUser();
    await user.click(screen.getByTestId('filters-toggle'));
    expect(document.getElementById('dl-test-filters')).toBeVisible();
    await user.click(within(cards[1]).getByRole('checkbox', { name: '选这一行' }));
    expect(screen.getByTestId('batch-bar')).toHaveTextContent('已选 1 条');
    expect(screen.getByTestId('pager-total')).toHaveTextContent('共 3 条 · 第 1 / 1 页');
  } finally {
    restore();
  }
});

test('LB-7 数据范围：scoped 的列表上方写"数据范围：名下 · 列表和统计只算你能看的"；英文；不 scoped 的没有这一行；数据范围列显示中文名', async () => {
  stubApi({ [BASE]: () => json(page([row(1, { scope: 'TEAM' }), row(2, { scope: 'bogus' })])) });
  const r = show({ scoped: true });
  expect(await screen.findByTestId('scope-hint', {}, LONG)).toHaveTextContent('数据范围：名下 · 列表和统计只算你能看的');
  await screen.findByText('客户1', {}, LONG);
  expect(screen.getAllByTestId('scope-cell').map((x) => x.textContent)).toEqual(['本团队']);
  r.unmount();
  await i18n.changeLanguage('en');
  const r2 = show({ scoped: true }, { ...ME, dataScope: 'TEAM' });
  expect(await screen.findByTestId('scope-hint', {}, LONG)).toHaveTextContent('Data scope: My team · lists and totals only count what you can see');
  r2.unmount();
  show();
  await screen.findByText('客户1', {}, LONG);
  expect(screen.queryByTestId('scope-hint')).toBeNull();
});

test('英文：分页、空状态、批量确认和结果都是英文', async () => {
  await i18n.changeLanguage('en');
  stubApi({ [BASE]: () => json(page(rows(1, 2))) });
  show({ batch: [{ key: 'tag', label: 'Tag', run: async () => ({ ok: 1, failed: [{ id: 2, reason: 'closed' }] }) }] });
  await screen.findByText('客户1', {}, LONG);
  expect(total()).toBe('2 total · page 1 of 1');
  const user = setupUser();
  await user.click(within(screen.getByRole('table')).getAllByRole('checkbox')[0]);
  expect(screen.getByTestId('batch-bar')).toHaveTextContent('2 selected');
  await user.click(screen.getByTestId('batch-tag'));
  expect(await screen.findByTestId('batch-confirm', {}, LONG)).toHaveTextContent('Apply "Tag" to the 2 selected rows? Only rows ticked on this page are included.');
  await user.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Confirm' }));
  expect(await screen.findByTestId('batch-result', {}, LONG)).toHaveTextContent('1 succeeded, 1 failed');
});

test('连着换筛选：先发的请求后回来，不覆盖后发的结果', async () => {
  let release: (r: Response) => void = () => {};
  stubApi({ [BASE]: () => new Promise<Response>((ok) => { release = ok; }), [`${BASE}&status=A`]: () => json(page([row(5)])) });
  show();
  const user = setupUser();
  await user.click(await screen.findByRole('combobox', { name: '状态' }, LONG));
  await user.click(await screen.findByTitle('甲', {}, LONG));
  await screen.findByText('客户5', {}, LONG);
  await act(async () => {
    release(json(page([row(6)])));
    await new Promise((ok) => setTimeout(ok, 50));
  });
  expect(screen.queryByText('客户6')).toBeNull();
  expect(screen.getByText('客户5')).toBeInTheDocument();
});

test('B6-9 "前端显式发"：没选、选了"自定义"但两端都没填 → 发默认 span（只写一处 DEFAULT_SPAN = 30d）；自定义只填一端照发那一端；选了快捷项照发', () => {
  expect(DEFAULT_SPAN).toBe('30d');
  expect(explicitSpanParams({})).toEqual({ span: '30d' });
  expect(explicitSpanParams({ span: 'custom' })).toEqual({ span: '30d' });
  expect(explicitSpanParams({ span: 'custom', from: '', to: '' })).toEqual({ span: '30d' });
  expect(explicitSpanParams({ span: 'custom', from: '2026-12-01' })).toEqual({ from: '2026-12-01', to: undefined });
  expect(explicitSpanParams({ span: '7d' })).toEqual({ span: '7d' });
  expect(explicitSpanParams({}, 'all')).toEqual({ span: 'all' });
});
