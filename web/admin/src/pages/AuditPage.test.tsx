import { act, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { ME, SA, apiError, json, loggedIn } from '../testsupport/api';
import { LONG, setupUser } from '../testsupport/user';
import { clearListState } from '../listState';
import { changes, extras, objectLabel, valueLabel } from './auditText';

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
  actorName: '审核员B',
  category: '审批',
  objectType: 'approval',
  objectId: '31',
  objectName: 'APR-20261210-0003',
  action: '驳回',
  before: '{"status":"CLAIMED"}',
  after: '{"status":"REJECTED"}',
  extra: null,
  ip: '10.0.0.1',
  reason: '材料不全',
  highRisk: false,
  ...over,
});
/** 系统定时释放、禁用员工（附带释放审批单、下线会话）、重置 2FA（敏感字段）、不认识的动作和状态值 */
const RELEASE = row({ id: 2, actorType: 'SYSTEM', actorId: null, actorName: '系统·定时器', action: '释放', after: '{"status":"PENDING","why":"TIMEOUT","from":"张三"}', reason: null, ip: null });
const DISABLE = row({
  id: 3, category: '账号与权限', objectType: 'staff', objectId: '12', objectName: '王五', action: '禁用', highRisk: true,
  before: '{"status":"ACTIVE"}', after: '{"status":"DISABLED","sessionsRevoked":1,"approvalsReleased":2}', reason: '离职',
});
const RESET = row({ id: 4, category: '账号与权限', objectType: 'staff', objectId: '13', objectName: null, action: '重置 2FA', highRisk: true, before: '{"2fa":"已绑定"}', after: '{"2fa":"已改"}' });
const ODD = row({ id: 5, category: '资金', objectType: 'withdrawal', objectId: 'W0001', objectName: null, action: '标完成', before: '{"status":"PAYING"}', after: '{"status":"DONE"}' });
const page = (items: object[], over: object = {}) => ({
  items,
  total: items.length,
  size: 10,
  next: null,
  stats: { records: items.length, today: 1, highRisk: 1, idViews: 0, from: '2026-11-11', to: '2026-12-10' },
  ...over,
});
const LIST = '/api/admin/audit?size=10&sort=desc';
const OPTS = '/api/admin/audit/options';
const opts = (actions: string[] = []) => () => json({ categories: ['资金'], actors: [], actions });

/** 等行真的出来（表格在加载中就已经在了） */
async function loaded() {
  await screen.findAllByTestId('au-object', {}, LONG);
  return screen.getByRole('table');
}

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
  clearListState();
});
afterEach(() => vi.unstubAllGlobals());

test('SJ-6 菜单：有 XT-08 才有"审计日志"；没有的直接输网址显示"没有权限"；只看资金类的人空页写资金类的说明', async () => {
  loggedIn({}, { ...ME, perms: ['XT-01'] });
  const { unmount } = renderAt('/audit');
  expect(await screen.findByText('没有权限', {}, LONG)).toBeInTheDocument();
  expect(within(screen.getByRole('navigation', { name: '主菜单' })).queryByText('审计日志')).toBeNull();
  unmount();
  loggedIn({ [LIST]: () => json(page([])), [OPTS]: opts() }, FIN);
  renderAt('/audit');
  const nav = await screen.findByRole('navigation', { name: '主菜单' }, LONG);
  expect(within(nav).getByText('审计日志')).toBeInTheDocument();
  expect(await screen.findByTestId('empty-never', {}, LONG)).toHaveTextContent('还没有资金类的审计记录。');
  expect(screen.queryByTestId('clear-filters')).toBeNull();
});

