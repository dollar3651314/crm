import { act, render, screen, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { ME, SA, apiError, json, loggedIn } from '../testsupport/api';
import { LONG, setupUser } from '../testsupport/user';
import { clearListState } from '../listState';

vi.setConfig({ testTimeout: 20_000 });

function renderAt(path: string) {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <Providers>
        <App />
      </Providers>
    </MemoryRouter>,
  );
}

const FIN = { ...ME, name: '财务F', perms: ['XT-08'] };
const row = (over: object = {}) => ({
  id: 1,
  at: '2026-12-10 09:00:00',
  actorType: 'STAFF',
  actorId: 7,
  actorName: '财务F',
  category: '资金',
  objectType: 'withdrawal',
  objectId: 'W0001',
  action: '标完成',
  before: '{"status":"PAYING"}',
  after: '{"status":"DONE"}',
  extra: null,
  ip: '10.0.0.1',
  reason: '已核对',
  highRisk: false,
  ...over,
});
const page = (items: object[], over: object = {}) => ({
  items,
  total: items.length,
  page: 1,
  size: 10,
  asOf: 50,
  stats: { records: items.length, today: 1, highRisk: 1, idViews: 0, from: '2026-11-11', to: '2026-12-10' },
  ...over,
});
const LIST = '/api/admin/audit?page=1&size=10&sort=desc';
const OPTS = '/api/admin/audit/options';

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
  clearListState();
});
afterEach(() => vi.unstubAllGlobals());

test('SJ-6 菜单：有 XT-08 才有"审计日志"；没有的直接输网址显示"没有权限"', async () => {
  loggedIn({}, { ...ME, perms: ['XT-01'] });
  const { unmount } = renderAt('/audit');
  expect(await screen.findByText('没有权限', {}, LONG)).toBeInTheDocument();
  expect(within(screen.getByRole('navigation', { name: '主菜单' })).queryByText('审计日志')).toBeNull();
  unmount();
  loggedIn({ [LIST]: () => json(page([])), [OPTS]: () => json({ categories: ['资金'], actors: [], actions: [] }) }, FIN);
  renderAt('/audit');
  const nav = await screen.findByRole('navigation', { name: '主菜单' }, LONG);
  expect(within(nav).getByText('审计日志')).toBeInTheDocument();
  expect(await screen.findByText('这段时间没有记录', {}, LONG)).toBeInTheDocument();
});

test('列表：统计卡 4 个；列 时间 / 经办人 / 类别 / 做了什么 / 改前→改后 / 原因；高危打 ★；只读说明；没有改、删、导出按钮', async () => {
  loggedIn(
    {
      [LIST]: () => json(page([row(), row({ id: 2, actorType: 'SYSTEM', actorId: null, actorName: '系统', highRisk: true, action: '★ 解冻', before: null, after: null, reason: null })])),
      [OPTS]: () => json({ categories: ['资金'], actors: [], actions: [] }),
    },
    FIN,
  );
  renderAt('/audit');
  const table = await screen.findByRole('table', {}, LONG);
  for (const h of ['时间（服务器）', '经办人', '类别', '做了什么', '改前 → 改后', '原因']) expect(within(table).getAllByText(h).length).toBeGreaterThan(0);
  for (const k of ['records', 'today', 'highRisk', 'idViews']) expect(screen.getByTestId(`kpi-${k}`)).toBeInTheDocument();
  expect(within(table).getByText('{"status":"PAYING"} → {"status":"DONE"}')).toBeInTheDocument();
  expect(within(table).getAllByText('系统').length).toBeGreaterThan(0);
  expect(within(table).queryByText('系统 · 系统')).toBeNull();
  expect(within(table).getAllByTestId('high-risk')).toHaveLength(1);
  expect(screen.getByText(/谁都不能改、不能删；第一期没有导出/)).toBeInTheDocument();
  expect(screen.queryByRole('button', { name: /导出|删除|编辑/ })).toBeNull();
});

test('SJ-8 不是超管：类别选项只有"资金"（后端给什么显示什么，数据范围由后端强制）', async () => {
  loggedIn({ [LIST]: () => json(page([])), [OPTS]: () => json({ categories: ['资金'], actors: [], actions: [] }) }, FIN);
  renderAt('/audit');
  await screen.findByText('这段时间没有记录', {}, LONG);
  const user = setupUser();
  await user.click(screen.getByRole('combobox', { name: '类别' }));
  const list = await screen.findByRole('listbox', {}, LONG);
  const opts = within(list.parentElement as HTMLElement).getAllByRole('option', { hidden: true }).map((o) => o.textContent);
  expect(opts).toEqual(['资金']);
});

test('搜索至少 2 个字：1 个字就近提示、不发请求；2 个字带上 q', async () => {
  const q = `/api/admin/audit?page=1&size=10&sort=desc&q=${encodeURIComponent('标完')}`;
  const f = loggedIn({ [LIST]: () => json(page([])), [OPTS]: () => json({ categories: ['资金'], actors: [], actions: [] }), [q]: () => json(page([row()])) }, FIN);
  renderAt('/audit');
  await screen.findByText('这段时间没有记录', {}, LONG);
  const user = setupUser();
  const box = screen.getByRole('searchbox', { name: /搜经办人/ });
  await user.type(box, '标{Enter}');
  expect(await screen.findByTestId('q-err', {}, LONG)).toHaveTextContent('搜索至少输 2 个字');
  expect(f.mock.calls.some(([u]) => String(u).includes('q='))).toBe(false);
  await user.type(box, '完{Enter}');
  expect(await screen.findByText('标完成', {}, LONG)).toBeInTheDocument();
  expect(screen.queryByTestId('q-err')).toBeNull();
});

test('AC-35-02 日期超过 12 个月：显示后端的 RANGE_TOO_LONG', async () => {
  loggedIn({ [LIST]: () => apiError(400, 'RANGE_TOO_LONG'), [OPTS]: () => json({ categories: ['资金'], actors: [], actions: [] }) }, FIN);
  renderAt('/audit');
  expect(await screen.findByTestId('error', {}, LONG)).toHaveTextContent('日期范围最长 12 个月');
});

test('英文：类别、经办人类型用英文；库里没有对应英文的类别原样显示', async () => {
  await act(() => i18n.changeLanguage('en'));
  loggedIn(
    {
      [LIST]: () => json(page([row(), row({ id: 2, category: '账号与权限', actorType: 'SERVER_CMD', actorName: '服务器命令·ops' }), row({ id: 3, category: '新类别' })])),
      [OPTS]: () => json({ categories: ['资金'], actors: [], actions: [] }),
    },
    SA,
  );
  renderAt('/audit');
  const table = await screen.findByRole('table', {}, LONG);
  expect(within(table).getAllByText('Funds').length).toBe(1);
  expect(within(table).getByText('Accounts & permissions')).toBeInTheDocument();
  expect(within(table).getByText('Server command · ops')).toBeInTheDocument();
  expect(within(table).getByText('新类别')).toBeInTheDocument();
});
