import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { AppRoutes } from '../App';
import i18n from '../i18n';
import { ME, mockApi, type Call, type Reply, gateFirstFetch } from '../test/mockApi';

// B3-5 门户「资金 · 划转」页：最多可转、提交体、成功提示、最近记录；钱和状态机由 crm-app 的 TransferDbTest 管。
vi.setConfig({ testTimeout: 30_000 });

const APPROVED = { status: 'APPROVED', canEdit: false, decidedAtUtc: '2026-12-17T08:00:00' };
const ACCOUNT = { login: 5100231, type: 'STANDARD', typeNameZh: '标准', typeNameEn: 'Standard', leverage: 100, balance: '200.00', credit: '0', status: 'ACTIVE', openedAt: null };
const ACCOUNT_B = { ...ACCOUNT, login: 5100232, balance: '0.00' };

function backend(routes: Record<string, Reply> = {}): Call[] {
  return mockApi({
    'GET /api/portal/auth/me': { body: ME },
    'GET /api/ping': { body: { serverDay: '2026-12-17', serverOffsetHours: 2 } },
    'GET /api/portal/kyc': { body: APPROVED },
    'GET /api/portal/accounts': { body: { accounts: [ACCOUNT], orders: [], paused: false, serverName: 'mt5-test' } },
    'GET /api/portal/accounts/types': { body: { items: [] } },
    'GET /api/portal/leverage': { body: { orders: [] } },
    'GET /api/portal/transfers': { body: { items: [] } },
    'GET /api/portal/transfers/max?login=5100231': { body: { balance: '200.00', marginFree: '150.00', inFlight: '0.00', max: '150.00' } },
    ...routes,
  });
}

function renderAt() {
  return render(
    <Providers>
      <MemoryRouter initialEntries={['/transfer']}>
        <AppRoutes />
      </MemoryRouter>
    </Providers>,
  );
}

beforeEach(async () => {
  localStorage.clear();
  await i18n.changeLanguage('zh-CN');
});
afterEach(() => vi.unstubAllGlobals());

test('AC-06-04 / AC-06-02 B3-5 划转页：切到 MT5→钱包显示最多可转，提交带 login/amount/requestId，成功提示并刷新记录', async () => {
  const calls = backend({
    'POST /api/portal/transfers/mt5-to-wallet': { body: { type: 'MT5_TO_WALLET', status: 'DONE', login: 5100231, amount: '10.00' } },
  });
  renderAt();
  expect(await screen.findByRole('heading', { level: 1, name: '划转' })).toBeInTheDocument();
  await waitFor(() => expect(screen.getByTestId('tr-account')).toBeInTheDocument());
  await userEvent.click(screen.getByText('MT5 → 钱包'));
  const max = await screen.findByTestId('tr-max');
  expect(max).toHaveTextContent('最多可转 150.00');
  const amount = screen.getByTestId('tr-amount') as HTMLInputElement;
  await userEvent.type(amount, '10');
  await userEvent.click(screen.getByTestId('tr-submit'));
  expect(await screen.findByTestId('tr-notice')).toHaveTextContent('划转已完成');
  const post = calls.find((c) => c.method === 'POST' && c.path === '/api/portal/transfers/mt5-to-wallet');
  expect(post?.body).toMatchObject({ login: 5100231, amount: '10.00' });
  expect(String((post?.body as { requestId?: string })?.requestId)).not.toBe('');
  await waitFor(() => expect(calls.filter((c) => c.method === 'GET' && c.path === '/api/portal/transfers')).toHaveLength(2));
});

test('crm-regression-fix-b#1 第 1 项：慢网下提交中按钮置灰、转圈，再点不发第二个请求；回来后恢复可点；提示写清"两个窗口各提交一次会算两笔"', async () => {
  const calls = backend({
    'POST /api/portal/transfers/wallet-to-mt5': { body: { type: 'WALLET_TO_MT5', status: 'DONE', login: 5100231, amount: '10.00' } },
  });
  // 慢网：POST 卡住，等测试放行
  const fast = globalThis.fetch;
  let release: () => void = () => {};
  const gate = new Promise<void>((r) => (release = r));
  vi.stubGlobal('fetch', async (input: RequestInfo | URL, init?: RequestInit) => {
    if (init?.method === 'POST') await gate;
    return fast(input, init);
  });
  renderAt();
  await waitFor(() => expect(screen.getByTestId('tr-account')).toBeInTheDocument());
  expect(screen.getByText('网络慢时连点，或失败后再点一次，都只算一笔；在两个窗口各提交一次，会算两笔。')).toBeInTheDocument();
  await userEvent.type(screen.getByTestId('tr-amount'), '10');
  const btn = screen.getByTestId('tr-submit');
  expect(btn).toBeEnabled();
  await userEvent.click(btn);
  await waitFor(() => expect(btn).toBeDisabled());
  expect(btn.className).toContain('ant-btn-loading');
  await userEvent.click(btn);
  release();
  expect(await screen.findByTestId('tr-notice')).toHaveTextContent('划转已完成');
  expect(calls.filter((c) => c.method === 'POST')).toHaveLength(1);
  await userEvent.type(screen.getByTestId('tr-amount'), '5');
  expect(btn).toBeEnabled();
});