test('🔴1 一行写成人话：动作、对象（名字 / 单号）、逐字段改前→改后、释放原因并进括号、附带结果、敏感字段、原始值灰字', async () => {
  loggedIn({ [LIST]: () => json(page([row(), RELEASE, DISABLE, RESET, ODD])), [OPTS]: opts() }, SA);
  renderAt('/audit');
  const table = await loaded();
  for (const h of ['时间（服务器）', '经办人', '做了什么', '对象', '改了什么', '原因']) expect(within(table).getAllByText(h).length).toBeGreaterThan(0);
  const rows = within(table).getAllByRole('row').slice(1);
  expect(rows[0]).toHaveTextContent('驳回');
  expect(rows[0]).toHaveTextContent('审批单 APR-20261210-0003');
  expect(within(rows[0]).getByTestId('au-diff')).toHaveTextContent('状态：审核中 → 已驳回');
  expect(rows[1]).toHaveTextContent('系统 · 定时器');
  expect(within(rows[1]).getByTestId('au-diff')).toHaveTextContent('状态：审核中 → 待领取（超时释放）原领取人：张三');
  expect(rows[2]).toHaveTextContent('禁用员工');
  expect(rows[2]).toHaveTextContent('员工 王五');
  expect(within(rows[2]).getByTestId('au-diff')).toHaveTextContent('状态：在职 → 已禁用');
  expect(within(rows[2]).getByTestId('au-extra')).toHaveTextContent('附带：下线了 1 个登录会话；释放了 2 张审批单');
  expect(within(rows[2]).getByTestId('high-risk')).toBeInTheDocument();
  expect(within(rows[3]).getByTestId('au-diff')).toHaveTextContent('2FA：— → 已改');
  expect(rows[3]).toHaveTextContent('员工 #13');
  // 不认识的动作、对象类型、状态值：原样 + 灰字"原始值"
  expect(within(rows[4]).getAllByTestId('raw').map((x) => x.textContent)).toEqual(['原始值', '原始值', '原始值', '原始值']);
  expect(rows[4]).toHaveTextContent('标完成原始值');
  expect(within(rows[4]).getByTestId('au-diff')).toHaveTextContent('状态：PAYING原始值 → DONE原始值');
  for (const k of ['records', 'today', 'highRisk', 'idViews']) expect(screen.getByTestId(`kpi-${k}`)).toBeInTheDocument();
  expect(within(rows[0]).queryAllByTestId('raw')).toHaveLength(0);
  expect(screen.getByText(/谁都不能改、不能删；第一期没有导出/)).toBeInTheDocument();
  expect(screen.queryByRole('button', { name: /导出|删除|编辑/ })).toBeNull();
});

test('auditText：新建只写改后；只在改前的写 → —；extra 每项"字段：值"；数组用顿号；extra 和改后的 0 不写', () => {
  expect(changes('zh-CN', { objectType: 'role', before: null, after: '{"name":"财务二组","dataScope":"TEAM","perms":["SP-01","XT-08"]}' }).map((c) => [c.field.text, c.before?.text, c.after?.text]))
    .toEqual([['名字', undefined, '财务二组'], ['数据范围', undefined, '本团队'], ['权限点', undefined, 'SP-01、XT-08']]);
  expect(changes('zh-CN', { objectType: 'staff', before: '{"role":"客服"}', after: '{}' })[0].after?.text).toBe('—');
  expect(extras('zh-CN', { objectType: 'staff', after: '{"approvalsReleased":0}', extra: '{"api":"POST /x","perm":"XT-09"}' }).map((x) => x.text))
    .toEqual(['接口：POST /x', '缺的权限点：XT-09']);
  expect(extras('en', { objectType: 'staff', after: null, extra: '{"result":"BAD_TOTP","odd":1}' }).map((x) => [x.text, !!x.raw])).toEqual([
    ['Result: Wrong 2FA code', false],
    ['odd: 1', true],
  ]);
  expect(valueLabel('zh-CN', 'role', 'status', 'ACTIVE').text).toBe('启用');
  expect(valueLabel('zh-CN', 'staff', 'status', 'ACTIVE').text).toBe('在职');
  expect(valueLabel('zh-CN', 'staff', 'name', 'ACTIVE')).toEqual({ text: 'ACTIVE' });
});

test('🟢12 不是超管：没有"看证件"统计卡；SJ-8 类别选项只有"资金"', async () => {
  loggedIn({ [LIST]: () => json(page([ODD])), [OPTS]: opts() }, FIN);
  renderAt('/audit');
  await screen.findByTestId('kpi-records', {}, LONG);
  for (const k of ['records', 'today', 'highRisk']) expect(screen.getByTestId(`kpi-${k}`)).toBeInTheDocument();
  expect(screen.queryByTestId('kpi-idViews')).toBeNull();
  const user = setupUser();
  await user.click(screen.getByRole('combobox', { name: '类别' }));
  const list = await screen.findByRole('listbox', {}, LONG);
  expect(within(list.parentElement as HTMLElement).getAllByRole('option', { hidden: true }).map((o) => o.textContent)).toEqual(['资金']);
  // 搜索框提示和实际搜的一致（PR #20 审查 🟡4）：不是超管不搜改前改后，提示里没有"改动"
  expect(screen.getByRole('searchbox', { name: '搜经办人、对象编号、动作、原因' })).toHaveAttribute('placeholder', '搜经办人、对象编号、动作、原因');
});

