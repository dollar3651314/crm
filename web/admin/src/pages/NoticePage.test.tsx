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
  page: 1,
  size: 10,
  asOf: 99,
  stats: { all: items.length, unread: items.filter((x) => !(x as { read: boolean }).read).length, today: 1, from: '2026-11-11', to: '2026-12-10' },
  ...over,
});
const LIST = '/api/admin/notices?page=1&size=10&sort=desc';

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
  expect(await screen.findByText('你发起的 测试审批 APR-2026-0001 已通过', {}, LONG)).toBeInTheDocument();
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
  expect(within(table).getByText('你发起的 测试审批 APR-2026-0006 被驳回：资料不全')).toBeInTheDocument();
  const unread = within(table).getByText('你发起的 测试审批 APR-2026-0005 已通过');
  expect(unread.closest('tr')).toHaveClass('nt-unread');
  expect(within(table).getByText('你发起的 测试审批 APR-2026-0006 被驳回：资料不全').closest('tr')).not.toHaveClass('nt-unread');
  const before = f.mock.calls.filter(([u]) => u === '/api/admin/notices/badge').length;
  await setupUser().click(unread);
  await vi.waitFor(() => expect(screen.getByTestId('where')).toHaveTextContent('/approvals/5'), LONG);
  expect(bodyOf(f, '/api/admin/notices/5/read')).toEqual([{}]);
  await vi.waitFor(() => expect(f.mock.calls.filter(([u]) => u === '/api/admin/notices/badge').length).toBeGreaterThan(before), LONG);
});

test('点已读的一条：不再发标已读，直接打开', async () => {
  const f = loggedIn({ [LIST]: () => json(page([e39(6, { read: true })])), '/api/admin/approvals/6': () => apiError(404, 'NOT_FOUND') });
  renderAt('/notices');
  await setupUser().click(await screen.findByText('你发起的 测试审批 APR-2026-0006 已通过', {}, LONG));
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

test('没有未读时不显示"全部标已读"；空列表显示"没有通知"和默认近 30 天的说明', async () => {
  loggedIn({ [LIST]: () => json(page([])) });
  renderAt('/notices');
  expect(await screen.findByText('没有通知', {}, LONG)).toBeInTheDocument();
  expect(screen.getByText('默认看近 30 天（2026-11-11 至 2026-12-10，服务器日期）')).toBeInTheDocument();
  expect(screen.queryByTestId('read-all')).toBeNull();
});

test('LB-5 分页：第 2 页带上第 1 页拿到的快照号 asOf；底部"共 N 条 · 第 x / y 页"', async () => {
  const items = Array.from({ length: 10 }, (_, i) => e39(i + 1, { read: true }));
  const p2 = '/api/admin/notices?page=2&size=10&sort=desc&asOf=99';
  const f = loggedIn({ [LIST]: () => json(page(items, { total: 23 })), [p2]: () => json(page([e39(11, { read: true })], { total: 23, page: 2 })) });
  renderAt('/notices');
  expect(await screen.findByText('共 23 条 · 第 1 / 3 页', {}, LONG)).toBeInTheDocument();
  await setupUser().click(screen.getByTitle('2'));
  expect(await screen.findByText('你发起的 测试审批 APR-2026-00011 已通过', {}, LONG)).toBeInTheDocument();
  expect(f.mock.calls.some(([u]) => u === p2)).toBe(true);
});

test('LB-6 Q8 筛选只在这次浏览器会话里记：换页回来还在；回到登录页就清掉', async () => {
  const typed = '/api/admin/notices?page=1&size=10&sort=desc&type=APPROVAL';
  const f = loggedIn({ [LIST]: () => json(page([])), [typed]: () => json(page([])) });
  const { unmount } = renderAt('/notices');
  const user = setupUser();
  await screen.findByText('没有通知', {}, LONG);
  await user.click(screen.getByRole('combobox', { name: '类型' }));
  await user.click(await screen.findByTitle('审批', {}, LONG));
  await vi.waitFor(() => expect(f.mock.calls.some(([u]) => u === typed)).toBe(true), LONG);
  unmount();
  f.mockClear();
  const r2 = renderAt('/notices');
  await screen.findByText('没有通知', {}, LONG);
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
  await screen.findByText('没有通知', {}, LONG);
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
    expect(await screen.findByText('你发起的 测试审批 APR-2026-0001 已通过', {}, LONG)).toBeInTheDocument();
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

test('后端拒绝（例如日期范围超过 12 个月）：显示错误码对应的话', async () => {
  loggedIn({ [LIST]: () => apiError(400, 'RANGE_TOO_LONG') });
  renderAt('/notices');
  expect(await screen.findByTestId('error', {}, LONG)).toHaveTextContent('日期范围最长 12 个月，请缩短');
});

test('测试管理员不取铃铛未读数（没有员工号）', async () => {
  const f = loggedIn({}, { ...ME, testAdmin: true });
  renderAt('/home');
  await screen.findByRole('link', { name: '通知中心（0 条未读）' }, LONG);
  expect(f.mock.calls.some(([u]) => u === '/api/admin/notices/badge')).toBe(false);
});
