import { act, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { ME, apiError, json, loggedIn } from '../testsupport/api';
import { LONG, setupUser } from '../testsupport/user';
import { APPROVALS_CHANGED_EVENT } from './ApprovalPage';
import { ALERTS_CHANGED_EVENT, HOME_REFRESH_MS, hoursLeft, safeLink } from './homeTodos';
import { chartMax, money, sparkPath } from './HomePage';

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

const TODOS = '/api/admin/home/todos';
const DASH = '/api/admin/home/dashboard';
const NOW = '2026-12-12 10:00:00';
/** 超管：三个来源都看得到，也有 ZJ-02（看板） */
const SA = { ...ME, name: '超管S', superAdmin: true, perms: ['SP-01', 'XT-01', 'XT-04', 'ZJ-02'] };

const item = (over: object = {}) => ({
  source: 'APPROVAL',
  titleZh: '待领取审批单 2 张',
  titleEn: '2 approvals waiting to be claimed',
  dueAt: '2026-12-12 08:00:00',
  overdue: true,
  link: '/approvals',
  actionZh: '去审批中心领取',
  actionEn: 'Go to approvals',
  ...over,
});
/** 后端排好的顺序（截止升序、没有截止的最后）：超时 2 小时、还剩 30 分钟、还剩 3 小时、还剩 2 天、没有截止 */
const ITEMS = [
  item(),
  item({ source: 'STAFF_2FA', titleZh: '员工"张‮三"还没绑 2FA', titleEn: 'Staff "张‮三" has not set up 2FA yet', dueAt: '2026-12-12 10:30:00', overdue: false, link: '/staff/5', actionZh: '去员工与角色', actionEn: 'Go to staff' }),
  item({ source: 'STAFF_2FA', titleZh: '员工"李四"还没绑 2FA', titleEn: 'Staff "李四" has not set up 2FA yet', dueAt: '2026-12-12 13:00:00', overdue: false, link: '/staff/6', actionZh: '去员工与角色', actionEn: 'Go to staff' }),
  item({ source: 'X', titleZh: '某件远的事', titleEn: 'Something later', dueAt: '2026-12-14 10:00:00', overdue: false, link: 'https://evil.example/x', actionZh: null, actionEn: null }),
  item({ source: 'ALERT_MAIL', titleZh: '提醒邮箱有 6 类没填，这类提醒发不出去', titleEn: '6 alert categories have no recipient; those alerts cannot be sent', dueAt: null, overdue: false, link: '/settings/alert-recipients', actionZh: null, actionEn: null }),
];
const DASHBOARD = {
  source: 'DAILY_REPORT',
  ready: false,
  snapshotAt: null,
  cards: [
    { key: 'deposit', titleZh: '今天入金', titleEn: 'Deposits today', value: null },
    { key: 'withdrawal', titleZh: '今天出金', titleEn: 'Withdrawals today', value: null },
    { key: 'netDeposit', titleZh: '今天净入金', titleEn: 'Net deposits today', value: null },
    { key: 'registrations', titleZh: '今天新注册', titleEn: 'New registrations today', value: null },
  ],
};

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
});
afterEach(() => {
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

test('D4-b 首页：最上面一条"现在最该做的事"配大按钮，下面"其余待办（N）"按后端的顺序；截止已超时红、24 小时内橙、更远灰、没有截止写明；按钮文字用后端给的，没给写"去处理"；站外链接不给按钮', async () => {
  loggedIn({ [TODOS]: () => json({ items: ITEMS, now: NOW }), '/api/admin/approvals/badge': () => json({ n: 2 }), [DASH]: () => json(DASHBOARD) }, SA);
  renderAt('/home');
  const hero = await screen.findByTestId('home-hero', {}, LONG);
  expect(within(hero).getByText('现在最该做的事')).toBeInTheDocument();
  expect(within(hero).getByTestId('hero-title')).toHaveTextContent('待领取审批单 2 张');
  const due0 = within(hero).getByTestId('todo-due');
  expect(due0).toHaveTextContent('已超时 2 小时');
  expect(due0).toHaveClass('red');
  expect(within(hero).getByRole('button', { name: '去审批中心领取' })).toBeInTheDocument();

  const rest = screen.getByTestId('home-rest');
  expect(within(rest).getByRole('heading', { name: '其余待办（4）' })).toBeInTheDocument();
  const rows = within(rest).getAllByTestId('todo-row');
  expect(rows.map((r) => within(r).getByTestId('todo-due').textContent)).toEqual(['还剩 30 分钟', '还剩 3 小时', '还剩 2 天', '没有截止时间']);
  expect(rows.map((r) => within(r).getByTestId('todo-due').className)).toEqual(['home-due orange', 'home-due orange', 'home-due muted', 'home-due muted']);
  // 员工名里的方向控制符显示成 ‮（用户填的字，Bidi）
  expect(rows[0]).toHaveTextContent('员工"张\\u202E三"还没绑 2FA');
  expect(within(rows[0]).getByTestId('hidden-chars')).toBeInTheDocument();
  expect(within(rows[0]).getByRole('button', { name: '去员工与角色' })).toBeInTheDocument();
  expect(within(rows[2]).queryByRole('button')).toBeNull();
  expect(within(rows[3]).getByRole('button', { name: '去处理' })).toBeInTheDocument();
});

test('D4-b 点按钮去处理：最该做的事的大按钮、其余待办的小按钮都进后端给的页面', async () => {
  loggedIn({ [TODOS]: () => json({ items: ITEMS, now: NOW }), '/api/admin/approvals/badge': () => json({ n: 2 }), [DASH]: () => json(DASHBOARD) }, SA);
  const user = setupUser();
  renderAt('/home');
  const rest = await screen.findByTestId('home-rest', {}, LONG);
  await user.click(within(within(rest).getAllByTestId('todo-row')[3]).getByRole('button', { name: '去处理' }));
  // 设置 › 提醒邮箱（这个用例没给提醒邮箱接口：页面显示取不到，说明已经进了这一页）
  expect(await screen.findByText(/提醒邮箱取不到/, {}, LONG)).toBeInTheDocument();
});

test('D4-b 英文界面：标题和按钮用后端的英文；截止的说法是英文', async () => {
  await i18n.changeLanguage('en');
  loggedIn({ [TODOS]: () => json({ items: ITEMS, now: NOW }), '/api/admin/approvals/badge': () => json({ n: 2 }), [DASH]: () => json(DASHBOARD) }, SA);
  renderAt('/home');
  const hero = await screen.findByTestId('home-hero', {}, LONG);
  expect(within(hero).getByTestId('hero-title')).toHaveTextContent('2 approvals waiting to be claimed');
  expect(within(hero).getByTestId('todo-due')).toHaveTextContent('2 h overdue');
  expect(within(hero).getByRole('button', { name: 'Go to approvals' })).toBeInTheDocument();
  const rows = within(screen.getByTestId('home-rest')).getAllByTestId('todo-row');
  expect(rows.map((r) => within(r).getByTestId('todo-due').textContent)).toEqual(['30 min left', '3 h left', '2 d left', 'No deadline']);
  expect(within(rows[3]).getByRole('button', { name: 'Open' })).toBeInTheDocument();
});

test('D4-b 没有待办：原型的空状态文字（中英）；不出"最该做的事"和"其余待办"', async () => {
  loggedIn({ [TODOS]: () => json({ items: [], now: NOW }) }, { ...ME, perms: ['KH-01'] });
  const r = renderAt('/home');
  const empty = await screen.findByTestId('home-empty', {}, LONG);
  expect(empty).toHaveTextContent('现在没事要做');
  expect(empty).toHaveTextContent('下一件预计在新的审批单、MT5 提醒或资金异常出现时进来，这里和角标会一起更新。');
  expect(screen.queryByTestId('home-hero')).toBeNull();
  expect(screen.queryByTestId('home-rest')).toBeNull();
  r.unmount();
  await i18n.changeLanguage('en');
  renderAt('/home');
  expect(await screen.findByText('Nothing to do right now', {}, LONG)).toBeInTheDocument();
});

test('D4-b 看板框架只给 ZJ-02：有的看到"经营看板"、数据来源说明、4 张卡（日报上线后显示）；没有 ZJ-02 的看不到、不调看板接口', async () => {
  const f = loggedIn({ [TODOS]: () => json({ items: [], now: NOW }), [DASH]: () => json(DASHBOARD) }, { ...ME, perms: ['ZJ-02'] });
  const r = renderAt('/home');
  const dash = await screen.findByTestId('home-dash', {}, LONG);
  expect(within(dash).getByRole('heading', { name: '经营看板' })).toBeInTheDocument();
  expect(dash).toHaveTextContent('数字来自日报快照（服务器时间），和"日报"页一致；资金单的实时状态看资金管理。');
  expect(await within(dash).findByTestId('dash-deposit', {}, LONG)).toHaveTextContent('今天入金—USDT日报上线后显示');
  expect(within(dash).getByTestId('dash-registrations')).toHaveTextContent('今天新注册—人日报上线后显示');
  expect(within(dash).getAllByText('日报上线后显示')).toHaveLength(4);
  // 空状态在看板上面（原型：没有待办时空状态 + 看板）
  expect(screen.getByTestId('home-empty').compareDocumentPosition(dash) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  expect(f.mock.calls.filter(([u]) => u === DASH)).toHaveLength(1);
  r.unmount();
  vi.unstubAllGlobals();
  const g = loggedIn({ [TODOS]: () => json({ items: [], now: NOW }) }, { ...ME, perms: ['SP-01', 'XT-01'] });
  renderAt('/home');
  await screen.findByTestId('home-empty', {}, LONG);
  expect(screen.queryByTestId('home-dash')).toBeNull();
  expect(g.mock.calls.some(([u]) => u === DASH)).toBe(false);
});

const LIVE = {
  source: 'DAILY_REPORT',
  ready: true,
  snapshotAt: '14:30:05',
  cards: [
    { key: 'deposit', titleZh: '今天入金', titleEn: 'Deposits today', value: '12500.50', sum7: '40000.00' },
    { key: 'withdrawal', titleZh: '今天出金', titleEn: 'Withdrawals today', value: '3000.00', sum7: '9000.25' },
    { key: 'netDeposit', titleZh: '今天净入金', titleEn: 'Net deposits today', value: '9500.50', sum7: '30999.75' },
    { key: 'registrations', titleZh: '今天新注册', titleEn: 'New registrations today', value: '12', sum7: '1234', kyc7: '56' },
  ],
  days: ['2026-12-06', '2026-12-07', '2026-12-08', '2026-12-09', '2026-12-10', '2026-12-11', '2026-12-12'].map((d, i) => ({
    serverDay: d,
    deposit: i === 6 ? '12500.50' : '1000.00',
    withdrawal: i === 6 ? '3000.00' : '0.00',
    netDeposit: i === 6 ? '9500.50' : '1000.00',
  })),
};

test('crm-proto-gap#1 看板接上日报：4 张卡今天的数（千分位两位小数、注册整数）、下面"近 7 天"合计（注册带认证数）、数据截至时刻；近 7 天折线图 7 天、悬停看当天入金 / 出金 / 净入金、纵轴到 15k', async () => {
  loggedIn({ [TODOS]: () => json({ items: [], now: NOW }), [DASH]: () => json(LIVE) }, { ...ME, perms: ['ZJ-02'] });
  renderAt('/home');
  const dash = await screen.findByTestId('home-dash', {}, LONG);
  expect(await within(dash).findByTestId('dash-deposit', {}, LONG)).toHaveTextContent('今天入金12,500.50USDT近 7 天 40,000.00');
  expect(within(dash).getByTestId('dash-withdrawal')).toHaveTextContent('今天出金3,000.00USDT近 7 天 9,000.25');
  expect(within(dash).getByTestId('dash-netDeposit')).toHaveTextContent('今天净入金9,500.50USDT近 7 天 30,999.75');
  expect(within(dash).getByTestId('dash-registrations')).toHaveTextContent('今天新注册12人近 7 天 1,234 · 认证 56');
  expect(dash).toHaveTextContent('数据截至 14:30:05（服务器时间）');
  expect(within(dash).queryByText('日报上线后显示')).toBeNull();
  const chart = within(dash).getByTestId('dash-chart');
  expect(within(chart).getByRole('heading', { name: '近 7 天入金 / 出金' })).toBeInTheDocument();
  expect(within(chart).getByRole('img', { name: '近 7 天入金和出金折线图' })).toBeInTheDocument();
  const hits = within(chart).getAllByTestId('dash-day');
  expect(hits).toHaveLength(7);
  expect(hits[6].querySelector('title')?.textContent).toBe('2026-12-12：入金 12,500.50 · 出金 3,000.00 · 净入金 9,500.50（USDT）');
  // crm-regression-fix-b#1 第 7 项：手机上 title 不弹，点按某天在图下提示条显示当天数字；点另一天换、再点同一天取消
  const tip = within(chart).getByTestId('dash-tip');
  expect(tip).toHaveAttribute('aria-live', 'polite');
  expect(tip).toHaveTextContent('点图上某一天，看当天的入金、出金、净入金');
  const user = setupUser();
  await user.click(hits[6]);
  expect(tip).toHaveTextContent('2026-12-12：入金 12,500.50 · 出金 3,000.00 · 净入金 9,500.50（USDT）');
  expect(hits[6]).toHaveClass('on');
  await user.click(hits[0]);
  expect(tip).toHaveTextContent('2026-12-06：');
  expect(hits[6]).not.toHaveClass('on');
  await user.click(hits[0]);
  expect(tip).toHaveTextContent('点图上某一天');
  expect(chart).toHaveTextContent('12-06');
  expect(chart).toHaveTextContent('12-12');
  expect(chart).toHaveTextContent('15k');
});

test('crm-proto-gap#1 看板英文；负的净入金照写负号；只有 1 天数据时不画图', async () => {
  await i18n.changeLanguage('en');
  const one = { ...LIVE, cards: LIVE.cards.map((c) => (c.key === 'netDeposit' ? { ...c, value: '-30.00', sum7: '-50.00' } : c)), days: LIVE.days.slice(6) };
  loggedIn({ [TODOS]: () => json({ items: [], now: NOW }), [DASH]: () => json(one) }, { ...ME, perms: ['ZJ-02'] });
  renderAt('/home');
  const dash = await screen.findByTestId('home-dash', {}, LONG);
  expect(await within(dash).findByTestId('dash-netDeposit', {}, LONG)).toHaveTextContent('Net deposits today-30.00USDTLast 7 days -50.00');
  expect(within(dash).getByTestId('dash-registrations')).toHaveTextContent('Last 7 days 1,234 · verified 56');
  expect(within(dash).queryByTestId('dash-chart')).toBeNull();
  await i18n.changeLanguage('zh-CN');
});

test('crm-proto-gap#1 纵轴上限向上取到 5,000 的倍数，全 0 时 5,000；金额千分位', () => {
  const d = (dep: string, wd: string) => ({ serverDay: '2026-12-12', deposit: dep, withdrawal: wd, netDeposit: '0' });
  expect(chartMax([d('0.00', '0.00'), d('0.00', '0.00')])).toBe(5000);
  expect(chartMax([d('5000.00', '0.00'), d('0.00', '0.00')])).toBe(5000);
  expect(chartMax([d('100.00', '5000.01')])).toBe(10000);
  expect(money('-1234.5')).toBe('-1,234.50');
  expect(money(null)).toBe('—');
});

test('D4-b 看板在"最该做的事"和"其余待办"之间（原型位置）；看板接口出错只在看板里说，待办照常', async () => {
  loggedIn({ [TODOS]: () => json({ items: ITEMS, now: NOW }), [DASH]: () => apiError(500, 'INTERNAL', '内部错误'), '/api/admin/approvals/badge': () => json({ n: 2 }) }, SA);
  renderAt('/home');
  const hero = await screen.findByTestId('home-hero', {}, LONG);
  const dash = screen.getByTestId('home-dash');
  const rest = screen.getByTestId('home-rest');
  expect(hero.compareDocumentPosition(dash) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  expect(dash.compareDocumentPosition(rest) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  expect(await within(dash).findByText(/看板取不到/, {}, LONG)).toBeInTheDocument();
});

test('D4-b 角标和待办一起刷新：菜单"首页待办"的角标 = 待办件数（和首页同一次请求）；审批操作、提醒邮箱改了、每分钟一次都重取，"审批中心"角标同一时刻重取', async () => {
  vi.useFakeTimers({ shouldAdvanceTime: true });
  let n = 3;
  let todoCalls = 0;
  let badgeCalls = 0;
  loggedIn(
    {
      [TODOS]: () => {
        todoCalls++;
        return json({ items: ITEMS.slice(0, n), now: NOW });
      },
      '/api/admin/approvals/badge': () => {
        badgeCalls++;
        return json({ n });
      },
      [DASH]: () => json(DASHBOARD),
    },
    SA,
  );
  renderAt('/home');
  const nav = await screen.findByRole('navigation', { name: '主菜单' }, LONG);
  const home = () => within(nav).getByRole('link', { name: /首页待办/ });
  await waitFor(() => expect(home()).toHaveTextContent('首页待办3'), LONG);
  expect(within(screen.getByTestId('home-rest')).getAllByTestId('todo-row')).toHaveLength(2);
  const t0 = todoCalls;
  const b0 = badgeCalls;

  // 审批操作之后
  n = 2;
  act(() => {
    window.dispatchEvent(new CustomEvent(APPROVALS_CHANGED_EVENT));
  });
  await waitFor(() => expect(home()).toHaveTextContent('首页待办2'), LONG);
  expect(within(screen.getByTestId('home-rest')).getAllByTestId('todo-row')).toHaveLength(1);
  expect(todoCalls).toBe(t0 + 1);

  // 提醒邮箱改了之后
  n = 1;
  act(() => {
    window.dispatchEvent(new CustomEvent(ALERTS_CHANGED_EVENT));
  });
  await waitFor(() => expect(home()).toHaveTextContent('首页待办1'), LONG);
  expect(screen.queryByTestId('home-rest')).toBeNull();

  // 每分钟一次：待办和"审批中心"角标同一时刻各重取一次
  n = 4;
  const t1 = todoCalls;
  const b1 = badgeCalls;
  await act(async () => {
    await vi.advanceTimersByTimeAsync(HOME_REFRESH_MS);
  });
  await waitFor(() => expect(home()).toHaveTextContent('首页待办4'), LONG);
  expect(within(nav).getByRole('link', { name: /审批中心/ })).toHaveTextContent('审批中心4');
  expect(todoCalls).toBe(t1 + 1);
  expect(badgeCalls).toBe(b1 + 1);
  expect(badgeCalls).toBeGreaterThan(b0);
});

test('D4-b 首页角标：没有待办时不显示；待办取不到时首页说"待办取不到"、点重试再取', async () => {
  let fail = true;
  loggedIn({ [TODOS]: () => (fail ? apiError(500, 'INTERNAL', '内部错误') : json({ items: [item({ overdue: false, dueAt: null })], now: NOW })) }, { ...ME, perms: ['SP-01'] });
  const user = setupUser();
  renderAt('/home');
  const err = await screen.findByTestId('home-error', {}, LONG);
  expect(err).toHaveTextContent('待办取不到');
  const nav = screen.getByRole('navigation', { name: '主菜单' });
  expect(within(nav).getByRole('link', { name: /首页待办/ })).toHaveTextContent(/^首页待办$/);
  fail = false;
  await user.click(within(err).getByRole('button', { name: '重试' }));
  expect(await screen.findByTestId('home-hero', {}, LONG)).toHaveTextContent('待领取审批单 2 张');
  await waitFor(() => expect(within(nav).getByRole('link', { name: /首页待办/ })).toHaveTextContent('首页待办1'));
});

test('hoursLeft 按服务器给的 now 算（不用本机时钟）；safeLink 只认站内路径', () => {
  expect(hoursLeft('2026-12-12 13:00:00', NOW)).toBe(3);
  expect(hoursLeft('2026-12-12 09:30:00', NOW)).toBe(-0.5);
  expect(hoursLeft(null, NOW)).toBeNull();
  expect(hoursLeft('坏的', NOW)).toBeNull();
  expect(safeLink('/staff/5')).toBe('/staff/5');
  expect(safeLink('//evil.example')).toBeNull();
  expect(safeLink('https://evil.example')).toBeNull();
  expect(safeLink('javascript:alert(1)')).toBeNull();
  expect(safeLink(null)).toBeNull();
});

/** 界面改版 PR2：后端新增字段（时间段、变化百分比、近 30 天趋势、返佣、Top 5 IB、待审批分布） */
const TREND = Array.from({ length: 30 }, (_, i) => {
  const day = new Date(Date.UTC(2026, 10, 13 + i)).toISOString().slice(0, 10);
  return { serverDay: day, deposit: i === 29 ? '20000.00' : '100.00', withdrawal: '50.00', netDeposit: i === 29 ? '19950.00' : '50.00', firstDeposits: 1 };
});
const withPr2 = (span: string, over: object = {}) => ({
  ...LIVE,
  span,
  range: { from: span === 'today' ? '2026-12-12' : span === '7d' ? '2026-12-06' : '2026-12-01', to: '2026-12-12' },
  cards: LIVE.cards.map((c, i) => ({ ...c, cur: span === 'today' ? c.value : ['700.00', '200.00', '500.00', '9'][i], prev: '1.00', changePct: ['12.4', '-4.1', null, '0.0'][i] })),
  trend: TREND,
  trendSum: { deposit: '22900.00', withdrawal: '1500.00', netDeposit: '21400.00', firstDeposits: 30 },
  rebate: { today: '412.50', cur: span === 'today' ? '412.50' : '9000.00', prev: '100.00', changePct: span === 'today' ? null : '8900.0' },
  topIb: [
    { rank: 1, ibNo: 'C10001', name: '甲代理', amount: '3000.00', sharePct: '75.0' },
    { rank: 2, ibNo: 'C10002', name: '乙‮代理', amount: '1000.00', sharePct: '25.0' },
  ],
  approvalMix: [
    { type: 'KYC', zh: '认证审核', en: 'KYC review', n: 3 },
    { type: 'ADJUSTMENT', zh: '调账审批', en: 'Adjustment', n: 1 },
  ],
  approvalTotal: 4,
  ...over,
});

test('界面改版 PR2 看板：变化百分比（▲ 绿 ▼ 红，上一段 0 写"—"）；今日返佣卡（待结算说明、只含名下客户）；近 30 天图和 4 个合计、日期每 5 天一个；Top 5 IB 点进 IB 详情；待审批分布合计 = 角标', async () => {
  loggedIn({ [TODOS]: () => json({ items: [], now: NOW }), [DASH]: () => json(withPr2('today')) }, { ...ME, perms: ['ZJ-02'], dataScope: 'OWN' });
  renderAt('/home');
  const dash = await screen.findByTestId('home-dash', {}, LONG);
  const dep = await within(dash).findByTestId('dash-deposit', {}, LONG);
  expect(dep).toHaveTextContent('今天入金12,500.50USDT▲ 12.4% 较昨日全天近 7 天 40,000.00');
  expect(within(dash).getByTestId('dash-deposit-chg')).toHaveClass('up');
  expect(within(dash).getByTestId('dash-withdrawal-chg')).toHaveTextContent('▼ 4.1% 较昨日全天');
  expect(within(dash).getByTestId('dash-withdrawal-chg')).toHaveClass('down');
  expect(within(dash).getByTestId('dash-netDeposit-chg')).toHaveTextContent('— 较昨日全天');
  expect(within(dash).getByTestId('dash-registrations-chg')).toHaveClass('flat');
  expect(within(dash).getAllByText(/较昨日全天/)).toHaveLength(5);
  expect(within(dash).getByTestId('dash-rebate')).toHaveTextContent('今天返佣412.50USDT— 较昨日全天含待结算，00:20 入佣金钱包 · 只含你名下客户');
  expect(dash.querySelectorAll('.kpi')).toHaveLength(5);
  const chart = within(dash).getByTestId('dash-chart');
  expect(within(chart).getByRole('heading', { name: '近 30 天入金 / 出金' })).toBeInTheDocument();
  expect(within(chart).getAllByTestId('dash-day')).toHaveLength(30);
  expect(within(chart).getByTestId('dash-trend-sum')).toHaveTextContent('30 天入金22,900.0030 天出金1,500.0030 天净入金21,400.00首次入金人数30');
  const shown = [...chart.querySelectorAll('.xl')].filter((x) => !x.classList.contains('skip')).map((x) => x.textContent);
  expect(shown).toEqual(['11-17', '11-22', '11-27', '12-02', '12-07', '12-12']);
  expect(chart).toHaveTextContent('20k');
  const top = within(dash).getByTestId('dash-topib');
  const rows = within(top).getAllByTestId('topib-row');
  expect(rows).toHaveLength(2);
  expect(rows[0]).toHaveTextContent('1甲代理C100013,000.0075.0%');
  expect(within(rows[0]).getByRole('link', { name: '甲代理' })).toHaveAttribute('href', '/ibtree/C10001');
  const mix = within(dash).getByTestId('dash-mix');
  expect(within(mix).getByRole('img', { name: '待审批 4 张，按类型分布' })).toBeInTheDocument();
  expect(within(mix).getAllByTestId('mix-row').map((r) => r.textContent)).toEqual(['认证审核3', '调账审批1']);
});

test('界面改版 PR2 看板切时间段：近 7 天 / 本月带 span 参数重取，卡片标题、数、"较上一段"跟着变；全部范围的人返佣卡不写"只含你名下客户"', async () => {
  const f = loggedIn(
    {
      [TODOS]: () => json({ items: [], now: NOW }),
      [DASH]: () => json(withPr2('today')),
      [`${DASH}?span=7d`]: () => json(withPr2('7d')),
      [`${DASH}?span=month`]: () => json(withPr2('month')),
    },
    { ...ME, perms: ['ZJ-02'], dataScope: 'ALL' },
  );
  renderAt('/home');
  const dash = await screen.findByTestId('home-dash', {}, LONG);
  await within(dash).findByTestId('dash-rebate', {}, LONG);
  expect(within(dash).getByTestId('dash-rebate')).not.toHaveTextContent('只含你名下客户');
  expect(within(dash).getByTestId('dash-span-today')).toHaveAttribute('aria-pressed', 'true');
  expect(within(dash).getByTestId('range-hint')).toHaveTextContent('2026-12-12（服务器日）');
  const user = setupUser();
  await user.click(within(dash).getByTestId('dash-span-7d'));
  await waitFor(() => expect(within(dash).getByTestId('dash-deposit')).toHaveTextContent('近 7 天入金700.00USDT▲ 12.4% 较上一个 7 天'), LONG);
  expect(within(dash).getByTestId('dash-registrations')).toHaveTextContent('近 7 天新注册9人');
  expect(within(dash).getByTestId('dash-rebate')).toHaveTextContent('近 7 天返佣9,000.00USDT▲ 8900.0% 较上一个 7 天');
  await user.click(within(dash).getByTestId('dash-span-month'));
  await waitFor(() => expect(within(dash).getByTestId('dash-deposit')).toHaveTextContent('本月入金700.00USDT▲ 12.4% 较上月同期'), LONG);
  expect(within(dash).getByTestId('range-hint')).toHaveTextContent('2026-12-01 ~ 2026-12-12（服务器日）');
  expect(within(dash).getByTestId('dash-span-month')).toHaveAttribute('aria-pressed', 'true');
  expect(f.mock.calls.map(([u]) => u).filter((u) => String(u).startsWith(DASH))).toEqual([DASH, `${DASH}?span=7d`, `${DASH}?span=month`]);
});

test('界面改版 PR2 看板刷新：点刷新重取当前时间段；外壳每分钟一次跟着重取（页面藏在后台不取）；取不到写"加载失败，点刷新重试"，点刷新恢复', async () => {
  vi.useFakeTimers({ shouldAdvanceTime: true });
  let fail = false;
  let calls = 0;
  loggedIn(
    {
      [TODOS]: () => json({ items: [], now: NOW }),
      [DASH]: () => {
        calls++;
        return fail ? apiError(500, 'INTERNAL', '内部错误') : json(withPr2('today'));
      },
    },
    { ...ME, perms: ['ZJ-02'] },
  );
  renderAt('/home');
  const dash = await screen.findByTestId('home-dash', {}, LONG);
  await within(dash).findByTestId('dash-rebate', {}, LONG);
  expect(calls).toBe(1);
  await act(async () => {
    await vi.advanceTimersByTimeAsync(HOME_REFRESH_MS);
  });
  await waitFor(() => expect(calls).toBe(2), LONG);
  const hidden = vi.spyOn(document, 'hidden', 'get').mockReturnValue(true);
  await act(async () => {
    await vi.advanceTimersByTimeAsync(HOME_REFRESH_MS);
  });
  expect(calls).toBe(2);
  hidden.mockRestore();
  fail = true;
  await act(async () => {
    within(dash).getByTestId('dash-refresh').click();
  });
  expect(await within(dash).findByTestId('dash-error', {}, LONG)).toHaveTextContent('看板取不到：服务暂时不可用，请稍后再试加载失败，点刷新重试');
  fail = false;
  await act(async () => {
    within(dash).getByTestId('dash-refresh').click();
  });
  await waitFor(() => expect(within(dash).queryByTestId('dash-error')).toBeNull(), LONG);
  expect(within(dash).getByTestId('dash-deposit')).toHaveTextContent('12,500.50');
});

test('PR1b 迷你趋势（review 🟢3）：入金、出金、净入金各画自己那一列的近 7 天（换列、少画都会红）；新注册不画', async () => {
  const days = LIVE.days.map((d, i) => ({ ...d, deposit: String(i * 10), withdrawal: String(60 - i * 10), netDeposit: i % 2 ? '5' : '1' }));
  loggedIn({ [TODOS]: () => json({ items: [], now: NOW }), [DASH]: () => json({ ...LIVE, days }) }, { ...ME, perms: ['ZJ-02'] });
  renderAt('/home');
  const dash = await screen.findByTestId('home-dash', {}, LONG);
  const d = (k: string) => within(dash).getByTestId(`dash-${k}-spark`).querySelector('path')?.getAttribute('d');
  await within(dash).findByTestId('dash-deposit-spark', {}, LONG);
  expect(d('deposit')).toBe(sparkPath(days.map((x) => Number(x.deposit))));
  expect(d('withdrawal')).toBe(sparkPath(days.map((x) => Number(x.withdrawal))));
  expect(d('netDeposit')).toBe(sparkPath(days.map((x) => Number(x.netDeposit))));
  expect(d('deposit')).toMatch(/^M0\.00,26\.00(L[\d.]+,[\d.]+){6}$/);
  expect(d('withdrawal')).toMatch(/^M0\.00,2\.00/);
  expect(within(dash).queryByTestId('dash-registrations-spark')).toBeNull();
});

test('界面改版 PR2 看板空数据：有权限但这一段是 0 → 照写 0.00，下面写"今天还没有入金 / 返佣"；不是 0 的卡不写', async () => {
  const zero = withPr2('today', { rebate: { today: '0.00', cur: '0.00', prev: '0.00', changePct: null } });
  zero.cards = zero.cards.map((c) => (c.key === 'deposit' ? { ...c, value: '0.00', cur: '0.00', changePct: null } : c));
  loggedIn({ [TODOS]: () => json({ items: [], now: NOW }), [DASH]: () => json(zero) }, { ...ME, perms: ['ZJ-02'] });
  renderAt('/home');
  const dash = await screen.findByTestId('home-dash', {}, LONG);
  await within(dash).findByTestId('dash-rebate', {}, LONG);
  expect(within(dash).getByTestId('dash-deposit')).toHaveTextContent('今天入金0.00USDT— 较昨日全天今天还没有入金');
  expect(within(dash).getByTestId('dash-rebate-none')).toHaveTextContent('今天还没有返佣');
  expect(within(dash).queryByTestId('dash-withdrawal-none')).toBeNull();
});