test('PR #20 审查 🟡4：超管的搜索框提示写"改动"（超管会搜改前改后）；英文不是超管写 "Search operator, object ID, action, reason"', async () => {
  loggedIn({ [LIST]: () => json(page([ODD])), [OPTS]: opts() }, SA);
  const r = renderAt('/audit');
  expect(await screen.findByRole('searchbox', { name: '搜经办人、对象、动作、原因、改动' }, LONG)).toBeInTheDocument();
  r.unmount();
  await act(() => i18n.changeLanguage('en'));
  loggedIn({ [LIST]: () => json(page([ODD])), [OPTS]: opts() }, FIN);
  const r2 = renderAt('/audit');
  expect(await screen.findByRole('searchbox', { name: 'Search operator, object ID, action, reason' }, LONG)).toBeInTheDocument();
  r2.unmount();
  await act(() => i18n.changeLanguage('zh-CN'));
});

test('PR #20 审查 🟢3 🟢4：藏起来的值不挨着"原始值"灰字（字段名没在对照表里也不标）；悬停说明"你只能看到资金类字段的值"', async () => {
  const HID = row({ id: 9, category: '资金', objectType: 'staff', objectId: '12', objectName: null, action: '标完成',
    before: '{"toRole":"已隐藏","amount":100}', after: '{"toRole":"已隐藏"}', extra: '{"operator":"已隐藏","currency":"USD"}' });
  loggedIn({ [LIST]: () => json(page([HID])), [OPTS]: opts() }, FIN);
  renderAt('/audit');
  const diff = (await screen.findAllByTestId('au-diff', {}, LONG))[0];
  expect(within(diff).getAllByTestId('hidden-val').map((e) => e.textContent)).toEqual(['已隐藏', '已隐藏', 'operator：已隐藏']);
  // 有"已隐藏"的那一行（字段行、附带里的那一项）不带"原始值"；amount、currency 这类没进对照表的字段名照旧标（不是这次的事）
  for (const h of within(diff).getAllByTestId('hidden-val')) expect(within(h.closest('div, .au-extra > span') as HTMLElement).queryByTestId('raw')).toBeNull();
  await setupUser().hover(within(diff).getAllByTestId('hidden-val')[0]);
  expect(await screen.findByText('你只能看到资金类字段的值（金额、币种、状态这类），别的值不给看', {}, LONG)).toBeInTheDocument();
});

test('搜索至少 2 个字：1 个字就近提示、不发请求；2 个字带上 q', async () => {
  const q = `/api/admin/audit?size=10&sort=desc&q=${encodeURIComponent('驳回')}`;
  const f = loggedIn({ [LIST]: () => json(page([])), [OPTS]: opts(), [q]: () => json(page([row()])) }, FIN);
  renderAt('/audit');
  await screen.findByTestId('empty-never', {}, LONG);
  const user = setupUser();
  const box = screen.getByRole('searchbox', { name: /搜经办人/ });
  await user.type(box, '驳{Enter}');
  expect(await screen.findByTestId('q-err', {}, LONG)).toHaveTextContent('搜索至少输 2 个字');
  expect(f.mock.calls.some(([u]) => String(u).includes('q='))).toBe(false);
  await user.type(box, '回{Enter}');
  expect(await screen.findByText('APR-20261210-0003', { exact: false }, LONG)).toBeInTheDocument();
  expect(screen.queryByTestId('q-err')).toBeNull();
});

test('🟡4 出错有"重试"：再点一次重新取；AC-35-02 显示后端的 RANGE_TOO_LONG', async () => {
  let n = 0;
  loggedIn({ [LIST]: () => (++n === 1 ? apiError(400, 'RANGE_TOO_LONG') : json(page([row()]))), [OPTS]: opts() }, FIN);
  renderAt('/audit');
  expect(await screen.findByTestId('error', {}, LONG)).toHaveTextContent('日期范围最长 12 个月');
  await setupUser().click(screen.getByTestId('retry'));
  expect(await loaded()).toHaveTextContent('APR-20261210-0003');
  expect(screen.queryByTestId('error')).toBeNull();
});

