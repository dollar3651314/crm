import { render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter, useLocation } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { ME, apiError, bodyOf, json, loggedIn, type Handler } from '../testsupport/api';
import { LONG, setupUser } from '../testsupport/user';
import { clearListState } from '../listState';
import { parseTiers, type MtOverview, type SyncRun } from './MtPage';

// 后台 MT5 页面（第 2 批 B2-7）：标签按权限点、同步状态条、提醒处理、变更记录里的手动同步、开户单 / 改杠杆单人工核对、账户类型
vi.setConfig({ testTimeout: 20_000 });

function Where() {
  const { pathname, search } = useLocation();
  return <output data-testid="where">{pathname + search}</output>;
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
const where = () => screen.getByTestId('where').textContent;

/** 运营：看 MT5、立即同步、处理提醒 */
const OP = { ...ME, name: '运营甲', perms: ['MT-01', 'MT-02', 'MT-03'] };
const SA_ME = { ...ME, staffId: 1, name: 'SA1', superAdmin: true };
/** 客服：看开户单 / 改杠杆单、人工核对（没有 MT-01） */
const CS = { ...ME, name: '客服乙', perms: ['SP-01', 'SP-03', 'SP-04', 'SP-09'] };

const run = (over: Partial<SyncRun> = {}): SyncRun => ({
  id: 9, trigger: 'SCHEDULE', startedAt: '2026-12-16T08:00:00', finishedAt: '2026-12-16T08:00:05', accounts: 3, groups: 2, symbols: 5, changes: 1, result: 'OK', error: null, ...over,
});
const overview = (last: SyncRun | null, over: Partial<MtOverview> = {}): MtOverview => ({ accounts: 3, groups: 2, symbols: 5, openHigh: 1, openMedium: 2, overdue: 1, lastSync: last, ...over });
const page = (items: object[], over: object = {}) => ({ items, total: items.length, size: 10, next: null, stats: {}, ...over });
const OVERVIEW = '/api/admin/mt/overview';

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
  clearListState();
});
afterEach(() => vi.unstubAllGlobals());

test('标签按权限点：客服（没有 MT-01）主菜单没有 MT5（原型：客服不进 MT5 菜单，从待办进）；进 /mt5 转到开户单，只看得到开户单、改杠杆单，不取概览；直接输账号标签、不存在的标签显示"没有权限"；运营的标签按原型有产品组、没有账户类型', async () => {
  const f = loggedIn({ '/api/admin/mt/open/orders?size=10': () => json(page([], { stats: { paused: false, connected: true, manual: 0, unknown: 0 } })) }, CS);
  const { unmount } = renderAt('/mt5');
  await waitFor(() => expect(where()).toBe('/mt5/open'), LONG);
  const tabs = await screen.findByTestId('mt-tabs', {}, LONG);
  expect(within(tabs).getAllByRole('tab').map((a) => a.textContent)).toEqual(['开户单', '改杠杆单']);
  expect(within(tabs).getByRole('tab', { name: '开户单' })).toHaveAttribute('aria-selected', 'true');
  expect(within(screen.getByRole('navigation', { name: '主菜单' })).queryByRole('link', { name: 'MT5 基础信息' })).toBeNull();
  // 客服没有 MT-02：没有"立即同步"；没有 MT-01：没有同步状态条、不取概览
  expect(screen.queryByTestId('mt-sync')).toBeNull();
  expect(screen.queryByTestId('mt-sync-bar')).toBeNull();
  expect(f.mock.calls.some(([u]) => u === OVERVIEW)).toBe(false);
  unmount();
  for (const path of ['/mt5/accounts', '/mt5/nope']) {
    const r = renderAt(path);
    expect(await screen.findByText('没有权限', {}, LONG), path).toBeInTheDocument();
    r.unmount();
  }
  // 运营：概览 + 8 个看 MT5 的标签，没有开户单、改杠杆单（没有 SP-01、SP-03）
  loggedIn({ [OVERVIEW]: () => json(overview(run())) }, OP);
  renderAt('/mt5');
  const t2 = await screen.findByTestId('mt-tabs', {}, LONG);
  expect(within(t2).getAllByRole('tab').map((a) => a.textContent?.replace(/\d+$/, ''))).toEqual(['概览', '账号', '同步记录', '提醒', '变更记录', '用户组', '产品组', '产品']);
  expect(within(screen.getByRole('navigation', { name: '主菜单' })).getByRole('link', { name: 'MT5 基础信息' })).toBeInTheDocument();
  // 没有 XT-04：没有"提醒邮箱"入口
  expect(screen.queryByTestId('mt-mail-link')).toBeNull();
  expect(await screen.findByTestId('kpi-accounts', {}, LONG)).toHaveTextContent('3');
  expect(screen.getByTestId('kpi-open')).toHaveTextContent('高级 1 · 中级 2');
  expect(within(t2).getByRole('tab', { name: /提醒/ })).toHaveTextContent('提醒3');
});

test('AC-08-04 R-08-03 同步失败：整个后台顶部出红条（在别的页面也看得到），写失败时间、原因和"下一轮会再试"；MT5 页状态条不再重复红条；下一轮成功后红条消失；没有 MT-01 不取概览、不显示', async () => {
  let failed = true;
  loggedIn({
    [OVERVIEW]: () => json(overview(failed ? run({ result: 'FAILED', error: 'MT5 连不上（超时）', finishedAt: '2026-12-16T08:15:30' }) : run())),
    '/api/admin/mt/sync': () => {
      failed = false;
      return json(run({ id: 10, trigger: 'MANUAL' }));
    },
  }, OP);
  const { unmount } = renderAt('/mt5');
  const bar = await screen.findByTestId('mt-sync-failed', {}, LONG);
  expect(bar).toHaveTextContent('MT5 同步失败（2026-12-16 08:15:30）');
  expect(bar).toHaveTextContent('原因：MT5 连不上（超时）。镜像没有改动，下一轮会自动再试');
  expect(within(bar).getByRole('link', { name: '看同步记录' })).toHaveAttribute('href', '/mt5/sync');
  expect(await screen.findByTestId('mt-sync-bar', {}, LONG)).toHaveTextContent('上次同步：2026-12-16 08:15:30 失败（原因见页面顶部红条）');
  expect(screen.getAllByTestId('mt-sync-failed')).toHaveLength(1);
  // 下一轮（这里是点"立即同步"）成功：红条消失
  await setupUser().click(screen.getByTestId('mt-sync'));
  await waitFor(() => expect(screen.queryByTestId('mt-sync-failed')).toBeNull(), LONG);
  unmount();
  // 别的页面（客户列表）顶部也有
  failed = true;
  const r = renderAt('/customers');
  expect(await screen.findByTestId('mt-sync-failed', {}, LONG)).toHaveTextContent('MT5 同步失败');
  r.unmount();
  loggedIn({}, CS);
  renderAt('/mt5/open');
  await screen.findByTestId('mt-tabs', {}, LONG);
  expect(screen.queryByTestId('mt-sync-failed')).toBeNull();
});

