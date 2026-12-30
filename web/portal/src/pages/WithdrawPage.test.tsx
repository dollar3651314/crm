import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { AppRoutes } from '../App';
import i18n from '../i18n';
import { ME, mockApi, type Call } from '../test/mockApi';

// B4-1 门户出金页：验证码、金额、地址、请求编号、付款处理中提示、记录和撤回入口；钱和状态机由 crm-app 的契约 C / 出金测试管。
vi.setConfig({ testTimeout: 30_000 });

const ADDRESS = 'Tvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv';
const ROW = {
  requestId: 'req-1', status: 'PAYING', statusText: '付款处理中', chain: 'TRC20', address: ADDRESS,
  amount: '100.00', fee: '0.00', currency: 'USDT', txHash: null, createdAt: '2026-12-18T08:00:00', sentAt: null,
};

function backend(routes: Record<string, Parameters<typeof mockApi>[0][string]> = {}): Call[] {
  return mockApi({
    'GET /api/portal/auth/me': { body: ME },
    'GET /api/ping': { body: { serverDay: '2026-12-18', serverOffsetHours: 2 } },
    'GET /api/portal/withdrawals': { body: { items: [] } },
    'GET /api/portal/withdrawals/quote?chain=TRC20': { body: { chain: 'TRC20', available: '500.00', min: '10.00', max: '50000.00', fee: '0.00', currency: 'USDT' } },
    'GET /api/portal/withdrawals/quote?chain=ERC20': { body: { chain: 'ERC20', available: '500.00', min: '10.00', max: '50000.00', fee: '0.00', currency: 'USDT' } },
    'POST /api/portal/auth/code': { body: { sent: true } },
    ...routes,
  });
}

function renderAt() {
  return render(<Providers><MemoryRouter initialEntries={['/withdraw']}><AppRoutes /></MemoryRouter></Providers>);
}

beforeEach(async () => { localStorage.clear(); await i18n.changeLanguage('zh-CN'); });
afterEach(() => vi.unstubAllGlobals());

test('B4-1 门户出金页：显示可用，提交带 chain/address/amount/code/requestId，成功后提示付款处理中', async () => {
  const calls = backend({
    'GET /api/portal/withdrawals': { body: { items: [] } },
    'POST /api/portal/withdrawals': { body: ROW },
  });
  renderAt();
  expect(await screen.findByRole('heading', { level: 1, name: '出金' })).toBeInTheDocument();
  expect(await screen.findByTestId('wd-quote')).toHaveTextContent('可用 500.00');
  await userEvent.type(screen.getByTestId('wd-address'), ADDRESS);
  await userEvent.type(screen.getByTestId('wd-amount'), '100');
  await userEvent.type(screen.getByTestId('wd-code'), '123456');
  await userEvent.click(screen.getByTestId('wd-send-code'));
  await waitFor(() => expect(calls.some((c) => c.method === 'POST' && c.path === '/api/portal/auth/code')).toBe(true));
  await userEvent.click(screen.getByTestId('wd-submit'));
  expect(await screen.findByTestId('wd-notice')).toHaveTextContent('付款处理中');
  const post = calls.find((c) => c.method === 'POST' && c.path === '/api/portal/withdrawals');
  expect(post?.body).toMatchObject({ chain: 'TRC20', address: ADDRESS, amount: '100.00', code: '123456' });
  expect(String((post?.body as { requestId?: string })?.requestId)).not.toBe('');
});

test('B4-1 门户出金页：没有验证码不发请求；可选记录里的“撤回”', async () => {
  const calls = backend({
    'GET /api/portal/withdrawals': { body: { items: [{ ...ROW, status: 'PENDING', statusText: '待审批' }] } },
    'POST /api/portal/withdrawals': { body: ROW },
    'POST /api/portal/withdrawals/req-1/cancel': { body: { ...ROW, status: 'FAILED', statusText: '已驳回' } },
  });
  renderAt();
  await screen.findByTestId('wd-quote');
  await userEvent.type(screen.getByTestId('wd-address'), ADDRESS);
  await userEvent.type(screen.getByTestId('wd-amount'), '100');
  await userEvent.click(screen.getByTestId('wd-submit'));
  expect(await screen.findByTestId('wd-notice')).toHaveTextContent('请填写验证码');
  expect(calls.some((c) => c.method === 'POST' && c.path === '/api/portal/withdrawals')).toBe(false);
  await userEvent.click(await screen.findByTestId('wd-cancel'));
  await waitFor(() => expect(calls.some((c) => c.method === 'POST' && c.path === '/api/portal/withdrawals/req-1/cancel')).toBe(true));
});