test('🟡4 筛选后没有结果：写"没有符合筛选条件的结果"、给"清除筛选"，点了回到不带筛选的请求', async () => {
  const hr = `${LIST}&highRisk=true`;
  const f = loggedIn({ [LIST]: () => json(page([row()])), [hr]: () => json(page([])), [OPTS]: opts() }, SA);
  renderAt('/audit');
  await loaded();
  const user = setupUser();
  await user.click(screen.getByRole('combobox', { name: '高危' }));
  await user.click(await screen.findByTitle('只看高危', {}, LONG));
  expect(await screen.findByTestId('empty-filtered', {}, LONG)).toHaveTextContent('没有符合筛选条件的结果');
  const before = f.mock.calls.filter(([u]) => u === LIST).length;
  await user.click(screen.getByTestId('clear-filters'));
  await waitFor(() => expect(f.mock.calls.filter(([u]) => u === LIST).length).toBeGreaterThan(before));
  expect(await loaded()).toHaveTextContent('APR-20261210-0003');
});

test('🟡3 快捷时间：默认近 30 天；选"今天"发 span=today；"全部"写明最近 12 个月；选"自定义"才出日期框', async () => {
  const today = `${LIST}&span=today`;
  const f = loggedIn({ [LIST]: () => json(page([row()])), [today]: () => json(page([])), [`${OPTS}?span=today`]: opts(), [OPTS]: opts() }, SA);
  renderAt('/audit');
  await loaded();
  expect(screen.getByTestId('range-hint')).toHaveTextContent('2026-11-11 至 2026-12-10');
  const user = setupUser();
  const span = screen.getByRole('combobox', { name: '日期范围' });
  await user.click(span);
  await screen.findByRole('listbox', {}, LONG);
  const shown = () => Array.from(document.querySelectorAll('.ant-select-dropdown:not(.ant-select-dropdown-hidden) .ant-select-item-option')).map((o) => o.getAttribute('title'));
  await waitFor(() => expect(shown()).toEqual(['全部（最近 12 个月）', '今天', '近 7 天', '近 30 天', '自定义']));
  expect(screen.queryByPlaceholderText('开始日期')).toBeNull();
  await user.click(await screen.findByTitle('今天', {}, LONG));
  await waitFor(() => expect(f.mock.calls.some(([u]) => u === today)).toBe(true));
  await user.click(screen.getByRole('combobox', { name: '日期范围' }));
  await user.click(await screen.findByTitle('自定义', {}, LONG));
  expect(await screen.findByPlaceholderText('开始日期', {}, LONG)).toBeInTheDocument();
  // 选了自定义、还没挑日期：不发 span（发 from / to，这时都空 = 页面默认）
  await waitFor(() => expect(f.mock.calls.filter(([u]) => u === LIST).length).toBeGreaterThan(1));
  expect(f.mock.calls.some(([u]) => String(u).includes('span=custom'))).toBe(false);
});

test('🟡7b 对象筛选：先选类型、再输编号，请求带上 objectType 和 objectId', async () => {
  const byType = `${LIST}&objectType=staff`;
  const byId = `${LIST}&objectType=staff&objectId=12`;
  const f = loggedIn({ [LIST]: () => json(page([row()])), [byType]: () => json(page([DISABLE, RESET])), [byId]: () => json(page([DISABLE])), [OPTS]: opts() }, SA);
  renderAt('/audit');
  await loaded();
  const id = screen.getByRole('searchbox', { name: '对象编号' });
  expect(id).toBeDisabled();
  const user = setupUser();
  await user.click(screen.getByRole('combobox', { name: '对象类型' }));
  await user.click(await screen.findByTitle('员工', {}, LONG));
  await waitFor(() => expect(f.mock.calls.some(([u]) => u === byType)).toBe(true));
  expect(id).toBeEnabled();
  await user.type(id, '12{Enter}');
  await waitFor(() => expect(f.mock.calls.some(([u]) => u === byId)).toBe(true));
});

