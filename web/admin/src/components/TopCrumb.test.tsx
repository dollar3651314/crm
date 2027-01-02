import { render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { ME, apiError, json, loggedIn } from '../testsupport/api';
import { LONG, setupUser } from '../testsupport/user';
import { clearListState } from '../listState';
import { groupOf, searchTarget } from './TopCrumb';
import { MENU_ITEMS } from '../config/menu';
import { topSearchFilters } from '../pages/CustomerPage';
import { sparkPath } from '../pages/HomePage';
import shellCss from '../styles/shell.css?raw';

// 界面改版 PR1b（crm-ui-refresh#5，#362 审查 🟡1）：顶栏面包屑、全局搜索（只搜客户）、客户档案的档案卡 / 关键数字 / 两栏、看板迷你趋势、列表和表单的版式规则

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

const OP = { ...ME, name: '运营O1', perms: ['KH-01', 'KH-15', 'IB-01'], dataScope: 'ALL' };
const NO_CUST = { ...ME, name: '财务F1', perms: ['ZJ-01'], dataScope: 'ALL' };
const LIST = '/api/admin/customers?size=10&span=30d';
const page = (items: object[]) => ({ items, total: items.length, size: 10, next: null, stats: { verified: 0 } });
const DETAIL = {
  id: 7, customerNo: 'C8M3QZ7KD2X6', email: 'rina@example.test', name: '林小雨', countryCode: 'MY', status: 'ACTIVE', salesId: 31, salesName: '张三',
  parentIbName: null, parentIbNo: null, createdAt: '2026-12-09T11:00', refSource: 'PROMO_LINK', kycVerifiedAt: '2026-12-09T12:00:00', lastLoginAt: null,
  lastFollowUp: null, lastFollowUpAt: null, promoCode: null, kycLocked: false, tags: [{ id: 1, name: '重点客户' }, { id: 2, name: 'VIP' }],
  followUps: [{ id: 3, staffId: 31, staffName: '张三', content: '已电话', createdAt: '2026-12-10T09:00:00' }],
  accounts: [{ login: 5100231, group: 'real\\std', leverage: 100, status: 'ACTIVE' }, { login: 5100232, group: 'real\\std', leverage: 100, status: 'ACTIVE' }],
  ibId: null,
};

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
  clearListState();
});
afterEach(() => vi.unstubAllGlobals());

test('面包屑：分组 / 当前页；.crumb 里只有页名（e2e smoke 核对整段文字）；分组名和页名一样时不重复', () => {
  expect(groupOf(MENU_ITEMS.find((m) => m.key === 'ibtree'))).toBe('rebate');
  expect(groupOf(MENU_ITEMS.find((m) => m.key === 'approvals'))).toBe('work');
  expect(groupOf(undefined)).toBeNull();
});

test('全局搜索回车去客户列表：带关键词、时间"全部"（默认近 30 天会漏老客户）；空的不跳', () => {
  expect(searchTarget('  C8M3QZ7KD2X6 ')).toBe('/customers?q=C8M3QZ7KD2X6&span=all');
  expect(searchTarget('a@b.test')).toBe('/customers?q=a%40b.test&span=all');
  expect(searchTarget('   ')).toBeNull();
  expect(topSearchFilters('?q=C8M3&span=all')).toEqual({ q: 'C8M3', span: 'all' });
  expect(topSearchFilters('?q=C8M3&span=7d')).toEqual({ q: 'C8M3' });
  expect(topSearchFilters('?span=all')).toBeNull();
});

test('顶栏：客户页面包屑"客户"不重复分组；客户列表自己有搜索框，不再放全局搜索', async () => {
  loggedIn({ [LIST]: () => json(page([])), '/api/admin/customers/tags?size=50': () => json(page([])) }, OP);
  renderAt('/customers');
  const crumbs = await screen.findByTestId('top-crumbs', {}, LONG);
  await waitFor(() => expect(within(crumbs).getByText('客户')).toHaveClass('crumb'), LONG);
  expect(crumbs.querySelector('.crumb-grp')).toBeNull();
  await screen.findByTestId('datalist', {}, LONG);
  // 同名的"搜客户"框只有列表自己那一个（两个同名框 e2e 的 getByRole 分不清，#363 CI 红过）
  expect(screen.getAllByRole('searchbox', { name: '搜客户号、邮箱、推广码（都要完整）或姓名开头' })).toHaveLength(1);
  expect(screen.queryByTestId('top-search')).toBeNull();
});

