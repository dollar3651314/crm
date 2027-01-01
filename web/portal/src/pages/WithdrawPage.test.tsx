import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { AppRoutes } from '../App';
import i18n from '../i18n';
import { ME, mockApi, type Call, gateFirstFetch } from '../test/mockApi';
import { twoDecimals } from './WithdrawPage';

// B4-1 门户出金页：验证码、金额、地址、请求编号、付款处理中提示、记录和撤回入口；钱和状态机由 crm-app 的契约 C / 出金测试管。
vi.setConfig({ testTimeout: 30_000 });

const ADDRESS = 'TPL3gGZGY7JtWyEh512vRhYyYFTLPgWcxu';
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
    'GET /api/portal/withdrawals': { body: { items: [{ ...ROW, status: 'REVIEWING', statusText: '待审批' }] } },
    'POST /api/portal/withdrawals': { body: ROW },
    'POST /api/portal/withdrawals/req-1/cancel': { body: { ...ROW, status: 'CANCELLED', statusText: '已撤回' } },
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
      { ...ROW, requestId: 'r-ref', status: 'PAY_FAILED', statusText: '' },
    ] } },
  });
  renderAt();
  const list = await screen.findByText('已驳回');
  expect(list).toBeInTheDocument();
  expect(screen.getByText('付款失败，已退回钱包')).toBeInTheDocument();
  expect(screen.queryByText('已拒绝')).toBeNull();
});