test('R-08-11 立即同步：POST /api/admin/mt/sync；跑的时候按钮置灰写"同步中…"，跑完恢复、状态条写上次成功', async () => {
  let state: 'OK' | 'RUNNING' | 'DONE' = 'OK';
  const f = loggedIn({
    [OVERVIEW]: () => {
      if (state === 'RUNNING') return json(overview(run({ id: 10, trigger: 'MANUAL', result: 'RUNNING', finishedAt: null })));
      if (state === 'DONE') return json(overview(run({ id: 10, trigger: 'MANUAL', startedAt: '2026-12-16T09:00:00', finishedAt: '2026-12-16T09:00:04' })));
      return json(overview(run()));
    },
    '/api/admin/mt/sync': () => {
      state = 'RUNNING';
      return json({ run: 10, result: 'RUNNING' });
    },
  }, OP);
  renderAt('/mt5');
  const bar = await screen.findByTestId('mt-sync-bar', {}, LONG);
  expect(bar).toHaveTextContent('上次同步：2026-12-16 08:00:05 成功');
  const btn = screen.getByTestId('mt-sync');
  expect(btn).toBeEnabled();
  const user = setupUser();
  await user.click(btn);
  await waitFor(() => expect(screen.getByTestId('mt-sync')).toBeDisabled(), LONG);
  expect(screen.getByTestId('mt-sync')).toHaveTextContent('同步中…');
  expect(bodyOf(f, '/api/admin/mt/sync')).toEqual([{}]);
  state = 'DONE';
  await waitFor(() => expect(screen.getByTestId('mt-sync')).toBeEnabled(), LONG);
  expect(screen.getByTestId('mt-sync-bar')).toHaveTextContent('上次同步：2026-12-16 09:00:04 成功 · 手动同步');
});

test('立即同步时上一次还没跑完（SYNC_RUNNING）：提示、不报成功', async () => {
  loggedIn({
    [OVERVIEW]: () => json(overview(run())),
    '/api/admin/mt/sync': () => json({ code: 'SYNC_RUNNING', message: 'x', traceId: 't' }, 409),
  }, OP);
  renderAt('/mt5');
  const user = setupUser();
  await user.click(await screen.findByTestId('mt-sync', {}, LONG));
  expect(await screen.findByTestId('mt-sync-msg', {}, LONG)).toBeInTheDocument();
});

const alert = (id: number, over: object = {}) => ({
  id, level: 'HIGH', category: 'SYMBOL', titleZh: `产品 EURUSD 合约大小变了 ${id}`, titleEn: `EURUSD contract size changed ${id}`, bodyZh: '100000 → 10000', bodyEn: '100000 → 10000',
  status: 'OPEN', createdAt: '2026-12-14T08:00:00', ackAt: null, overdue: true, ...over,
});

test('提醒：超 24 小时的标红；统计卡高级 / 超时数；点"标已处理"发 POST ack、提示、重取；没有 MT-03 不显示按钮', async () => {
  let acked = false;
  const LIST = '/api/admin/mt/alerts?size=10&span=30d&status=OPEN';
  const f = loggedIn({
    [OVERVIEW]: () => json(overview(run())),
    [LIST]: () => json(acked ? page([alert(6, { overdue: false, level: 'MEDIUM' })], { stats: { high: 0, overdue: 0 } }) : page([alert(5), alert(6, { overdue: false, level: 'MEDIUM' })], { stats: { high: 1, overdue: 1 } })),
    '/api/admin/mt/alerts/5/ack': () => {
      acked = true;
      return json({ ok: true });
    },
  }, OP);
  const { unmount } = renderAt('/mt5/alerts');
  const table = await screen.findByRole('table', {}, LONG);
  await within(table).findByText('产品 EURUSD 合约大小变了 5', {}, LONG);
  expect(within(table).getByTestId('overdue-5')).toHaveTextContent('2026-12-14 08:00:00 · 超 24 小时');
  expect(within(table).getByTestId('overdue-5')).toHaveClass('red');
  expect(within(table).queryByTestId('overdue-6')).toBeNull();
  expect(screen.getByTestId('kpi-total')).toHaveTextContent('2');
  expect(screen.getByTestId('kpi-high')).toHaveTextContent('1');
  expect(screen.getByTestId('kpi-overdue')).toHaveTextContent('1');
  const user = setupUser();
  await user.click(within(table).getByTestId('ack-5'));
  expect(await screen.findByTestId('done', {}, LONG)).toHaveTextContent('已标已处理：产品 EURUSD 合约大小变了 5');
  expect(bodyOf(f, '/api/admin/mt/alerts/5/ack')).toEqual([{}]);
  await waitFor(() => expect(screen.queryByText('产品 EURUSD 合约大小变了 5')).toBeNull(), LONG);
  unmount();
  loggedIn({ [OVERVIEW]: () => json(overview(run())), [LIST]: () => json(page([alert(5)])) }, { ...OP, perms: ['MT-01'] });
  renderAt('/mt5/alerts');
  await screen.findByText('产品 EURUSD 合约大小变了 5', {}, LONG);
  expect(screen.queryByTestId('ack-5')).toBeNull();
});

test('变更记录：手动同步那一行写"手动同步 · 谁 · 结果"，字段变更写"字段：前值 → 后值"；按登录号筛发 login=', async () => {
  const chg = (id: number, over: object) => ({ id, kind: 'LEVERAGE', login: 5100231, field: 'leverage', before: '100', after: '500', source: 'MT5', orderRef: null, severity: 'MEDIUM', status: 'OPEN', at: '2026-12-16T08:00:00', by: null, ...over });
  loggedIn({
    [OVERVIEW]: () => json(overview(run())),
    '/api/admin/mt/changes?size=20&span=30d': () => json(page([chg(2, { kind: 'SYNC', login: null, field: 'manual', before: null, after: 'OK', source: 'CRM', orderRef: 'RUN#10', severity: 'LOW', status: 'ACK', by: '运营甲' }), chg(1, {})])),
    '/api/admin/mt/changes?size=20&span=30d&login=5100231': () => json(page([chg(1, {})])),
  }, OP);
  renderAt('/mt5/changes');
  const table = await screen.findByRole('table', {}, LONG);
  expect(await within(table).findByTestId('chg-2', {}, LONG)).toHaveTextContent('手动同步 · 运营甲 · 成功');
  expect(within(table).getByTestId('chg-1')).toHaveTextContent('杠杆：100 → 500');
  expect(within(table).getByText('RUN#10')).toBeInTheDocument();
  const user = setupUser();
  await user.type(screen.getByTestId('chg-login'), '5100231{Enter}');
  await waitFor(() => expect(within(screen.getByRole('table')).queryByTestId('chg-2')).toBeNull(), LONG);
  expect(within(screen.getByRole('table')).getByTestId('chg-1')).toBeInTheDocument();
});

const openOrder = (id: number, over: object = {}) => ({
  id, orderNo: `MO-${id}`, customerId: 7, customerNo: 'KH-20261216-0007', customerName: '客户七', group: 'real\\standard', type: 'STD', leverage: 100,
  status: 'MANUAL', login: 5100231, retcode: null, error: 'MT5 超时', createdAt: '2026-12-16T08:00:00', sentAt: null, finishedAt: null, ...over,
});

test('AC-03-01 客服从待办进 /mt5/open?status=MANUAL：带 status=MANUAL 取单；标已开户要写原因、勾确认，发 POST manual {status: DONE, reason}；已完成的单不给按钮；没有 XT-05 只看开户状态、没有去应急开关的入口', async () => {
  let marked = false;
  const LIST = '/api/admin/mt/open/orders?size=10&status=MANUAL';
  const f = loggedIn({
    [LIST]: () => json(marked ? page([], { stats: { paused: false, connected: true, manual: 0, unknown: 0 } }) : page([openOrder(11), openOrder(12, { status: 'DONE' })], { stats: { paused: false, connected: true, manual: 1, unknown: 0 } })),
    '/api/admin/mt/open/orders/11/manual': () => {
      marked = true;
      return json({ status: 'DONE' });
    },
  }, CS);
  renderAt('/mt5/open?status=MANUAL');
  const table = await screen.findByRole('table', {}, LONG);
  await within(table).findByText('MO-11', {}, LONG);
  expect(screen.getByTestId('kpi-manual')).toHaveTextContent('1');
  expect(within(table).queryByTestId('done-12')).toBeNull();
  // 客服没有 XT-05：看得到开户正常 / 已暂停，没有去 设置 › 应急开关 的入口
  expect(screen.getByTestId('open-pause')).toHaveTextContent('开户正常');
  expect(screen.queryByTestId('open-pause-link')).toBeNull();
  const user = setupUser();
  await user.click(within(table).getByTestId('done-11'));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  expect(dialog).toHaveTextContent('标已开户 · MO-11');
  expect(dialog).toHaveTextContent('确认 MT5 后台查得到登录号 5100231？');
  await user.click(within(dialog).getByRole('button', { name: '标已开户' }));
  expect(await within(dialog).findByText('原因必填', {}, LONG)).toBeInTheDocument();
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), 'MT5 后台查到 5100231');
  await user.click(within(dialog).getByRole('button', { name: '标已开户' }));
  expect(await within(dialog).findByText('请先勾选二次确认', {}, LONG)).toBeInTheDocument();
  expect(bodyOf(f, '/api/admin/mt/open/orders/11/manual')).toEqual([]);
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '标已开户' }));
  expect(await screen.findByTestId('done', {}, LONG)).toHaveTextContent('MO-11：已标已开户');
  expect(bodyOf(f, '/api/admin/mt/open/orders/11/manual')).toEqual([{ status: 'DONE', reason: 'MT5 后台查到 5100231' }]);
  await waitFor(() => expect(screen.queryByText('MO-11')).toBeNull(), LONG);
});