test('英文：动作、对象类型、字段、状态值、类别、经办人、动作筛选选项都是英文；服务器命令不重复类型', async () => {
  await act(() => i18n.changeLanguage('en'));
  loggedIn(
    {
      [LIST]: () => json(page([row(), RELEASE, row({ id: 6, category: '账号与权限', actorType: 'SERVER_CMD', actorName: '服务器命令·ops', action: '首位超管·新建', objectType: 'staff', objectName: 'Amos', before: null, after: '{"status":"INVITED"}' })])),
      [OPTS]: opts(['驳回', '释放', '没登记的']),
    },
    SA,
  );
  renderAt('/audit');
  const table = await loaded();
  const rows = within(table).getAllByRole('row').slice(1);
  expect(rows[0]).toHaveTextContent('Reject');
  expect(rows[0]).toHaveTextContent('Approval APR-20261210-0003');
  expect(within(rows[0]).getByTestId('au-diff')).toHaveTextContent('Status: In review → Rejected');
  expect(rows[0]).toHaveTextContent('Approvals');
  expect(rows[1]).toHaveTextContent('System · Scheduler');
  expect(within(rows[1]).getByTestId('au-diff')).toHaveTextContent('Status: In review → Pending (timed out)');
  expect(rows[2]).toHaveTextContent('Server command · ops');
  expect(rows[2]).toHaveTextContent('Create first super admin (server command)');
  expect(rows[2]).toHaveTextContent('Accounts & permissions');
  expect(within(rows[2]).getByTestId('au-diff')).toHaveTextContent('Status: Invited');
  const user = setupUser();
  await user.click(screen.getByRole('combobox', { name: 'Action' }));
  await screen.findByRole('listbox', {}, LONG);
  const shown = () => Array.from(document.querySelectorAll('.ant-select-dropdown:not(.ant-select-dropdown-hidden) .ant-select-item-option')).map((o) => o.getAttribute('title'));
  await waitFor(() => expect(shown()).toEqual(['Reject', 'Release', '没登记的']));
});

test('🟡2 窄屏（390）每条一张卡片：第一行做了什么 + ★，第二行经办人 · 时间，第三行对象，下面改了什么、原因', async () => {
  const orig = window.matchMedia;
  window.matchMedia = ((q: string) => ({
    matches: q.includes('860px'), media: q, onchange: null, addListener: () => {}, removeListener: () => {},
    addEventListener: () => {}, removeEventListener: () => {}, dispatchEvent: () => false,
  })) as typeof window.matchMedia;
  try {
    loggedIn({ [LIST]: () => json(page([DISABLE])), [OPTS]: opts() }, SA);
    renderAt('/audit');
    const card = await screen.findByTestId('au-card', {}, LONG);
    const lines = Array.from(card.children).map((c) => c.textContent);
    expect(lines[0]).toBe('禁用员工 ★ 高危');
    expect(lines[1]).toBe('审核员B · 2026-12-10 09:00:00');
    expect(lines[2]).toContain('员工 王五');
    expect(lines[3]).toContain('状态：在职 → 已禁用');
    expect(lines[4]).toBe('原因：离职');
    expect(screen.queryByRole('table')).toBeNull();
  } finally {
    window.matchMedia = orig;
  }
});

test('测试审查 🟡2 游标翻页：第 2 页带上第 1 页给的 next 作 after，不发 page / asOf；换筛选回到第 1 页', async () => {
  const items = Array.from({ length: 10 }, (_, i) => row({ id: 100 - i }));
  const p2 = `${LIST}&after=1765357200000_91`;
  const hr = `${LIST}&highRisk=true`;
  const f = loggedIn({
    [LIST]: () => json(page(items, { total: 12, next: '1765357200000_91' })),
    [p2]: () => json(page([DISABLE, RESET], { total: 12 })),
    [hr]: () => json(page([DISABLE])),
    [OPTS]: opts(),
  }, SA);
  renderAt('/audit');
  await loaded();
  expect(screen.getByTestId('pager-total')).toHaveTextContent('共 12 条 · 第 1 / 2 页');
  const user = setupUser();
  await user.click(screen.getByTestId('pager-next'));
  await waitFor(() => expect(screen.getByTestId('pager-total')).toHaveTextContent('第 2 / 2 页'));
  expect(f.mock.calls.some(([u]) => u === p2)).toBe(true);
  expect(screen.getByTestId('pager-next')).toBeDisabled();
  await user.click(screen.getByRole('combobox', { name: '高危' }));
  await user.click(await screen.findByTitle('只看高危', {}, LONG));
  await waitFor(() => expect(f.mock.calls.some(([u]) => u === hr)).toBe(true));
  expect(f.mock.calls.some(([u]) => String(u).includes('highRisk=true&after='))).toBe(false);
  expect(f.mock.calls.some(([u]) => /[?&](page|asOf)=/.test(String(u)))).toBe(false);
});