test('crm-batch-b#1（遗留 资金 B10）：接口回对外状态码，付款结果不明（UNCONFIRMED）出提示、待审批（REVIEWING）能撤回，都按对外码显示文字', async () => {
  backend({
    'GET /api/portal/withdrawals': { body: { items: [
      { ...ROW, requestId: 'r-unk', status: 'UNCONFIRMED', statusText: '' },
      { ...ROW, requestId: 'r-rev', status: 'REVIEWING', statusText: '' },
    ] } },
  });
  renderAt();
  expect(await screen.findByTestId('wd-unknown')).toBeInTheDocument();
  expect(screen.getByText('待审批')).toBeInTheDocument();
  expect(screen.getAllByTestId('wd-cancel')).toHaveLength(1);
  expect(screen.queryByText('UNCONFIRMED')).toBeNull();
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

test('crm-a-batch#3（B6-11b ⑥）地址已停用：门户按自己的文案提示（不照搬后端原文），中英都有', async () => {
  backend({
    'GET /api/portal/withdrawals': { body: { items: [] } },
    'POST /api/portal/withdrawals': { status: 409, body: { code: 'WITHDRAW_ADDRESS_BLOCKED', message: '后端原文' } },
  });
  renderAt();
  await screen.findByTestId('wd-quote');
  await userEvent.type(screen.getByTestId('wd-address'), ADDRESS);
  await userEvent.type(screen.getByTestId('wd-amount'), '100');
  await userEvent.type(screen.getByTestId('wd-code'), '123456');
  await userEvent.click(screen.getByTestId('wd-submit'));
  expect(await screen.findByTestId('wd-notice')).toHaveTextContent('这个收款地址已停用，不能再出金到它。请换一个地址');
  expect(screen.getByTestId('wd-notice')).not.toHaveTextContent('后端原文');
  await i18n.changeLanguage('en');
  await userEvent.click(screen.getByTestId('wd-submit'));
  await waitFor(() => expect(screen.getByTestId('wd-notice')).toHaveTextContent('This payout address has been disabled'));
  await i18n.changeLanguage('zh-CN');
});

test('crm-a-batch#3#2（#293 审查 🟡3）：TRC20 地址抄错一位（字符、长度都对，校验位不对）前端就拦，不发请求；后端回 ADDRESS_INVALID 时提示"收款地址不对"，不是"操作没有成功"，中英都有', async () => {
  const calls = backend({ 'GET /api/portal/withdrawals': { body: { items: [] } }, 'POST /api/portal/withdrawals': { body: ROW } });
  renderAt();
  await screen.findByTestId('wd-quote');
  const typo = ADDRESS.slice(0, 10) + (ADDRESS[10] === 'a' ? 'b' : 'a') + ADDRESS.slice(11);
  for (const bad of [typo, 'Tvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv']) {
    await userEvent.clear(screen.getByTestId('wd-address'));
    await userEvent.type(screen.getByTestId('wd-address'), bad);
    await userEvent.clear(screen.getByTestId('wd-amount'));
    await userEvent.type(screen.getByTestId('wd-amount'), '100');
    await userEvent.clear(screen.getByTestId('wd-code'));
    await userEvent.type(screen.getByTestId('wd-code'), '123456');
    await userEvent.click(screen.getByTestId('wd-submit'));
    await waitFor(() => expect(screen.getByTestId('wd-notice')).toHaveTextContent('TRC20 地址格式不对'));
  }
  expect(calls.some((c) => c.method === 'POST' && c.path === '/api/portal/withdrawals')).toBe(false);
});

test('crm-a-batch#3#2（#293 审查 🟡3）：后端回 400 ADDRESS_INVALID（前端没拦住的情况）→ 门户按自己的文案提示，中英都有', async () => {
  backend({
    'GET /api/portal/withdrawals': { body: { items: [] } },
    'POST /api/portal/withdrawals': { status: 400, body: { code: 'ADDRESS_INVALID', message: '后端原文' } },
  });
  renderAt();
  await screen.findByTestId('wd-quote');
  await userEvent.type(screen.getByTestId('wd-address'), ADDRESS);
  await userEvent.type(screen.getByTestId('wd-amount'), '100');
  await userEvent.type(screen.getByTestId('wd-code'), '123456');
  await userEvent.click(screen.getByTestId('wd-submit'));
  expect(await screen.findByTestId('wd-notice')).toHaveTextContent('收款地址不对，请核对网络和地址');
  expect(screen.getByTestId('wd-notice')).not.toHaveTextContent('操作没有成功');
  await i18n.changeLanguage('en');
  await userEvent.click(screen.getByTestId('wd-submit'));
  await waitFor(() => expect(screen.getByTestId('wd-notice')).toHaveTextContent('This is not a valid payout address'));
  await i18n.changeLanguage('zh-CN');
});

test('X11 前端先校验金额和地址：0、负数、文字、3 位小数、低于下限、超过单笔上限、超过可用、地址格式错都不发请求（不用掉验证码），各有提示', async () => {
  const calls = backend({ 'GET /api/portal/withdrawals': { body: { items: [] } }, 'POST /api/portal/withdrawals': { body: ROW } });
  renderAt();
  await screen.findByTestId('wd-quote');
  await userEvent.type(screen.getByTestId('wd-code'), '123456');
  const addr = screen.getByTestId('wd-address');
  const amt = screen.getByTestId('wd-amount');
  const tryWith = async (address: string, amount: string, text: string) => {
    await userEvent.clear(addr);
    await userEvent.type(addr, address);
    await userEvent.clear(amt);
    if (amount) await userEvent.type(amt, amount);
    await userEvent.click(screen.getByTestId('wd-submit'));
    await waitFor(() => expect(screen.getByTestId('wd-notice')).toHaveTextContent(text));
    expect(amt).toHaveValue(amount); // 不把 0 / 负数偷偷改成 0.01
  };
  await tryWith('T123', '100', 'TRC20 地址格式不对');
  await tryWith(`0x${'a'.repeat(40)}`, '100', 'TRC20 地址格式不对'); // ERC20 的地址填在 TRC20 下
  await tryWith(ADDRESS, '0', '请输入大于 0 的金额');
  await tryWith(ADDRESS, '-5', '请输入大于 0 的金额');
  await tryWith(ADDRESS, 'abc', '请输入大于 0 的金额');
  await tryWith(ADDRESS, '', '请输入大于 0 的金额');
  await tryWith(ADDRESS, '12.345', '金额最多两位小数');
  await tryWith(ADDRESS, '9.99', '单笔最少 10.00 USDT');
  await tryWith(ADDRESS, '50000.01', '单笔最多 50000.00 USDT');
  await tryWith(ADDRESS, '500.01', '可用余额只有 500.00');
  expect(calls.some((c) => c.method === 'POST' && c.path === '/api/portal/withdrawals')).toBe(false);
  // 边界值放行：正好是下限、正好是可用
  await userEvent.clear(amt);
  await userEvent.type(amt, '10');
  await userEvent.click(screen.getByTestId('wd-submit'));
  await waitFor(() => expect(screen.getByTestId('wd-notice')).toHaveTextContent('付款处理中'));
  const posts = calls.filter((c) => c.method === 'POST' && c.path === '/api/portal/withdrawals');
  expect(posts[posts.length - 1]?.body).toMatchObject({ amount: '10.00' });
}, 120_000); // 十几次输入 + 点击，整套一起跑时慢

test('X11 ERC20：0x + 40 位十六进制的地址放行，TRC20 地址拦下', async () => {
  const calls = backend({ 'GET /api/portal/withdrawals': { body: { items: [] } }, 'POST /api/portal/withdrawals': { body: ROW } });
  renderAt();
  await screen.findByTestId('wd-quote');
  await userEvent.click(screen.getByRole('combobox'));
  await userEvent.click(await screen.findByTitle('ERC20'));
  await screen.findByTestId('wd-quote');
  await userEvent.type(screen.getByTestId('wd-address'), ADDRESS);
  await userEvent.type(screen.getByTestId('wd-amount'), '100');
  await userEvent.type(screen.getByTestId('wd-code'), '123456');
  await userEvent.click(screen.getByTestId('wd-submit'));
  expect(await screen.findByTestId('wd-notice')).toHaveTextContent('ERC20 地址格式不对');
  expect(calls.some((c) => c.method === 'POST' && c.path === '/api/portal/withdrawals')).toBe(false);
  await userEvent.clear(screen.getByTestId('wd-address'));
  await userEvent.type(screen.getByTestId('wd-address'), `0x${'aB3'.repeat(13)}c`);
  await userEvent.click(screen.getByTestId('wd-submit'));
  await waitFor(() => expect(screen.getByTestId('wd-notice')).toHaveTextContent('付款处理中'));
  expect(calls.find((c) => c.method === 'POST' && c.path === '/api/portal/withdrawals')?.body).toMatchObject({ chain: 'ERC20' });
});

test('冷却期：发码回 429 时按 retryAfter 倒计时、按钮置灰', async () => {
  backend({ 'POST /api/portal/auth/code': { status: 429, body: { code: 'TOO_FREQUENT', retryAfter: 42 } } });
  renderAt();
  await screen.findByTestId('wd-quote');
  await userEvent.click(screen.getByTestId('wd-send-code'));
  expect(await screen.findByTestId('wd-notice')).toHaveTextContent('操作太频繁');
  expect(screen.getByTestId('wd-send-code')).toHaveTextContent(/4[12] 秒后重发/);
  expect(screen.getByTestId('wd-send-code')).toBeDisabled();
});

test('#263 审查遗留（Amos 12-30 定）：冷却超过 120 秒按"约 N 分钟"显示（向上取整），120 秒以内按秒', async () => {
  backend({ 'POST /api/portal/auth/code': { status: 429, body: { code: 'TOO_FREQUENT', retryAfter: 125 } } });
  renderAt();
  await screen.findByTestId('wd-quote');
  await userEvent.click(screen.getByTestId('wd-send-code'));
  expect(await screen.findByTestId('wd-send-code')).toHaveTextContent('约 3 分钟后重发');
  expect(screen.getByTestId('wd-send-code')).toBeDisabled();
});

test('#263 审查 🟡2：出金提交限次 429 提示讲清每分钟几次、被拒的也算', async () => {
  backend({ 'POST /api/portal/withdrawals': { status: 429, body: { code: 'WITHDRAW_RATE_LIMITED', limit: 3, retryAfter: 40 } } });
  renderAt();
  await screen.findByTestId('wd-quote');
  await userEvent.type(screen.getByTestId('wd-address'), ADDRESS);
  await userEvent.type(screen.getByTestId('wd-amount'), '100');
  await userEvent.type(screen.getByTestId('wd-code'), '123456');
  await userEvent.click(screen.getByTestId('wd-submit'));
  expect(await screen.findByTestId('wd-notice')).toHaveTextContent('每分钟最多提交 3 次出金，被金额、地址等规则拒绝的提交也算一次。请 1 分钟后再试');
  // #267 审查 🟡1：验证码填错先被核码拦下、不计次数；码可能在这 1 分钟里过期，不能说"不用重新发"
  expect(screen.getByTestId('wd-notice')).not.toHaveTextContent('填错');
  expect(screen.getByTestId('wd-notice')).not.toHaveTextContent('不用重新发');
});

test('#263 审查 🟡4：金额按校验过的原文规范成两位小数发出，不经 Number 转换', async () => {
  const calls = backend({ 'POST /api/portal/withdrawals': { body: ROW } });
  renderAt();
  await screen.findByTestId('wd-quote');
  await userEvent.type(screen.getByTestId('wd-address'), ADDRESS);
  await userEvent.type(screen.getByTestId('wd-amount'), '0012.5');
  await userEvent.type(screen.getByTestId('wd-code'), '123456');
  await userEvent.click(screen.getByTestId('wd-submit'));
  await waitFor(() => expect(calls.some((c) => c.method === 'POST' && c.path === '/api/portal/withdrawals')).toBe(true));
  expect(calls.find((c) => c.method === 'POST' && c.path === '/api/portal/withdrawals')?.body).toMatchObject({ amount: '12.50' });
});

test('#263 审查 🟡4：twoDecimals 不丢精度', () => {
  expect(twoDecimals('9999999999.99')).toBe('9999999999.99');
  expect(twoDecimals('12345678901234567')).toBe('12345678901234567.00');
  expect(twoDecimals('0.5')).toBe('0.50');
  expect(twoDecimals('007')).toBe('7.00');
  expect(twoDecimals('10.1')).toBe('10.10');
});

test('冷却期：不是 429 的发码失败不进入倒计时', async () => {
  backend({ 'POST /api/portal/auth/code': { status: 503, body: { code: 'LIMITER_UNAVAILABLE' } } });
  renderAt();
  await screen.findByTestId('wd-quote');
  await userEvent.click(screen.getByTestId('wd-send-code'));
  expect(await screen.findByTestId('wd-notice')).toHaveTextContent('系统繁忙');
  expect(screen.getByTestId('wd-send-code')).toHaveTextContent('发送验证码');
  expect(screen.getByTestId('wd-send-code')).toBeEnabled();
});

// crm-latest-request#2：TRC20 的报价压住不回，切到 ERC20 的先回来（可用 321.00）；TRC20 的（可用 500.00）后回来不显示在 ERC20 下
test('后发先至：切网络后，上一个网络的报价后回来不显示', async () => {
  backend({
    'GET /api/portal/withdrawals/quote?chain=ERC20': { body: { chain: 'ERC20', available: '321.00', min: '10.00', max: '50000.00', fee: '0.00', currency: 'USDT' } },
  });
  const g = gateFirstFetch((u) => u.endsWith('/api/portal/withdrawals/quote?chain=TRC20'));
  renderAt();
  await waitFor(() => expect(g.sent()).toBe(1));
  await userEvent.click(within(await screen.findByTestId('wd-chain')).getByRole('combobox'));
  await userEvent.click(await screen.findByTitle('ERC20'));
  expect(await screen.findByTestId('wd-quote')).toHaveTextContent('321.00');
  g.release();
  await new Promise((r) => setTimeout(r, 100));
  expect(screen.getByTestId('wd-quote')).toHaveTextContent('321.00');
  expect(screen.getByTestId('wd-quote')).not.toHaveTextContent('500.00');
});