test('开户单"查 MT5"：只查不重发，查不到时写还是什么状态；有 XT-05 时开户状态旁是去 设置 › 应急开关 的链接（暂停开户挪到设置，开户单上没有暂停按钮）', async () => {
  const LIST = '/api/admin/mt/open/orders?size=10';
  const f = loggedIn({
    [LIST]: () => json(page([openOrder(11, { status: 'UNKNOWN' })], { stats: { paused: true, connected: true, manual: 0, unknown: 1 } })),
    '/api/admin/mt/open/orders/11/check': () => json({ status: 'UNKNOWN', changed: false }),
  }, { ...CS, perms: [...CS.perms, 'XT-05'] });
  renderAt('/mt5/open');
  const table = await screen.findByRole('table', {}, LONG);
  const user = setupUser();
  await user.click(await within(table).findByTestId('check-11', {}, LONG));
  expect(await screen.findByTestId('done', {}, LONG)).toHaveTextContent('MO-11：MT5 里还没查到，状态仍是"状态不明"');
  expect(bodyOf(f, '/api/admin/mt/open/orders/11/check')).toEqual([{}]);
  expect(screen.getByTestId('open-pause')).toHaveTextContent('开户已暂停');
  expect(screen.getByTestId('open-pause-link')).toHaveAttribute('href', '/settings/switches');
  expect(screen.queryByTestId('open-pause-btn')).toBeNull();
});

test('AC-01-06 AC-04-03 设置 › 应急开关（XT-05）：关注册要写原因、勾确认，发 {paused: true, reason}，行里写访客看到的原因；关开户发 {paused: true, reason}；打开发 {paused: false, reason}；入金一行关/开发 {enabled, reason}，关后行里写入金原因；划转 / 互转一行（恢复后是关的）打开发 {enabled: true, reason}；没有 XT-05 显示没有权限', async () => {
  const st = { register: { paused: false, reason: '' }, open: { paused: false }, deposit: { enabled: true, reason: '', chains: ['TRC20', 'ERC20', 'BSC'] }, withdraw: { enabled: true, min: 10, maxPerTx: 50000, maxPerDay: 100000, makeupHoldHours: 24, ratePerMinute: 3 }, transfer: { enabled: false } };
  const f = loggedIn({
    '/api/admin/register/switch': (init) => {
      if (init?.method === 'POST') {
        const b = JSON.parse(String(init.body)) as { paused: boolean; reason: string };
        st.register = { paused: b.paused, reason: b.paused ? b.reason : '' };
      }
      return json(st.register);
    },
    '/api/admin/mt/open/pause': (init) => {
      if (init?.method === 'POST') st.open = { paused: (JSON.parse(String(init.body)) as { paused: boolean }).paused };
      return json(st.open);
    },
    '/api/admin/settings/deposit': (init) => {
      if (init?.method === 'PUT') {
        const b = JSON.parse(String(init.body)) as { enabled: boolean; reason: string };
        st.deposit = { ...st.deposit, enabled: b.enabled, reason: b.enabled ? '' : b.reason };
      }
      return json(st.deposit);
    },
    '/api/admin/settings/withdraw': (init) => {
      if (init?.method === 'PUT') {
        const b = JSON.parse(String(init.body)) as { enabled: boolean; reason: string };
        st.withdraw = { ...st.withdraw, enabled: b.enabled };
      }
      return json(st.withdraw);
    },
    // 第七批验收插队：划转 / 互转开关（恢复数据后被写成关）
    '/api/admin/settings/transfer': (init) => {
      if (init?.method === 'PUT') st.transfer = { enabled: (JSON.parse(String(init.body)) as { enabled: boolean }).enabled };
      return json(st.transfer);
    },
  }, { ...ME, perms: ['XT-05'] });
  const { unmount } = renderAt('/settings');
  await waitFor(() => expect(where()).toBe('/settings/switches'), LONG);
  const reg = await screen.findByTestId('sw-register', {}, LONG);
  expect(reg).toHaveTextContent('注册（含自然流量注册）');
  expect(reg).toHaveTextContent('开');
  expect(screen.getByRole('tab', { name: '应急开关' })).toHaveAttribute('aria-selected', 'true');
  // B3-1：入金是这一页的第三行（注册、开户之后），显示"开"
  const dep = await screen.findByTestId('sw-deposit', {}, LONG);
  expect(dep).toHaveTextContent('入金');
  expect(dep).toHaveTextContent('开');
  const user = setupUser();
  await user.click(screen.getByTestId('sw-register-btn'));
  let dialog = await screen.findByRole('dialog', {}, LONG);
  expect(dialog).toHaveTextContent('这里写的原因会原样显示在门户注册页上');
  await user.click(within(dialog).getByRole('button', { name: '关掉…' }));
  expect(await within(dialog).findByText('原因必填', {}, LONG)).toBeInTheDocument();
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '系统维护至 18:00');
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '关掉…' }));
  expect(await screen.findByTestId('done', {}, LONG)).toHaveTextContent('已关掉"注册（含自然流量注册）"');
  expect(bodyOf(f, '/api/admin/register/switch')).toEqual([{ paused: true, reason: '系统维护至 18:00' }]);
  expect(await screen.findByTestId('sw-register-reason', {}, LONG)).toHaveTextContent('关闭原因（访客看到的）：系统维护至 18:00');
  await user.click(screen.getByTestId('sw-open-btn'));
  dialog = await screen.findByRole('dialog', {}, LONG);
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), 'MT5 维护');
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '关掉…' }));
  await waitFor(() => expect(bodyOf(f, '/api/admin/mt/open/pause')).toEqual([{ paused: true, reason: 'MT5 维护' }]), LONG);
  await waitFor(() => expect(screen.getByTestId('sw-open')).toHaveTextContent('关'), LONG);
  await user.click(screen.getByTestId('sw-register-btn'));
  dialog = await screen.findByRole('dialog', {}, LONG);
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '维护完了');
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '打开' }));
  await waitFor(() => expect(screen.queryByTestId('sw-register-reason')).toBeNull(), LONG);
  expect(bodyOf(f, '/api/admin/register/switch')).toEqual([{ paused: true, reason: '系统维护至 18:00' }, { paused: false, reason: '维护完了' }]);
  // 入金：关掉 → PUT {enabled:false, reason}，行里显示原因；再打开 → PUT {enabled:true, reason:''}
  await user.click(await screen.findByTestId('sw-deposit-btn'));
  dialog = await screen.findByRole('dialog', {}, LONG);
  expect(dialog).toHaveTextContent('这里写的原因会原样显示在门户入金页上');
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), 'TopUP 维护中');
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '关掉…' }));
  expect(await screen.findByTestId('sw-deposit-reason', {}, LONG)).toHaveTextContent('关闭原因（访客看到的）：TopUP 维护中');
  expect(bodyOf(f, '/api/admin/settings/deposit')).toEqual([{ enabled: false, reason: 'TopUP 维护中' }]);
  await user.click(screen.getByTestId('sw-deposit-btn'));
  dialog = await screen.findByRole('dialog', {}, LONG);
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '维护完了');
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '打开' }));
  await waitFor(() => expect(screen.queryByTestId('sw-deposit-reason')).toBeNull(), LONG);
  expect(bodyOf(f, '/api/admin/settings/deposit')).toEqual([{ enabled: false, reason: 'TopUP 维护中' }, { enabled: true, reason: '' }]);
  // 划转 / 互转（恢复数据后是关的）：行里显示"关"和"划转 / 互转已关闭"，打开写原因 → PUT {enabled: true, reason}
  const tr = screen.getByTestId('sw-transfer');
  expect(tr).toHaveTextContent('划转 / 互转');
  expect(screen.getByTestId('sw-transfer-reason')).toHaveTextContent('划转 / 互转已关闭');
  await user.click(screen.getByTestId('sw-transfer-btn'));
  dialog = await screen.findByRole('dialog', {}, LONG);
  expect(dialog).toHaveTextContent('打开"划转 / 互转"');
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '恢复已确认');
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '打开' }));
  await waitFor(() => expect(screen.queryByTestId('sw-transfer-reason')).toBeNull(), LONG);
  expect(bodyOf(f, '/api/admin/settings/transfer')).toEqual([{ enabled: true, reason: '恢复已确认' }]);
  expect(screen.queryByText(/划转 \/ 互转、提佣的开关随后续批次上线/)).toBeNull();
  unmount();
  loggedIn({}, { ...ME, perms: ['XT-02'] });
  renderAt('/settings/switches');
  expect(await screen.findByText('没有权限', {}, LONG)).toBeInTheDocument();
});