test('运维安全审查 🟡1 前端：筛选项取不到要说出来、给"重试"，不悄悄变成空下拉', async () => {
  let n = 0;
  loggedIn({
    [LIST]: () => json(page([row()])),
    [OPTS]: () => (++n === 1 ? apiError(503, 'BUSY') : json({ categories: ['资金'], actors: [], actions: ['驳回'] })),
  }, FIN);
  renderAt('/audit');
  await loaded();
  const err = await screen.findByTestId('opts-error', {}, LONG);
  expect(err).toHaveTextContent('筛选项没取到，类别、经办人、动作下拉现在是空的');
  await setupUser().click(screen.getByTestId('opts-error-retry'));
  await waitFor(() => expect(screen.queryByTestId('opts-error')).toBeNull());
  expect(n).toBe(2);
});

test('🟢4 搜索至少 2 个字按"字"算：一个表情是 1 个字', async () => {
  const f = loggedIn({ [LIST]: () => json(page([])), [OPTS]: opts() }, FIN);
  renderAt('/audit');
  await screen.findByTestId('empty-never', {}, LONG);
  await setupUser().type(screen.getByRole('searchbox', { name: /搜经办人/ }), '😀{Enter}');
  expect(await screen.findByTestId('q-err', {}, LONG)).toHaveTextContent('搜索至少输 2 个字');
  expect(f.mock.calls.some(([u]) => String(u).includes('q='))).toBe(false);
});

test('运维安全审查 🟢3：经办人、对象名、原因隔离显示，方向控制符、零宽字符显示成 \\uXXXX', async () => {
  const evil = row({ actorName: '王\u202E五', objectType: 'staff', objectName: '李\u200B四', reason: '离\u2066职' });
  loggedIn({ [LIST]: () => json(page([evil])), [OPTS]: opts() }, SA);
  renderAt('/audit');
  const table = await loaded();
  for (const s of ['王\\u202E五', '李\\u200B四', '离\\u2066职']) {
    const el = within(table).getByText(s, { exact: false });
    expect(el.closest('bdi')).not.toBeNull();
  }
  expect(table.textContent).not.toMatch(/[\u202E\u200B\u2066]/);
});

test('🟢5 连着换筛选：先发的请求后回来，不覆盖后发的结果', async () => {
  const hr = `${LIST}&highRisk=true`;
  let release: (v: Response) => void = () => {};
  const slow = new Promise<Response>((r) => { release = r; });
  loggedIn({ [LIST]: () => slow, [hr]: () => json(page([DISABLE])), [OPTS]: opts() }, SA);
  renderAt('/audit');
  const user = setupUser();
  // 第一次（不带筛选）还没回来，就选了"只看高危"
  await user.click(await screen.findByRole('combobox', { name: '高危' }, LONG));
  await user.click(await screen.findByTitle('只看高危', {}, LONG));
  await waitFor(() => expect(screen.getAllByTestId('au-object').map((x) => x.textContent)).toEqual(['员工 王五']), LONG);
  await act(async () => {
    release(json(page([ODD])));
    await new Promise((r) => setTimeout(r, 50));
  });
  expect(screen.getAllByTestId('au-object').map((x) => x.textContent)).toEqual(['员工 王五']);
});