test('AC-06-55 B3-5 划转页：金额超过最多可转，前端当场拦、不发请求', async () => {
  const calls = backend({
    'POST /api/portal/transfers/mt5-to-wallet': { body: { type: 'MT5_TO_WALLET', status: 'DONE', login: 5100231, amount: '200.00' } },
  });
  renderAt();
  await screen.findByRole('heading', { level: 1, name: '划转' });
  await userEvent.click(screen.getByText('MT5 → 钱包'));
  await screen.findByTestId('tr-max');
  const amount = screen.getByTestId('tr-amount') as HTMLInputElement;
  await userEvent.type(amount, '200');
  await userEvent.click(screen.getByTestId('tr-submit'));
  expect(await screen.findByTestId('tr-notice')).toHaveTextContent('现在最多可转 150.00');
  expect(calls.some((c) => c.method === 'POST' && c.path.startsWith('/api/portal/transfers/'))).toBe(false);
});

test('B3-6 账号互转页：选转出/转入账号，提交带 fromLogin/toLogin/amount/requestId，成功提示并刷新记录', async () => {
  const calls = backend({
    'GET /api/portal/accounts': { body: { accounts: [ACCOUNT, ACCOUNT_B], orders: [], paused: false, serverName: 'mt5-test' } },
    'POST /api/portal/transfers/account-to-account': { body: { type: 'TRANSFER_PARENT', status: 'DONE', login: 5100231, toLogin: 5100232, amount: '10.00' } },
  });
  renderAt();
  await screen.findByRole('heading', { level: 1, name: '划转' });
  await userEvent.click(screen.getByText('账号互转'));
  await waitFor(() => expect(screen.getByTestId('tr-account')).toBeInTheDocument());
  await waitFor(() => expect(screen.getByTestId('tr-to-account')).toHaveTextContent('5100232'));
  await userEvent.type(screen.getByTestId('tr-amount'), '10');
  await userEvent.click(screen.getByTestId('tr-submit'));
  expect(await screen.findByTestId('tr-notice')).toHaveTextContent('划转已完成');
  const post = calls.find((c) => c.method === 'POST' && c.path === '/api/portal/transfers/account-to-account');
  expect(post?.body).toMatchObject({ fromLogin: 5100231, toLogin: 5100232, amount: '10.00' });
  expect(String((post?.body as { requestId?: string })?.requestId)).not.toBe('');
});

test('crm-transfer-child-manual#1 互转第二段标失败等日对账：父单"处理中"那一行附"正在核对：金额仍冻结，财务会尽快处理。"，别的行不附；英文', async () => {
  const parent = { type: 'TRANSFER_PARENT', status: 'PROCESSING', login: 5100231, toLogin: 5100232, amount: '100.00', createdAt: '2026-12-17T07:00:00', updatedAt: '2026-12-17T07:40:00' };
  backend({
    'GET /api/portal/transfers': { body: { items: [{ ...parent, checking: true }, { ...parent, status: 'DONE', createdAt: '2026-12-16T07:00:00', updatedAt: '2026-12-16T07:00:00' }] } },
  });
  renderAt();
  const rows = await screen.findAllByTestId('tr-row');
  expect(rows).toHaveLength(2);
  expect(rows[0]).toHaveTextContent('处理中');
  expect(rows[0]).toHaveTextContent('正在核对：金额仍冻结，财务会尽快处理。');
  expect(rows[1]).not.toHaveTextContent('正在核对');
  expect(screen.getAllByTestId('tr-checking')).toHaveLength(1);
  await i18n.changeLanguage('en');
  await waitFor(() => expect(screen.getByTestId('tr-checking')).toHaveTextContent('Being checked: the amount is still frozen and our finance team will handle it.'));
});

test('crm-regression-fix-b#1 第 17 项：英文界面账号下拉写英文账户类型（Standard），不写"标准"', async () => {
  backend();
  await i18n.changeLanguage('en');
  renderAt();
  await waitFor(() => expect(screen.getByTestId('tr-account')).toBeInTheDocument());
  expect(screen.getByTestId('tr-account')).toHaveTextContent('5100231 · Standard');
  expect(screen.getByTestId('tr-account').textContent).not.toMatch(/[\u4e00-\u9fff]/);
});

// crm-latest-request#2：账号 5100231 的"最多可转"压住不回，换成 5100232 的先回来（77.00）；5100231 的（150.00）后回来不显示在 5100232 下
test('后发先至：换账号后，上一个账号的最多可转后回来不显示', async () => {
  backend({
    'GET /api/portal/accounts': { body: { accounts: [ACCOUNT, ACCOUNT_B], orders: [], paused: false, serverName: 'mt5-test' } },
    'GET /api/portal/transfers/max?login=5100232': { body: { balance: '90.00', marginFree: '80.00', inFlight: '0.00', max: '77.00' } },
  });
  const g = gateFirstFetch((u) => u.endsWith('/api/portal/transfers/max?login=5100231'));
  renderAt();
  await screen.findByRole('heading', { level: 1, name: '划转' });
  await waitFor(() => expect(screen.getByTestId('tr-account')).toBeInTheDocument());
  await userEvent.click(screen.getByText('MT5 → 钱包'));
  await waitFor(() => expect(g.sent()).toBe(1));
  await userEvent.click(within(screen.getByTestId('tr-account')).getByRole('combobox'));
  await userEvent.click(await screen.findByTitle(/5100232/));
  expect(await screen.findByTestId('tr-max')).toHaveTextContent('最多可转 77.00');
  g.release();
  await new Promise((r) => setTimeout(r, 100));
  expect(screen.getByTestId('tr-max')).toHaveTextContent('最多可转 77.00');
});