test('#167 复审 🟡1 设置 › 应急开关：打开被 409 RESTORE_ORPHANS_OPEN 拒绝时按开关显示——划转说"划转 / 互转开关打不开"、出金说"出金开关打不开"、没带开关的说"这个开关打不开"', async () => {
  const refuse = (reason?: string) => json({ code: 'RESTORE_ORPHANS_OPEN', message: '后端原文', traceId: 't', count: 2, ...(reason ? { reason } : {}) }, 409);
  let transferReason: string | undefined = 'TRANSFER';
  loggedIn({
    '/api/admin/register/switch': () => json({ paused: false, reason: '' }),
    '/api/admin/mt/open/pause': () => json({ paused: false }),
    '/api/admin/settings/deposit': () => json({ enabled: true, reason: '', chains: ['TRC20'] }),
    '/api/admin/settings/withdraw': (init) => (init?.method === 'PUT' ? refuse('WITHDRAW')
      : json({ enabled: false, min: 10, maxPerTx: 50000, maxPerDay: 100000, makeupHoldHours: 24, ratePerMinute: 3, emailChangeHoldHours: 24 })),
    '/api/admin/settings/transfer': (init) => (init?.method === 'PUT' ? refuse(transferReason) : json({ enabled: false })),
  }, { ...ME, perms: ['XT-05'] });
  renderAt('/settings/switches');
  const user = setupUser();
  const tryOpen = async (w: string) => {
    await user.click(await screen.findByTestId(`sw-${w}-btn`, {}, LONG));
    const dialog = await screen.findByRole('dialog', {}, LONG);
    await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '恢复已确认');
    await user.click(within(dialog).getByRole('checkbox'));
    await user.click(within(dialog).getByRole('button', { name: '打开' }));
    const text = (await within(dialog).findByTestId('modal-error', {}, LONG)).textContent;
    await user.click(within(dialog).getByRole('button', { name: /取\s*消/ }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull(), LONG);
    return text;
  };
  expect(await tryOpen('transfer')).toBe('还有 2 条恢复后孤儿差异未处理，划转 / 互转开关打不开');
  expect(await tryOpen('withdraw')).toBe('还有 2 条恢复后孤儿差异未处理，出金开关打不开');
  transferReason = undefined;
  expect(await tryOpen('transfer')).toBe('还有 2 条恢复后孤儿差异未处理，这个开关打不开');
});

test('AC-05-53（B7-7）设置 › 应急开关 › 出金限额：显示"改邮箱后禁出金（小时）"当前值 24，改成 48 写原因保存，PUT 带 emailChangeHoldHours: 48', async () => {
  let wd = { enabled: true, min: 10, maxPerTx: 50000, maxPerDay: 100000, makeupHoldHours: 24, ratePerMinute: 3, emailChangeHoldHours: 24 };
  const f = loggedIn({
    '/api/admin/register/switch': () => json({ paused: false, reason: '' }),
    '/api/admin/mt/open/pause': () => json({ paused: false }),
    '/api/admin/settings/deposit': () => json({ enabled: true, reason: '', chains: ['TRC20'] }),
    '/api/admin/settings/withdraw': (init) => {
      if (init?.method === 'PUT') {
        const b = JSON.parse(String(init.body)) as typeof wd & { reason: string };
        wd = { ...wd, emailChangeHoldHours: b.emailChangeHoldHours };
      }
      return json(wd);
    },
    '/api/admin/settings/transfer': () => json({ enabled: true }),
  }, { ...ME, perms: ['XT-05'] });
  renderAt('/settings/switches');
  const input = await screen.findByTestId('sw-wd-email-hold', {}, LONG);
  expect(screen.getByTestId('sw-withdraw-limits')).toHaveTextContent('改邮箱后禁出金（小时）');
  expect(input).toHaveValue('24');
  const user = setupUser();
  await user.tripleClick(input);   // 全选后直接输（clear 会被 onChange 回填成下限 1，再输就成了 148）
  await user.keyboard('48');
  await user.click(screen.getByTestId('sw-wd-save'));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '改邮箱后多观察一天');
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '保存出金限额' }));
  expect(await screen.findByTestId('done', {}, LONG)).toHaveTextContent('出金限额已保存');
  const puts = bodyOf(f, '/api/admin/settings/withdraw') as Array<Record<string, unknown>>;
  expect(puts).toHaveLength(1);
  expect(puts[0]).toMatchObject({ emailChangeHoldHours: 48, makeupHoldHours: 24, reason: '改邮箱后多观察一天' });
  await waitFor(() => expect(screen.getByTestId('sw-wd-email-hold')).toHaveValue('48'), LONG);
});

const levOrder = (id: number, over: object = {}) => ({
  id, orderNo: `LV-${id}`, customerId: 7, customerNo: 'KH-20261216-0007', customerName: '客户七', login: 5100231, from: 100, to: 500, status: 'MANUAL', reason: '做短线',
  error: 'MT5 超时', createdAt: '2026-12-16T08:00:00', finishedAt: null, approvalStatus: null, rejectReason: null, ...over,
});