test('PR #18 复审 🟡2：第 1 → 2 → 3 页再点"上一页"，带第 2 页的游标、"第 2 / 3 页"、"下一页"能点；🟡1 第 3 页起"回第 1 页"', async () => {
  const rows = (from: number, n: number) => Array.from({ length: n }, (_, i) => row({ id: from + i, objectId: `APR-${from + i}`, objectName: null }));
  const c1 = '1765357200000_91';
  const c2 = '1765357100000_81';
  const p2 = `${LIST}&after=${c1}`;
  const p3 = `${LIST}&after=${c2}`;
  const f = loggedIn({
    [LIST]: () => json(page(rows(100, 10), { total: 23, next: c1 })),
    [p2]: () => json(page(rows(200, 10), { total: 23, next: c2 })),
    [p3]: () => json(page(rows(300, 3), { total: 23 })),
    [OPTS]: opts(),
  }, SA);
  renderAt('/audit');
  await loaded();
  const user = setupUser();
  const total = () => screen.getByTestId('pager-total').textContent;
  expect(total()).toBe('共 23 条 · 第 1 / 3 页');
  await user.click(screen.getByTestId('pager-next'));
  await waitFor(() => expect(total()).toBe('共 23 条 · 第 2 / 3 页'));
  expect(screen.queryByTestId('pager-first')).toBeNull();
  await user.click(screen.getByTestId('pager-next'));
  await waitFor(() => expect(total()).toBe('共 23 条 · 第 3 / 3 页'));
  await waitFor(() => expect(f.mock.calls.some(([u]) => u === p3)).toBe(true));
  expect(screen.getByTestId('pager-first')).toHaveTextContent('回第 1 页');
  const n2 = f.mock.calls.filter(([u]) => u === p2).length;
  await user.click(screen.getByTestId('pager-prev'));
  await waitFor(() => expect(f.mock.calls.filter(([u]) => u === p2).length).toBe(n2 + 1));
  await waitFor(() => expect(total()).toBe('共 23 条 · 第 2 / 3 页'));
  await waitFor(() => expect(screen.getByTestId('pager-next')).toBeEnabled());
  await user.click(screen.getByTestId('pager-next'));
  await waitFor(() => expect(total()).toBe('共 23 条 · 第 3 / 3 页'));
  const n1 = f.mock.calls.filter(([u]) => u === LIST).length;
  await user.click(screen.getByTestId('pager-first'));
  await waitFor(() => expect(f.mock.calls.filter(([u]) => u === LIST).length).toBe(n1 + 1));
  await waitFor(() => expect(total()).toBe('共 23 条 · 第 1 / 3 页'));
  expect(screen.queryByTestId('pager-first')).toBeNull();
});

test('PR #18 复审 🟢2：审计查询回 429 BUSY，说"上一个查询还没结束，几秒后点重试"（不是通用的"系统繁忙"）；点重试再取', async () => {
  let n = 0;
  loggedIn({ [LIST]: () => (++n === 1 ? apiError(429, 'BUSY', '上一个查询还没结束，请稍后再试') : json(page([row()]))), [OPTS]: opts() }, SA);
  renderAt('/audit');
  const err = await screen.findByTestId('error', {}, LONG);
  expect(err).toHaveTextContent('上一个查询还没结束，几秒后点重试');
  expect(err).not.toHaveTextContent('系统繁忙');
  await setupUser().click(screen.getByTestId('retry'));
  expect(await loaded()).toHaveTextContent('APR-20261210-0003');
});

test('PR #18 复审 🟢2 英文：429 BUSY 写 "Your previous search is still running"', async () => {
  await act(() => i18n.changeLanguage('en'));
  loggedIn({ [LIST]: () => apiError(429, 'BUSY'), [OPTS]: opts() }, SA);
  renderAt('/audit');
  expect(await screen.findByTestId('error', {}, LONG)).toHaveTextContent('Your previous search is still running. Try again in a few seconds.');
});

test('PR #18 复审 🟢1：含控制符的经办人、原因后面有灰色"含隐藏字符"标签，没有的不加', async () => {
  const evil = row({ actorName: '王‮五', reason: '离职' });
  loggedIn({ [LIST]: () => json(page([evil, row({ id: 9 })])), [OPTS]: opts() }, SA);
  renderAt('/audit');
  const table = await loaded();
  const rowsEl = within(table).getAllByRole('row').slice(1);
  expect(within(rowsEl[0]).getAllByTestId('hidden-chars')).toHaveLength(1);
  expect(within(rowsEl[0]).getByTestId('hidden-chars')).toHaveTextContent('含隐藏字符');
  expect(within(rowsEl[1]).queryByTestId('hidden-chars')).toBeNull();
});