test('全局搜索：在客户档案页输入客户号回车 → 去客户列表，按关键词、时间全部请求', async () => {
  const byQ = '/api/admin/customers?size=10&span=all&q=C8M3QZ7KD2X6';
  const f = loggedIn({ '/api/admin/customers/7': () => json(DETAIL), [byQ]: () => json(page([])), '/api/admin/customers/tags?size=50': () => json(page([])),
    '/api/admin/ib/accounts/5100231/owner': () => json({ owner: null }), '/api/admin/ib/accounts/5100232/owner': () => json({ owner: null }) }, OP);
  renderAt('/customers/7');
  const box = await screen.findByTestId('top-search', {}, LONG);
  const user = setupUser();
  await user.type(box, 'C8M3QZ7KD2X6{Enter}');
  await waitFor(() => expect(f.mock.calls.some(([u]) => u === byQ)).toBe(true), LONG);
  // 列表页自己的搜索框也填上了带来的关键词
  await waitFor(() => expect(within(screen.getByTestId('datalist')).getAllByDisplayValue('C8M3QZ7KD2X6').length).toBeGreaterThan(0), LONG);
});

test('看不到客户菜单（没有 KH-01）的人没有全局搜索；其他页面包屑写分组', async () => {
  loggedIn({ '/api/admin/funds/transfers?size=10&span=30d': () => json(page([])) }, NO_CUST);
  renderAt('/funds');
  const crumbs = await screen.findByTestId('top-crumbs', {}, LONG);
  await waitFor(() => expect(crumbs.querySelector('.crumb-grp')).toHaveTextContent('资金'), LONG);
  expect(crumbs.querySelector('.crumb')).toHaveTextContent('资金管理');
  expect(screen.queryByTestId('top-search')).toBeNull();
});

test('客户档案：档案卡（头像、编号、状态、认证、关键属性）、一排关键数字（现有接口的数）、两栏（右栏概况 + 标签 + 跟进）；面包屑最后一段是姓名', async () => {
  loggedIn({ '/api/admin/customers/7': () => json(DETAIL), '/api/admin/ib/accounts/5100231/owner': () => json({ owner: null }), '/api/admin/ib/accounts/5100232/owner': () => json({ owner: null }) }, OP);
  renderAt('/customers/7');
  const meta = await screen.findByTestId('cust-meta', {}, LONG);
  expect(meta).toHaveTextContent('C8M3QZ7KD2X6');
  expect(meta).toHaveTextContent('正常');
  expect(meta).toHaveTextContent('已认证');
  expect(meta).toHaveTextContent('MY');
  expect(meta).toHaveTextContent('张三');
  expect(document.querySelector('.cust-head .avatar')).toHaveTextContent('林');
  // 关键属性一行在贴顶页头外面（放进页头会超过屏幕 1/6、标题被顶栏盖住，#363 CI customers.spec 390 宽红过）；手机宽度页头不放大头像
  expect(meta.closest('.page-head')).toBeNull();
  expect(shellCss).toMatch(/@media \(max-width:860px\)\{\.cust-head \.avatar-lg\{display:none\}\}/);
  expect(screen.getByTestId('pstat-accounts')).toHaveTextContent('2');
  expect(screen.getByTestId('pstat-follow')).toHaveTextContent('1');
  expect(screen.getByTestId('pstat-tags')).toHaveTextContent('2');
  expect(screen.getByTestId('pstat-created')).toHaveTextContent('2026-12-09');
  expect(screen.getByTestId('pstat-last-login')).toHaveTextContent('—');
  const side = document.querySelector('.cust-side') as HTMLElement;
  for (const id of ['cust-overview', 'cust-tags', 'cust-follow']) expect(within(side).getByTestId(id)).toBeInTheDocument();
  expect(within(document.querySelector('.cust-main') as HTMLElement).getByTestId('cust-accounts')).toBeInTheDocument();
  expect(await screen.findByTestId('crumb-tail')).toHaveTextContent('林小雨');
});