test('改杠杆单：SP-09 标没改成发 {status: REFUSED, reason}；只有 SP-03（能看不能核对）不显示按钮', async () => {
  const LIST = '/api/admin/mt/leverage/orders?size=10';
  const f = loggedIn({
    [LIST]: () => json(page([levOrder(21)], { stats: { manual: 1, unknown: 0 } })),
    '/api/admin/mt/leverage/orders/21/manual': () => json({ status: 'REFUSED' }),
  }, CS);
  const { unmount } = renderAt('/mt5/leverage');
  const table = await screen.findByRole('table', {}, LONG);
  await within(table).findByText('LV-21', {}, LONG);
  expect(within(table).getByText('1:100 → 1:500')).toBeInTheDocument();
  expect(screen.getByTestId('kpi-manual')).toHaveTextContent('1');
  const user = setupUser();
  await user.click(within(table).getByTestId('refuse-21'));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  expect(dialog).toHaveTextContent('确认 MT5 后台里账号 5100231 的杠杆还是 1:100？');
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), 'MT5 里还是 1:100');
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '标没改成' }));
  expect(await screen.findByTestId('done', {}, LONG)).toHaveTextContent('LV-21：已标没改成');
  expect(bodyOf(f, '/api/admin/mt/leverage/orders/21/manual')).toEqual([{ status: 'REFUSED', reason: 'MT5 里还是 1:100' }]);
  unmount();
  loggedIn({ [LIST]: () => json(page([levOrder(21)], { stats: { manual: 1, unknown: 0 } })) }, { ...CS, perms: ['SP-03'] });
  renderAt('/mt5/leverage');
  await screen.findByText('LV-21', {}, LONG);
  expect(screen.queryByTestId('refuse-21')).toBeNull();
  expect(screen.queryByTestId('done-21')).toBeNull();
});

test('设置 › 账户类型（原型的位置）：XT-02 进 /settings 转到账户类型；新增；档位不对、必填没填时前端拦下不发；填好写原因发 POST（类型码转大写、档位排好去重）', async () => {
  const LIST = '/api/admin/mt/account-types?size=10';
  const STD = { code: 'STD', nameZh: '标准', nameEn: 'Standard', group: 'real\\standard', tiers: [100, 200, 500], visible: true, sort: 1 };
  const f = loggedIn({
    [OVERVIEW]: () => json(overview(run())),
    [LIST]: () => json(page([STD])),
    '/api/admin/mt/account-types/VIP': () => json({ ok: true }),
  }, { ...ME, perms: ['XT-02'] });
  renderAt('/settings');
  await waitFor(() => expect(where()).toBe('/settings/account-types'), LONG);
  expect(screen.getByRole('tab', { name: '账户类型' })).toHaveAttribute('aria-selected', 'true');
  const table = await screen.findByRole('table', {}, LONG);
  const row = (await within(table).findByText('STD', {}, LONG)).closest('tr') as HTMLElement;
  expect(row).toHaveTextContent('1:100、1:200、1:500');
  expect(row).toHaveTextContent('能看到');
  const user = setupUser();
  await user.click(screen.getByTestId('type-add'));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  await user.type(within(dialog).getByLabelText('类型码'), 'vip');
  await user.type(within(dialog).getByLabelText('中文名'), '贵宾');
  await user.type(within(dialog).getByLabelText('英文名'), 'VIP');
  await user.type(within(dialog).getByLabelText('MT5 组'), 'real\\vip');
  await user.type(within(dialog).getByLabelText('杠杆档位'), '500, 2000');
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '新开 VIP 类型');
  await user.click(within(dialog).getByRole('checkbox', { name: '我已确认这是高危操作' }));
  await user.click(within(dialog).getByRole('button', { name: '保存' }));
  expect(await within(dialog).findByText('杠杆档位写 1～1000 的整数，用逗号隔开', {}, LONG)).toBeInTheDocument();
  expect(bodyOf(f, '/api/admin/mt/account-types/VIP')).toEqual([]);
  await user.clear(within(dialog).getByLabelText('杠杆档位'));
  await user.type(within(dialog).getByLabelText('杠杆档位'), '500，100 500');
  await user.click(within(dialog).getByRole('checkbox', { name: '客户能看到（门户开户可选）' }));
  await user.click(within(dialog).getByRole('button', { name: '保存' }));
  expect(await screen.findByTestId('done', {}, LONG)).toHaveTextContent('已保存账户类型 VIP');
  expect(bodyOf(f, '/api/admin/mt/account-types/VIP')).toEqual([{ nameZh: '贵宾', nameEn: 'VIP', group: 'real\\vip', tiers: [100, 500], visible: true, sort: 0, reason: '新开 VIP 类型' }]);
});

test('账户类型：没有 XT-02 进 设置 › 账户类型 显示没有权限；MT5 页不再有账户类型标签', async () => {
  loggedIn({ [OVERVIEW]: () => json(overview(run())) }, OP);
  const { unmount } = renderAt('/settings/account-types');
  expect(await screen.findByText('没有权限', {}, LONG)).toBeInTheDocument();
  unmount();
  renderAt('/mt5/types');
  expect(await screen.findByText('没有权限', {}, LONG)).toBeInTheDocument();
});

test('账号、用户组、产品、同步记录：各取自己的接口，列表写登录号对上的客户、组、杠杆、余额', async () => {
  const routes: Record<string, Handler> = {
    [OVERVIEW]: () => json(overview(run())),
    '/api/admin/mt/accounts?size=20': () => json(page([{ login: 5100231, customerId: 7, customerNo: 'KH-20261216-0007', customerName: '客户七', group: 'real\\standard', typeCode: 'STD', leverage: 100, balance: 1234.5, credit: 0, status: 'ACTIVE', openedAt: '2026-12-16T08:00:00' }])),
    '/api/admin/mt/groups?size=20': () => json(page([{ name: 'real\\standard', currency: 'USD', marginMode: 'RETAIL', leverageDefault: 100, syncedAt: '2026-12-16T08:00:00' }])),
    '/api/admin/mt/symbols?size=20': () => json(page([{ symbol: 'EURUSD', description: 'Euro vs USD', path: 'Forex\\Major', digits: 5 }])),
    '/api/admin/mt/sync-runs?size=10': () => json(page([run({ result: 'FAILED', error: 'MT5 连不上' })])),
  };
  loggedIn(routes, OP);
  const cases: [string, string[]][] = [
    ['/mt5/accounts', ['5100231', '客户七', 'real\\standard', 'STD', '1:100', '1,234.50', '正常']],
    ['/mt5/groups', ['real\\standard', 'USD', 'RETAIL', '1:100']],
    ['/mt5/symbols', ['EURUSD', 'Forex\\Major', 'Euro vs USD', '5']],
    ['/mt5/sync', ['定时同步', '失败', '账号 3 · 组 2 · 产品 5 · 变更 1', 'MT5 连不上']],
  ];
  for (const [path, texts] of cases) {
    const r = renderAt(path);
    const table = await screen.findByRole('table', {}, LONG);
    const tr = await waitFor(() => {
      const rows = within(table).getAllByRole('row');
      expect(rows.length).toBeGreaterThan(1);
      return rows[1];
    }, LONG);
    for (const s of texts) expect(tr, `${path} ${s}`).toHaveTextContent(s);
    r.unmount();
  }
});

test('crm-mt5-sync-guard#1 账号列表：同步时 MT5 里找不到的账号（unsynced）余额、信用写"未同步 / 取不到"、不写旧值；正常账号照常写余额', async () => {
  const routes: Record<string, Handler> = {
    [OVERVIEW]: () => json(overview(run())),
    '/api/admin/mt/accounts?size=20': () =>
      json(page([
        { login: 5100232, customerId: 8, customerNo: 'KH-20261216-0008', customerName: '客户八', group: 'real\\standard', typeCode: 'STD', leverage: 100, balance: null, credit: null, unsynced: true, missingSince: '2026-12-29T00:50:00', status: 'ACTIVE', openedAt: '2026-12-16T08:00:00' },
        { login: 5100231, customerId: 7, customerNo: 'KH-20261216-0007', customerName: '客户七', group: 'real\\standard', typeCode: 'STD', leverage: 100, balance: 1234.5, credit: 0, unsynced: false, missingSince: null, status: 'ACTIVE', openedAt: '2026-12-16T08:00:00' },
      ])),
  };
  loggedIn(routes, OP);
  renderAt('/mt5/accounts');
  const table = await screen.findByRole('table', {}, LONG);
  const rows = await waitFor(() => {
    const rs = within(table).getAllByRole('row');
    expect(rs.length).toBe(3);
    return rs;
  }, LONG);
  expect(rows[1]).toHaveTextContent('5100232');
  expect(within(rows[1]).getAllByTestId('acc-unsynced').map((x) => x.textContent)).toEqual(['MT5 缺失', 'MT5 缺失']); // crm-batch-b#1：Amos 01-01 定后台写"MT5 缺失"
  expect(rows[1]).not.toHaveTextContent('0.00');
  expect(within(rows[2]).queryByTestId('acc-unsynced')).toBeNull();
  expect(rows[2]).toHaveTextContent('1,234.50');
});