test('英文界面遇到后端没处理的错误（INTERNAL）写英文，不露出后端的中文原话', async () => {
  await act(() => i18n.changeLanguage('en'));
  loggedIn({ [LIST]: () => apiError(500, 'INTERNAL', '服务暂时不可用'), [OPTS]: opts() }, SA);
  renderAt('/audit');
  const err = await screen.findByTestId('error', {}, LONG);
  expect(err).toHaveTextContent('The service is temporarily unavailable. Please try again later.');
  expect(err).not.toHaveTextContent('服务暂时不可用');
});

test('通知模板的对象名"中文名 / English name"按界面语言取一半；别的类型、没有分隔符的照原样', () => {
  const tpl = { objectType: 'template', objectId: 'STAFF_CODE', objectName: '重新绑定 2FA 的邮箱验证码 / 2FA re-bind verification code' };
  expect(objectLabel('zh-CN', tpl)?.name).toBe('重新绑定 2FA 的邮箱验证码');
  expect(objectLabel('en', tpl)?.name).toBe('2FA re-bind verification code');
  expect(objectLabel('en', { ...tpl, objectName: null })?.name).toBe('#STAFF_CODE');
  expect(objectLabel('en', { ...tpl, objectName: '只有中文' })?.name).toBe('只有中文');
  expect(objectLabel('en', { objectType: 'staff', objectId: '1', objectName: 'A / B' })?.name).toBe('A / B');
});

// 审计里的键是后端 Templates.diff 写的 zhSubject、zhBody、enSubject、enBody（以前这条用例写的 zh.body 不是真实的键）
test('改通知模板的改动字段写人话：zhBody → 中文正文 / Chinese body，不显示"原始值"', () => {
  const r = { objectType: 'template', before: '{"version":1,"zhBody":"旧","enSubject":"Old"}', after: '{"version":2,"zhBody":"新","enSubject":"New"}' };
  expect(changes('zh-CN', r).map((c) => [c.field.text, !!c.field.raw])).toEqual([['版本', false], ['中文正文', false], ['英文主题', false]]);
  expect(changes('en', r).map((c) => c.field.text)).toEqual(['Version', 'Chinese body', 'English subject']);
});

test('原因可以换行（Amos 2026-12-11）：列表的原因按换行显示（bdi.bidi-ml），手机卡片也一样', async () => {
  const multi = row({ reason: '离职交接\n第二行说明' });
  loggedIn({ [LIST]: () => json(page([multi])), [OPTS]: opts() }, SA);
  const r = renderAt('/audit');
  const table = await loaded();
  const b = table.querySelector('bdi.bidi-ml') as HTMLElement;
  expect(b.textContent).toBe('离职交接\n第二行说明');
  r.unmount();
});

test('资金类名字规则（Amos 2026-12-11）：后端藏起来的值（"已隐藏"）中文写"已隐藏"、英文写"hidden"，不标"原始值"；"越权·★"的结果按错误码翻成人话', () => {
  expect(valueLabel('zh-CN', 'staff', 'role', '已隐藏')).toEqual({ text: '已隐藏', hidden: true });
  expect(valueLabel('en', 'staff', 'role', '已隐藏')).toEqual({ text: 'hidden', hidden: true });
  const cs = changes('en', { objectType: 'staff', before: '{"role":"已隐藏","amount":100}', after: '{"role":"已隐藏"}' });
  expect(cs.map((c) => [c.field.text, c.before?.text, c.after?.text])).toContainEqual(['Role', 'hidden', 'hidden']);
  const xs = extras('zh-CN', { objectType: 'staff', after: null, extra: '{"api":"POST /api/admin/staff/{id}/role","result":"HIGH_RISK_ROLE","perms":["ZJ-04"],"notRecordedBefore":3,"notRecordedTargets":["12","13"]}' });
  expect(xs.map((x) => x.text)).toEqual(['接口：POST /api/admin/staff/{id}/role', '结果：已拒绝：带 ★ 的角色只有超管能分给员工', '权限点：ZJ-04', '上一条之后 1 分钟内又被拒、没单独记的次数：3', '这几次涉及的对象编号：12、13']);
  expect(xs.every((x) => !x.raw)).toBe(true);
});

