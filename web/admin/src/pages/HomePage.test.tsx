import { act, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { ME, apiError, json, loggedIn } from '../testsupport/api';
import { LONG, setupUser } from '../testsupport/user';
import { APPROVALS_CHANGED_EVENT } from './ApprovalPage';
import { ALERTS_CHANGED_EVENT, HOME_REFRESH_MS, hoursLeft, safeLink } from './homeTodos';
import { chartMax, money } from './HomePage';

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