test('看板迷你趋势：7 个点连成一条线，纵向按最小到最大拉满（负数也行）；不到 2 个点不画', () => {
  expect(sparkPath([1, 2])).toBe('M0.00,26.00L100.00,2.00');
  expect(sparkPath([-5, -5, 5]).split('L')).toHaveLength(3);
  expect(sparkPath([3])).toBe('');
});

// 需求说明前端页第 4 节的尺寸规则按 shell.css 原文核对（改小就红）
function px(selector: string, prop: string): number {
  const esc = selector.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const m = shellCss.match(new RegExp(`(?:^|\\n|,)${esc}\\s*(?:,[^{]*)?\\{[^}]*?${prop}:(\\d+)px`));
  if (!m) throw new Error(`shell.css 里找不到 ${selector} 的 ${prop}`);
  return Number(m[1]);
}

test('列表页：搜索框 ≥ 196px、下拉 ≥ 122px；表单页最宽 720px；数字列右对齐', () => {
  expect(px('.filters .f-q', 'width')).toBeGreaterThanOrEqual(196);
  expect(px('.filters .f-sel', 'min-width')).toBeGreaterThanOrEqual(122);
  expect(px('.role-form', 'max-width')).toBe(720);
  expect(shellCss).toMatch(/\.ant-table-cell\.num\{text-align:right\}/);
});

test('顶栏（review 🟢4）：分配销售、销售跟进页自己有同名"搜客户"框，也不放全局搜索（名单少了哪一页这里就红）；别的页照常有', async () => {
  const SALES = { ...ME, name: '销售主管M', perms: ['KH-01', 'XS-02', 'XS-04'], dataScope: 'ALL' };
  for (const path of ['/assign', '/follow']) {
    loggedIn({}, SALES);
    const r = renderAt(path);
    await screen.findByTestId('top-crumbs', {}, LONG);
    await waitFor(() => expect(screen.getAllByRole('searchbox', { name: '搜客户号、邮箱、推广码（都要完整）或姓名开头' })).toHaveLength(1), LONG);
    expect(screen.queryByTestId('top-search')).toBeNull();
    r.unmount();
    vi.unstubAllGlobals();
  }
  loggedIn({}, SALES);
  renderAt('/home');
  await screen.findByTestId('top-crumbs', {}, LONG);
  expect(await screen.findByTestId('top-search', {}, LONG)).toBeInTheDocument();
});

const SUMMARY = '/api/admin/customers/7/summary';
const OWNERS = { '/api/admin/ib/accounts/5100231/owner': () => json({ owner: null }), '/api/admin/ib/accounts/5100232/owner': () => json({ owner: null }) };

test('界面改版 PR2 客户档案：关键数字加累计出金、MT5 净值（有账号没取到写几个）；右栏风险与限制（限制红、欠款 / 出金审批中橙，原因照原文防反转）；档案主体先出、summary 单独取', async () => {
  const f = loggedIn({
    '/api/admin/customers/7': () => json(DETAIL),
    ...OWNERS,
    [SUMMARY]: () => json({
      withdrawTotal: '12345.60',
      mt5: { count: 2, missing: 1, equity: '980.00' },
      risks: [
        { kind: 'RESTRICTION', type: 'WITHDRAWAL', reason: '疑似‮套利', since: '2026-12-10 09:00:00' },
        { kind: 'DEBT', amount: '12.00' },
        { kind: 'WITHDRAW_PENDING', count: 2, amount: '300.00' },
      ],
    }),
  }, OP);
  renderAt('/customers/7');
  expect(await screen.findByTestId('pstat-withdraw-total', {}, LONG)).toBeInTheDocument();
  await waitFor(() => expect(screen.getByTestId('pstat-withdraw-total')).toHaveTextContent('累计出金12,345.60'), LONG);
  expect(screen.getByTestId('pstat-mt5-equity')).toHaveTextContent('MT5 净值980.00有 1 个账号没取到');
  const risk = within(document.querySelector('.cust-side') as HTMLElement).getByTestId('cust-risk');
  const items = within(risk).getAllByTestId('risk-item');
  expect(items.map((x) => x.className)).toEqual(['bad', 'warn', 'warn']);
  expect(items[0]).toHaveTextContent('限制出金（2026-12-10 09:00:00 起，服务器时间）');
  expect(items[0].querySelector('bdi')).not.toBeNull();
  expect(items[1]).toHaveTextContent('钱包欠款 12.00 USDT');
  expect(items[2]).toHaveTextContent('出金审批中 2 笔，共 300.00 USDT');
  expect(f.mock.calls.filter(([u]) => u === SUMMARY)).toHaveLength(1);
});