test('🟡14 出金记录：审批驳回写"已驳回"、付款失败退回写"付款失败，已退回钱包"，和资金记录同一个说法（不用服务端兜底文字）', async () => {
  backend({
    'GET /api/portal/withdrawals': { body: { items: [
      { ...ROW, requestId: 'r-rej', status: 'REJECTED', statusText: '' },
      { ...ROW, requestId: 'r-ref', status: 'REFUNDED', statusText: '' },
    ] } },
  });
  renderAt();
  const list = await screen.findByText('已驳回');
  expect(list).toBeInTheDocument();
  expect(screen.getByText('付款失败，已退回钱包')).toBeInTheDocument();
  expect(screen.queryByText('已拒绝')).toBeNull();
});

test('AC-05-08 提交响应超时：提示结果不明、按请求编号显示真实状态、没有再提交一笔', async () => {
  let historyCalls = 0;
  const calls = backend({
    'GET /api/portal/withdrawals': () => ({
      body: { items: historyCalls++ === 0 ? [] : [{ ...ROW, status: 'PAYING', statusText: '付款处理中' }] },
    }),
    'POST /api/portal/withdrawals': () => { throw new DOMException('timeout', 'AbortError'); },
  });
  renderAt();
  await screen.findByTestId('wd-quote');
  await userEvent.type(screen.getByTestId('wd-address'), ADDRESS);
  await userEvent.type(screen.getByTestId('wd-amount'), '100');
  await userEvent.type(screen.getByTestId('wd-code'), '123456');
  await userEvent.click(screen.getByTestId('wd-submit'));
  expect(await screen.findByTestId('wd-notice')).toHaveTextContent('结果不明');
  await waitFor(() => expect(screen.getByText('付款处理中')).toBeInTheDocument());
  expect(calls.filter((c) => c.method === 'POST' && c.path === '/api/portal/withdrawals')).toHaveLength(1);
});

test('AC-05-53 改邮箱后 24 小时内：提交提示“改邮箱后 24 小时内不能出金”（小时数取后端回的 hours）；英文界面同样提示', async () => {
  const calls = backend({
    'GET /api/portal/withdrawals': { body: { items: [] } },
    'POST /api/portal/withdrawals': { status: 409, body: { code: 'WITHDRAW_EMAIL_CHANGED', message: '改邮箱后 24 小时内不能出金', hours: 24 } },
  });
  renderAt();
  await screen.findByTestId('wd-quote', {}, { timeout: 10_000 });
  await userEvent.type(screen.getByTestId('wd-address'), ADDRESS);
  await userEvent.type(screen.getByTestId('wd-amount'), '100');
  await userEvent.type(screen.getByTestId('wd-code'), '123456');
  await userEvent.click(screen.getByTestId('wd-submit'));
  expect(await screen.findByTestId('wd-notice')).toHaveTextContent('改邮箱后 24 小时内不能出金');
  expect(calls.filter((c) => c.method === 'POST' && c.path === '/api/portal/withdrawals')).toHaveLength(1);

  await i18n.changeLanguage('en');
  await userEvent.click(screen.getByTestId('wd-submit'));
  await waitFor(() => expect(screen.getByTestId('wd-notice')).toHaveTextContent('Withdrawals are unavailable for 24 hours after an email change.'));
});

test('AC-05-06 被限制出金：提交提示“暂不能出金，请联系客服”', async () => {
  const calls = backend({
    'GET /api/portal/withdrawals': { body: { items: [] } },
    'POST /api/portal/withdrawals': { status: 409, body: { code: 'WITHDRAW_RESTRICTED', message: '暂不能出金，请联系客服' } },
  });
  renderAt();
  await screen.findByTestId('wd-quote');
  await userEvent.type(screen.getByTestId('wd-address'), ADDRESS);
  await userEvent.type(screen.getByTestId('wd-amount'), '100');
  await userEvent.type(screen.getByTestId('wd-code'), '123456');
  await userEvent.click(screen.getByTestId('wd-submit'));
  expect(await screen.findByTestId('wd-notice')).toHaveTextContent('暂不能出金，请联系客服');
  expect(calls.some((c) => c.method === 'POST' && c.path === '/api/portal/withdrawals')).toBe(true);
});
