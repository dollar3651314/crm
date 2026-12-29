import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, useLocation } from 'react-router-dom';
import { Providers } from '../Providers';
import { AppRoutes } from '../App';
import i18n from '../i18n';
import { ME, mockApi, type Reply } from '../test/mockApi';

// crm-proto-gap#1 第 2 项：门户「消息」页（原型 messages；说明书 32 TZ-1 未读红点、TZ-8 标已读）、顶栏铃铛、手机底部"消息"、首页"去看消息"
vi.setConfig({ testTimeout: 30_000 });

function Where() {
  const loc = useLocation();
  return <output data-testid="where">{loc.pathname}</output>;
}

function renderAt(path: string) {
  return render(
    <Providers>
      <MemoryRouter initialEntries={[path]}>
        <AppRoutes />
        <Where />
      </MemoryRouter>
    </Providers>,
  );
}

const ITEMS = [
  { titleZh: '入金到账', titleEn: 'Deposit received', bodyZh: '你的入金 100.00 USDT 已到账。', bodyEn: 'Your deposit of 100.00 USDT has been credited.', createdAt: '2027-01-05T09:00:00.123', unread: true },
  { titleZh: '认证已通过', titleEn: 'Verification approved', bodyZh: '你的身份认证已通过。', bodyEn: 'Your identity is verified.', createdAt: '2027-01-04T09:00:00', unread: true },
  { titleZh: '出金完成', titleEn: 'Withdrawal completed', bodyZh: '出金 30.00 已完成。', bodyEn: 'Withdrawal of 30.00 completed.', createdAt: '2027-01-03T09:00:00', unread: false },
];

function backend(routes: Record<string, Reply> = {}) {
  let unread = 2;
  return mockApi({
    'GET /api/portal/auth/me': { body: ME },
    'GET /api/portal/kyc': { body: { status: 'NONE', canEdit: true } },
    'GET /api/ping': { body: { serverDay: '2027-01-05', serverOffsetHours: 2 } },
    'GET /api/portal/notices/unread': () => ({ body: { unread } }),
    'GET /api/portal/notices': { body: { items: ITEMS, unread: 2, max: 200 } },
    'POST /api/portal/notices/read': () => {
      unread = 0;
      return { body: { marked: 2, unread: 0 } };
    },
    ...routes,
  });
}

beforeEach(async () => {
  localStorage.clear();
  await i18n.changeLanguage('zh-CN');
});

test('有未读：首页"你有 2 条未读消息 / 去看消息"、顶栏铃铛和底部"消息"都有红点 2 → 点"去看消息"进消息页，未读的带"新"、按最新在前；打开后标已读（带最新那条的时间），红点清掉', async () => {
  const calls = backend();
  renderAt('/');
  expect(await screen.findByTestId('home-unread')).toHaveTextContent('你有 2 条未读消息');
  expect(screen.getByTestId('bell-unread')).toHaveTextContent('2');
  expect(screen.getByTestId('tab-unread')).toHaveTextContent('2');
  expect(screen.getByTestId('bell')).toHaveAccessibleName('消息（2 条未读）');
  await userEvent.click(screen.getByTestId('home-messages'));
  await waitFor(() => expect(screen.getByTestId('where')).toHaveTextContent('/messages'));
  const list = await screen.findByTestId('msg-list');
  const rows = within(list).getAllByTestId('msg-item');
  expect(rows.map((r) => r.querySelector('.msg-title b')?.textContent)).toEqual(['入金到账', '认证已通过', '出金完成']);
  expect(within(rows[0]).getByTestId('msg-new')).toHaveTextContent('新');
  expect(within(rows[1]).getByTestId('msg-new')).toBeInTheDocument();
  expect(within(rows[2]).queryByTestId('msg-new')).toBeNull();
  expect(rows[0]).toHaveTextContent('你的入金 100.00 USDT 已到账。');
  expect(rows[0]).toHaveTextContent('2027-01-05 09:00:00');
  await waitFor(() => expect(calls.find((c) => c.path === '/api/portal/notices/read')?.body).toEqual({ upTo: '2027-01-05T09:00:00.123' }));
  await waitFor(() => expect(screen.queryByTestId('bell-unread')).toBeNull());
  expect(screen.queryByTestId('tab-unread')).toBeNull();
  // "新"标记这次照样显示（下次进才没有）
  expect(within(rows[0]).getByTestId('msg-new')).toBeInTheDocument();
});

test('全部已读：不发标已读请求、没有红点、首页没有"去看消息"', async () => {
  const calls = backend({
    'GET /api/portal/notices/unread': { body: { unread: 0 } },
    'GET /api/portal/notices': { body: { items: [ITEMS[2]], unread: 0, max: 200 } },
  });
  renderAt('/');
  await screen.findByTestId('kyc-state');
  expect(screen.queryByTestId('home-unread')).toBeNull();
  expect(screen.queryByTestId('bell-unread')).toBeNull();
  await userEvent.click(screen.getByTestId('bell'));
  expect(await screen.findByTestId('msg-list')).toBeInTheDocument();
  expect(calls.some((c) => c.path === '/api/portal/notices/read')).toBe(false);
});

test('没有消息：空状态写"认证结果、入金到账、出金结果都会发到这里和邮箱"；接口出错给重试', async () => {
  backend({ 'GET /api/portal/notices': { body: { items: [], unread: 0, max: 200 } }, 'GET /api/portal/notices/unread': { body: { unread: 0 } } });
  renderAt('/messages');
  expect(await screen.findByTestId('msg-empty')).toHaveTextContent('认证结果、入金到账、出金结果都会发到这里和邮箱。');
});

test('接口出错：显示出错和重试，不当成没有消息', async () => {
  backend({ 'GET /api/portal/notices': { status: 500, body: { code: 'INTERNAL' } } });
  renderAt('/messages');
  expect(await screen.findByRole('button', { name: /重试/ })).toBeInTheDocument();
  expect(screen.queryByTestId('msg-empty')).toBeNull();
});

test('英文界面：标题、正文按门户语言', async () => {
  backend();
  await i18n.changeLanguage('en');
  renderAt('/messages');
  const list = await screen.findByTestId('msg-list');
  expect(screen.getByRole('heading', { level: 1, name: 'Messages' })).toBeInTheDocument();
  expect(within(list).getAllByTestId('msg-item')[0]).toHaveTextContent('Your deposit of 100.00 USDT has been credited.');
  expect(within(list).getAllByTestId('msg-new')[0]).toHaveTextContent('New');
});