test('界面改版 PR2 客户档案：没有 KH-15 不出 MT5 净值格；有 KH-15 没账号写"还没有交易账号"；没有风险写"没有风险或限制"；summary 取不到写"—"和"加载失败，点刷新重试"，点刷新再取', async () => {
  loggedIn({ '/api/admin/customers/7': () => json({ ...DETAIL, accounts: undefined }), [SUMMARY]: () => json({ withdrawTotal: '0.00', risks: [] }) }, { ...OP, perms: ['KH-01'] });
  const r = renderAt('/customers/7');
  await waitFor(() => expect(screen.getByTestId('pstat-withdraw-total')).toHaveTextContent('累计出金0.00'), LONG);
  expect(screen.queryByTestId('pstat-mt5-equity')).toBeNull();
  expect(screen.getByTestId('cust-risk-none')).toHaveTextContent('没有风险或限制');
  r.unmount();
  vi.unstubAllGlobals();
  loggedIn({ '/api/admin/customers/7': () => json({ ...DETAIL, accounts: [] }), [SUMMARY]: () => json({ withdrawTotal: '0.00', mt5: { count: 0, missing: 0, equity: '0.00' }, risks: [] }) }, OP);
  const r2 = renderAt('/customers/7');
  await waitFor(() => expect(screen.getByTestId('pstat-mt5-equity')).toHaveTextContent('MT5 净值0.00还没有交易账号'), LONG);
  r2.unmount();
  vi.unstubAllGlobals();
  let fail = true;
  loggedIn({ '/api/admin/customers/7': () => json(DETAIL), ...OWNERS, [SUMMARY]: () => (fail ? apiError(500, 'INTERNAL', 'x') : json({ withdrawTotal: '5.00', risks: [] })) }, OP);
  renderAt('/customers/7');
  await waitFor(() => expect(screen.getByTestId('pstat-withdraw-total')).toHaveTextContent('累计出金—加载失败，点刷新重试'), LONG);
  expect(screen.getByTestId('cust-risk')).toHaveTextContent('加载失败，点刷新重试');
  fail = false;
  await setupUser().click(screen.getByTestId('cust-risk-retry'));
  await waitFor(() => expect(screen.getByTestId('pstat-withdraw-total')).toHaveTextContent('累计出金5.00'), LONG);
  expect(screen.getByTestId('cust-risk-none')).toBeInTheDocument();
});

test('界面改版 PR2 客户列表：已认证卡下面写认证通过率（后端给的一位小数）；总数 0 时"—"；旧后端不给就不写', async () => {
  const r = loggedIn({ [LIST]: () => json({ ...page([]), stats: { verified: 1, verifiedRate: '33.3' } }), '/api/admin/customers/tags?size=50': () => json(page([])) }, OP);
  void r;
  const v = renderAt('/customers');
  await waitFor(() => expect(screen.getByTestId('kpi-verified')).toHaveTextContent('已认证1认证通过率 33.3%'), LONG);
  v.unmount();
  vi.unstubAllGlobals();
  loggedIn({ [LIST]: () => json({ ...page([]), stats: { verified: 0, verifiedRate: null } }), '/api/admin/customers/tags?size=50': () => json(page([])) }, OP);
  const v2 = renderAt('/customers');
  await waitFor(() => expect(screen.getByTestId('kpi-verified')).toHaveTextContent(/认证通过率 —$/), LONG);
  v2.unmount();
  vi.unstubAllGlobals();
  loggedIn({ [LIST]: () => json(page([])), '/api/admin/customers/tags?size=50': () => json(page([])) }, OP);
  renderAt('/customers');
  await waitFor(() => expect(screen.getByTestId('kpi-verified')).toHaveTextContent('已认证0'), LONG);
  expect(screen.getByTestId('kpi-verified')).not.toHaveTextContent('认证通过率');
});