test('parseTiers：逗号（中英）、空格隔开都认；去重排序；有不是 1～1000 整数的回 null', () => {
  expect(parseTiers('500, 100，200 100')).toEqual([100, 200, 500]);
  expect(parseTiers('')).toBeNull();
  expect(parseTiers('100, 0')).toBeNull();
  expect(parseTiers('100, 1001')).toBeNull();
  expect(parseTiers('100, 1.5')).toBeNull();
  expect(parseTiers('1, 1000')).toEqual([1, 1000]);
});

/** 点开着的那个下拉里的选项 */
async function pick(title: string) {
  let el: HTMLElement | null = null;
  await waitFor(() => {
    el = document.querySelector(`.ant-select-dropdown:not(.ant-select-dropdown-hidden) .ant-select-item-option[title="${title}"]`);
    expect(el).not.toBeNull();
  }, LONG);
  await setupUser().click(el as unknown as HTMLElement);
}

test('AC-08-55 提醒：按内容搜发 q=、按级别筛发 level=；"确认无需处理"要写原因、勾确认，发 POST ignore {reason}，列表重取；产品 / 用户组类的提醒有"去配规则"入口', async () => {
  let ignored = false;
  const BASE = '/api/admin/mt/alerts?size=10&span=30d&status=OPEN';
  const f = loggedIn({
    [OVERVIEW]: () => json(overview(run())),
    [BASE]: () => json(ignored ? page([]) : page([alert(5), alert(6, { category: 'ACCOUNT', level: 'MEDIUM', overdue: false })], { stats: { high: 1, overdue: 1 } })),
    [`${BASE}&q=EURUSD`]: () => json(page([alert(5)], { stats: { high: 1, overdue: 1 } })),
    [`${BASE}&level=HIGH&q=EURUSD`]: () => json(page([alert(5)], { stats: { high: 1, overdue: 1 } })),
    '/api/admin/mt/alerts/5/ignore': () => {
      ignored = true;
      return json({ ok: true });
    },
  }, OP);
  renderAt('/mt5/alerts');
  const table = await screen.findByRole('table', {}, LONG);
  await within(table).findByText('产品 EURUSD 合约大小变了 5', {}, LONG);
  expect(within(table).getByTestId('rule-5')).toHaveAttribute('href', '/plans');
  expect(within(table).queryByTestId('rule-6')).toBeNull();
  const user = setupUser();
  await user.type(screen.getByRole('searchbox', { name: '搜提醒内容' }), 'EURUSD{Enter}');
  await waitFor(() => expect(f.mock.calls.some(([u]) => u === `${BASE}&q=EURUSD`)).toBe(true), LONG);
  await user.click(within(screen.getByTestId('alert-level')).getByRole('combobox'));
  await pick('高');
  await waitFor(() => expect(f.mock.calls.some(([u]) => u === `${BASE}&level=HIGH&q=EURUSD`)).toBe(true), LONG);
  await user.click(await screen.findByTestId('ignore-5', {}, LONG));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  expect(dialog).toHaveTextContent('把"产品 EURUSD 合约大小变了 5"标成确认无需处理');
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '测试环境改的，不影响客户');
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '确认无需处理' }));
  expect(await screen.findByTestId('done', {}, LONG)).toHaveTextContent('已确认无需处理：产品 EURUSD 合约大小变了 5');
  expect(bodyOf(f, '/api/admin/mt/alerts/5/ignore')).toEqual([{ reason: '测试环境改的，不影响客户' }]);
});

test('用户组写账号数和返佣（没有返佣方案时一律"未配 → 成交记 0"）；产品组标签按 MT5 路径列产品；有 XT-04 时有"提醒邮箱"入口', async () => {
  loggedIn({
    [OVERVIEW]: () => json(overview(run())),
    '/api/admin/mt/groups?size=20': () => json(page([{ name: 'real\\standard', currency: 'USD', marginMode: 'RETAIL', leverageDefault: 100, syncedAt: '2026-12-16T08:00:00', accounts: 2, rebate: 'NONE' }])),
    '/api/admin/mt/symbol-groups?size=20': () => json(page([{ name: 'Forex\\Major', symbols: 2, list: ['EURUSD', 'GBPUSD'] }])),
  }, { ...OP, perms: [...OP.perms, 'XT-04'] });
  const { unmount } = renderAt('/mt5/groups');
  let table = await screen.findByRole('table', {}, LONG);
  const g = (await within(table).findByText('real\\standard', {}, LONG)).closest('tr') as HTMLElement;
  expect(g).toHaveTextContent('2');
  expect(g).toHaveTextContent('未配 → 成交记 0');
  expect(screen.getByTestId('mt-mail-link')).toHaveAttribute('href', '/settings/alert-recipients');
  unmount();
  renderAt('/mt5/pgroups');
  table = await screen.findByRole('table', {}, LONG);
  const p = (await within(table).findByText('Forex\\Major', {}, LONG)).closest('tr') as HTMLElement;
  expect(p).toHaveTextContent('EURUSD、GBPUSD');
  expect(within(screen.getByTestId('mt-tabs')).getByRole('tab', { name: '产品组' })).toHaveAttribute('aria-selected', 'true');
});

test('AC-15-07 改杠杆单从待办进 /mt5/leverage?status=MANUAL：带 status=MANUAL 取单', async () => {
  const f = loggedIn({ '/api/admin/mt/leverage/orders?size=10&status=MANUAL': () => json(page([levOrder(21)], { stats: { manual: 1, unknown: 0 } })) }, CS);
  renderAt('/mt5/leverage?status=MANUAL');
  await screen.findByText('LV-21', {}, LONG);
  expect(f.mock.calls.some(([u]) => u === '/api/admin/mt/leverage/orders?size=10')).toBe(false);
});

// 第 6 批 B6-9f LB-2（AC-35-06 L9 提醒、L10 变更记录）：两张都是 DataList，按发现时间、默认近 30 天、前端显式发；两张表格驱动（每张都测）
const A30 = '/api/admin/mt/alerts?size=10&span=30d&status=OPEN';
const C30 = '/api/admin/mt/changes?size=20&span=30d';
describe.each([
  {
    // 提醒的状态默认"待处理"也算一项筛选（原来就这样，记待统一修复），没筛时间时空状态也是"没有符合筛选的结果"
    name: 'L9 提醒', path: '/mt5/alerts', u30: A30, u7: '/api/admin/mt/alerts?size=10&span=7d&status=OPEN', empty: '没有提醒', firstEmpty: 'empty-filtered',
    item: (n: number) => ({ id: n, level: 'HIGH', category: 'SYMBOL', titleZh: `提醒 ${n}`, titleEn: `Alert ${n}`, bodyZh: 'x', bodyEn: 'x', status: 'OPEN', createdAt: '2026-12-14T08:00:00', ackAt: null, overdue: false }),
    text: (n: number) => `提醒 ${n}`,
  },
  {
    name: 'L10 变更记录', path: '/mt5/changes', u30: C30, u7: '/api/admin/mt/changes?size=20&span=7d', empty: '还没有变更记录', firstEmpty: 'empty-span',
    item: (n: number) => ({ id: n, kind: 'LEVERAGE', login: 5100000 + n, field: 'leverage', before: '100', after: '500', source: 'MT5', orderRef: `REF-${n}`, severity: 'MEDIUM', status: 'OPEN', at: '2026-12-16T08:00:00', by: null }),
    text: (n: number) => `REF-${n}`,
  },
])('B6-9f $name 时间段', ({ path, u30, u7, item, text, firstEmpty }) => {
  const R30 = { from: '2026-11-10', to: '2026-12-09' };
  const R7 = { from: '2026-12-03', to: '2026-12-09' };
  const pg = (items: object[], r: object) => json(page(items, { stats: { high: 0, overdue: 0, ...r } }));
  const ep = u30.slice(0, u30.indexOf('?') + 1);
  const lists = (f: ReturnType<typeof loggedIn>) => f.mock.calls.map(([u]) => String(u)).filter((u) => u.startsWith(ep));
  const pick = async (user: ReturnType<typeof setupUser>, title: string) => {
    await user.click(screen.getByRole('combobox', { name: '日期范围' }));
    await user.click(await screen.findByTitle(title, {}, LONG));
  };

  it('首次请求就带 span=30d、下拉显示"近 30 天"、写后端回的起止；选"近 7 天"发 span=7d', async () => {
    const user = setupUser();
    const f = loggedIn({ [OVERVIEW]: () => json(overview(run())), [u30]: () => pg([item(3)], R30), [u7]: () => pg([], R7) }, OP);
    renderAt(path);
    expect(await screen.findByText(text(3), {}, LONG)).toBeInTheDocument();
    expect(lists(f)[0]).toBe(u30);
    expect([A30, C30]).toContain(lists(f)[0]);
    expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('近 30 天');
    expect(screen.getByTestId('range-hint')).toHaveTextContent('2026-11-10 至 2026-12-09');
    await pick(user, '近 7 天');
    await waitFor(() => expect(lists(f)).toContain(u7), LONG);
    await waitFor(() => expect(screen.getByTestId('range-hint')).toHaveTextContent('2026-12-03 至 2026-12-09'), LONG);
  });

  it('近 7 天没有 → 清除筛选回到 span=30d、下拉回"近 30 天"；变更记录没筛过的空列表说明只显示所选时间段', async () => {
    const user = setupUser();
    const f = loggedIn({ [OVERVIEW]: () => json(overview(run())), [u30]: () => pg([], R30), [u7]: () => pg([], R7) }, OP);
    renderAt(path);
    expect(await screen.findByTestId(firstEmpty, {}, LONG)).toBeInTheDocument();
    if (firstEmpty === 'empty-span') expect(screen.getByTestId('empty-span')).toHaveTextContent('只显示所选时间段');
    await pick(user, '近 7 天');
    await waitFor(() => expect(lists(f)).toContain(u7), LONG);
    await user.click(await screen.findByTestId('clear-filters', {}, LONG));
    await waitFor(() => expect(lists(f).slice(-1)[0]).toBe(u30), LONG);
    expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('近 30 天');
  });

  it('换成近 7 天接口出错：旧行、范围提示不留，只有出错提示（#135 审查 🟡1，DataList 共用）', async () => {
    const user = setupUser();
    loggedIn({ [OVERVIEW]: () => json(overview(run())), [u30]: () => pg([item(3)], R30), [u7]: () => apiError(500, 'BOOM') }, OP);
    renderAt(path);
    expect(await screen.findByText(text(3), {}, LONG)).toBeInTheDocument();
    expect(screen.getByTestId('range-hint')).toBeInTheDocument();
    await pick(user, '近 7 天');
    await screen.findByTestId('retry', {}, LONG);
    expect(screen.queryByText(text(3))).toBeNull();
    expect(screen.queryByTestId('range-hint')).toBeNull();
  });

  it('选"自定义"没填日期仍发 span=30d（不发不带时间的请求）；自定义超 12 个月不发请求、写提示', async () => {
    const user = setupUser();
    const f = loggedIn({ [OVERVIEW]: () => json(overview(run())), [u30]: () => pg([item(3)], R30) }, OP);
    renderAt(path);
    expect(await screen.findByText(text(3), {}, LONG)).toBeInTheDocument();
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
  });
}, 25_000);

// #135 审查 🔴1：待处理提醒早于所选时间段的条数，列表上方提示"另有 N 条"、一键看全部（后端对待处理的"全部"真不限时间）
it('L9 提醒：后端回 olderOpen=2 → 上方"另有 2 条待处理提醒早于所选时间段"，点"看全部"发 span=all、提示消失；没有早于的不提示', async () => {
  const user = setupUser();
  const ALL = '/api/admin/mt/alerts?size=10&span=all&status=OPEN';
  const a = (n: number) => ({ id: n, level: 'HIGH', category: 'SYMBOL', titleZh: `提醒 ${n}`, titleEn: `Alert ${n}`, bodyZh: 'x', bodyEn: 'x', status: 'OPEN', createdAt: '2026-12-14T08:00:00', ackAt: null, overdue: false });
  const f = loggedIn({
    [OVERVIEW]: () => json(overview(run())),
    [A30]: () => json(page([a(3)], { stats: { high: 1, overdue: 0, olderOpen: 2, from: '2026-11-10', to: '2026-12-09' } })),
    [ALL]: () => json(page([a(3), a(2), a(1)], { stats: { high: 3, overdue: 2, olderOpen: 0, from: null, to: '2026-12-09' } })),
  }, OP);
  renderAt('/mt5/alerts');
  expect(await screen.findByTestId('older-open', {}, LONG)).toHaveTextContent('另有 2 条待处理提醒早于所选时间段');
  await user.click(screen.getByTestId('older-open-all'));
  expect(await screen.findByText('提醒 1', {}, LONG)).toBeInTheDocument();
  expect(f.mock.calls.map(([u]) => String(u))).toContain(ALL);
  expect(screen.queryByTestId('older-open')).toBeNull();
  expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('全部');
}, 25_000);

test('crm-sync-baseline#1 同步记录：最近一轮"少了一半"作废时出现"以本轮为新基线"；超管写原因、勾确认发 POST {reason}，提示去审批中心确认、显示等确认；不是超管只写"只有超管能发起"、没有按钮', async () => {
  let started = false;
  const BASE = '/api/admin/mt/sync-baseline';
  const latest = { id: 3, status: 'PENDING', reason: 'MT5 清理了测试账号', failedError: '账号数异常：本轮拉到 3 个账号，比上次成功的 8 个少了一半以上', initiator: 'SA1',
    initiatedAt: '2026-12-29T08:00:00', approvalNo: 'APR-20261229-0001', confirmer: null, confirmedAt: null, finishedAt: null, usedRun: null };
  const routes = (): Record<string, Handler> => ({
    [OVERVIEW]: () => json(overview(run({ result: 'FAILED' }))),
    '/api/admin/mt/sync-runs?size=10': () => json(page([run({ result: 'FAILED', error: '账号数异常：本轮拉到 3 个账号，比上次成功的 8 个少了一半以上' })])),
    [BASE]: (init) => {
      if (init?.method === 'POST') {
        started = true;
        return json({ id: 3, approvalNo: 'APR-20261229-0001', status: 'PENDING' });
      }
      return json(started ? { canInitiate: false, latest } : { canInitiate: true, latest: null });
    },
  });
  const f = loggedIn(routes(), { ...SA_ME, perms: ['MT-01', 'MT-02'] });
  const r = renderAt('/mt5/sync');
  const card = await screen.findByTestId('mt-baseline', {}, LONG);
  expect(card).toHaveTextContent('最近一轮同步因为"账号比上次少了一半以上"作废了');
  const user = setupUser();
  await user.click(within(card).getByTestId('mt-baseline-start'));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  expect(dialog).toHaveTextContent('确认 MT5 那边确实删了这些账号');
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), 'MT5 清理了测试账号');
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '发起确认' }));
  expect(await screen.findByTestId('mt-baseline-done', {}, LONG)).toHaveTextContent('已发起，审批单 APR-20261229-0001');
  expect(bodyOf(f, BASE)).toEqual([{ reason: 'MT5 清理了测试账号' }]);
  expect(await screen.findByTestId('mt-baseline-latest', {}, LONG)).toHaveTextContent('等确认');
  expect(screen.queryByTestId('mt-baseline-start')).toBeNull();
  r.unmount();

  started = false;
  loggedIn(routes(), OP);
  renderAt('/mt5/sync');
  const card2 = await screen.findByTestId('mt-baseline', {}, LONG);
  expect(within(card2).getByTestId('mt-baseline-sa-only')).toHaveTextContent('只有超管能发起');
  expect(within(card2).queryByTestId('mt-baseline-start')).toBeNull();
});

test('#234 复审 🔴1 b 同步记录：已确认的新基线，超管有"取消这条新基线…"，写原因、勾确认发 POST /{id}/cancel {reason}，提示已取消、显示已取消；不是超管没有按钮', async () => {
  let cancelled = false;
  const BASE = '/api/admin/mt/sync-baseline';
  const CANCEL = `${BASE}/3/cancel`;
  const latest = { id: 3, status: 'CONFIRMED', reason: 'MT5 清理了测试账号', failedError: null, initiator: 'SA1', initiatedAt: '2026-12-29T08:00:00',
    approvalNo: 'APR-20261229-0001', confirmer: 'FN1', confirmedAt: '2026-12-29T08:10:00', finishedAt: null, usedRun: null, pulled: 2, lowBase: true };
  const routes = (): Record<string, Handler> => ({
    [OVERVIEW]: () => json(overview(run({ result: 'FAILED' }))),
    '/api/admin/mt/sync-runs?size=10': () => json(page([run({ result: 'FAILED', error: '账号数异常：本轮拉到 2 个账号，比上次成功的 8 个少了一半以上' })])),
    '/api/admin/mt/sync': () => json({ run: 9, result: 'RUNNING' }),
    [CANCEL]: () => {
      cancelled = true;
      return json({ id: 3, status: 'CANCELLED' });
    },
    [BASE]: () => json({ canInitiate: cancelled, latest: cancelled ? { ...latest, status: 'CANCELLED' } : latest }),
  });
  const f = loggedIn(routes(), { ...SA_ME, perms: ['MT-01', 'MT-02'] });
  const r = renderAt('/mt5/sync');
  const card = await screen.findByTestId('mt-baseline', {}, LONG);
  expect(within(card).getByTestId('mt-baseline-latest')).toHaveTextContent('已确认');
  // crm-a-batch#3 遗留 ⑤：新基线只有 2 个账号（少于 4 个）→ 提示以后再少一半不报；遗留 ③：已确认要等下一轮同步，有 MT-02 的给"立即同步"
  expect(within(card).getByTestId('mt-baseline-lowbase')).toHaveTextContent('这条新基线只有 2 个账号（少于 4 个）');
  expect(within(card).getByTestId('mt-baseline-confirmed-hint')).toHaveTextContent('要等下一轮同步才生效');
  const user = setupUser();
  await user.click(within(card).getByTestId('mt-baseline-sync'));
  await waitFor(() => expect(bodyOf(f, '/api/admin/mt/sync')).toEqual([{}]));
  await user.click(within(card).getByTestId('mt-baseline-cancel'));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  expect(dialog).toHaveTextContent('审批中心那张单由系统撤回');
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), 'MT5 又删了一个，重新发起');
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '确认取消' }));
  expect(await screen.findByTestId('mt-baseline-done', {}, LONG)).toHaveTextContent('已取消这条新基线');
  expect(bodyOf(f, CANCEL)).toEqual([{ reason: 'MT5 又删了一个，重新发起' }]);
  expect(await screen.findByText('已取消（超管）', {}, LONG)).toBeInTheDocument();
  expect(screen.queryByTestId('mt-baseline-cancel')).toBeNull();
  expect(screen.getByTestId('mt-baseline-start')).toBeInTheDocument();
  r.unmount();

  cancelled = false;
  loggedIn(routes(), OP);
  const r2 = renderAt('/mt5/sync');
  const card2 = await screen.findByTestId('mt-baseline', {}, LONG);
  expect(within(card2).getByTestId('mt-baseline-latest')).toHaveTextContent('已确认');
  expect(within(card2).queryByTestId('mt-baseline-cancel')).toBeNull();
  // 运营有 MT-02：也有"立即同步"
  expect(within(card2).getByTestId('mt-baseline-sync')).toBeInTheDocument();
  r2.unmount();

  // 只有 MT-01（看得到、不能同步）：有提示、没有按钮；新基线账号数够（lowBase 为 false）不提示
  loggedIn({ ...routes(), [BASE]: () => json({ canInitiate: false, latest: { ...latest, pulled: 5, lowBase: false } }) }, { ...OP, perms: ['MT-01'] });
  renderAt('/mt5/sync');
  const card3 = await screen.findByTestId('mt-baseline', {}, LONG);
  expect(within(card3).getByTestId('mt-baseline-confirmed-hint')).toBeInTheDocument();
  expect(within(card3).queryByTestId('mt-baseline-sync')).toBeNull();
  expect(within(card3).queryByTestId('mt-baseline-lowbase')).toBeNull();
});

test('crm-proto-gap-2 H16 产品：统计卡 产品 / 新增 / 有变化照后端给的全部（不是本页行数），写"近 30 天"；每行合约大小（没有写 —），近期新增、有变化的在代码旁标出来', async () => {
  loggedIn({
    [OVERVIEW]: () => json(overview(run())),
    '/api/admin/mt/symbols?size=20': () => json(page([
      { symbol: 'EURUSD', description: 'Euro vs USD', path: 'Forex\\Major', digits: 5, contractSize: '100000', isNew: false, changed: true },
      { symbol: 'BTCUSD', description: 'Bitcoin', path: 'Crypto', digits: 2, contractSize: '1', isNew: true, changed: false },
      { symbol: 'XAUUSD', description: 'Gold', path: 'Metals', digits: 2, contractSize: null, isNew: false, changed: false },
    ], { total: 120, next: 'n', stats: { total: 120, fresh: 6, changed: 9, recentDays: 30 } })),
  }, OP);
  renderAt('/mt5/symbols');
  expect(await screen.findByTestId('kpi-total', {}, LONG)).toHaveTextContent('120');
  expect(screen.getByTestId('kpi-sym-new')).toHaveTextContent('新增6');
  expect(screen.getByTestId('kpi-sym-new')).toHaveTextContent('近 30 天');
  expect(screen.getByTestId('kpi-sym-changed')).toHaveTextContent('有变化9');
  const table = await screen.findByRole('table', {}, LONG);
  const tr = (s: string) => within(table).getByText(s, { exact: false, selector: 'td span' }).closest('tr') as HTMLElement;
  await within(table).findByText('Bitcoin', {}, LONG);
  expect(within(tr('EURUSD')).getByTestId('sym-contract')).toHaveTextContent('100000');
  expect(within(tr('EURUSD')).getByTestId('sym-changed')).toHaveTextContent('有变化');
  expect(within(tr('EURUSD')).queryByTestId('sym-new')).toBeNull();
  expect(within(tr('BTCUSD')).getByTestId('sym-new')).toHaveTextContent('新增');
  expect(within(tr('XAUUSD')).getByTestId('sym-contract')).toHaveTextContent('—');
  expect(within(tr('XAUUSD')).queryByTestId('sym-new')).toBeNull();
  expect(within(tr('XAUUSD')).queryByTestId('sym-changed')).toBeNull();
});
