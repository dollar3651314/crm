import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, useLocation } from 'react-router-dom';
import { Providers } from '../Providers';
import { AppRoutes } from '../App';
import i18n from '../i18n';
import { ANON, CONFIG, ME, mockApi, type Reply } from '../test/mockApi';
import { CODE_INPUT_MAX, EMAIL_MAX, PASSWORD_MAX } from '../config/limits';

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

function backend(extra: Record<string, Reply> = {}, referrer = { referrer: null as string | null, promoCode: null as string | null }) {
  let signedIn = false;
  return mockApi({
    'GET /api/portal/auth/me': () => (signedIn ? { body: ME } : ANON),
    'GET /api/portal/auth/config': CONFIG,
    'GET /api/portal/auth/referrer': { body: referrer },
    'POST /api/portal/auth/code': { body: { sent: true } },
    'POST /api/portal/auth/register': () => {
      signedIn = true;
      return { body: { ok: true } };
    },
    'GET /api/portal/kyc': { body: { status: 'NONE', canEdit: true } },
    ...extra,
  });
}

async function pickCountry(name: string) {
  const sel = await screen.findByRole('combobox', { name: '居住国家' });
  // 国家有 200 多个，逐字输入在 jsdom 里太慢：直接打开下拉、一次填好搜索词
  fireEvent.mouseDown(sel);
  fireEvent.change(sel, { target: { value: name } });
  const opts = await screen.findAllByTitle(new RegExp(`^${name}`));
  await userEvent.click(opts[opts.length - 1]);
}

async function fill(email = 'demo@example.invalid') {
  await pickCountry('新加坡');
  await userEvent.type(screen.getByLabelText('邮箱'), email);
}

// 注册页表单项多、antd 样式多，jsdom 里每条要几秒
vi.setConfig({ testTimeout: 20000 });

beforeEach(async () => {
  localStorage.clear();
  await i18n.changeLanguage('zh-CN');
});
afterEach(() => vi.unstubAllGlobals());

test('AC-01-01 注册主路径：发码后提示带邮箱和常量，倒计时，提交成功出成功页', async () => {
  const calls = backend();
  renderAt('/register');
  expect(await screen.findByTestId('referrer-bar')).toHaveTextContent('直接注册：没有推荐人也能注册');
  // 没选国家时其余栏不能填
  expect(screen.getByLabelText('邮箱')).toBeDisabled();
  await fill();
  await userEvent.click(screen.getByRole('button', { name: '发送验证码' }));
  expect(await screen.findByTestId('code-sent')).toHaveTextContent(
    '验证码正在发往 demo@example.invalid，5 分钟内有效；60 秒后可重发；几分钟没收到先看垃圾邮件',
  );
  expect(screen.getByRole('button', { name: /60 秒后可重发/ })).toBeDisabled();
  expect(calls.find((c) => c.path.endsWith('/code'))?.body).toEqual({ email: 'demo@example.invalid', purpose: 'register', country: 'SG' });
  await userEvent.type(screen.getByLabelText('验证码'), '123456');
  await userEvent.type(screen.getByLabelText('密码'), 'Passw0rd!x');
  await userEvent.click(screen.getByRole('button', { name: /^注\s?册$/ }));
  expect(await screen.findByTestId('register-done')).toHaveTextContent('注册成功');
  const body = calls.find((c) => c.path.endsWith('/register'))?.body as Record<string, unknown>;
  expect(body).toEqual({ email: 'demo@example.invalid', code: '123456', password: 'Passw0rd!x', country: 'SG', lang: 'zh' });
});

test('AC-01-55 国家不接受：提示暂不服务，其余栏变灰、注册按钮不能点', async () => {
  backend();
  renderAt('/register');
  await pickCountry('朝鲜');
  expect(await screen.findByText('暂不对你所在的国家和地区提供服务')).toBeInTheDocument();
  expect(screen.getByLabelText('邮箱')).toBeDisabled();
  expect(screen.getByRole('button', { name: /^注\s?册$/ })).toBeDisabled();
});

test('AC-01-06 后台关了注册：注册页顶部写"注册暂时关闭"和超管写的原因，选了国家邮箱也填不了、发不了验证码、注册按钮不能点', async () => {
  const calls = backend({ 'GET /api/portal/auth/config': { body: { ...CONFIG.body, registerPausedReason: '系统维护至 18:00' } } });
  renderAt('/register');
  const bar = await screen.findByTestId('register-paused');
  expect(bar).toHaveTextContent('注册暂时关闭，已有账户照常登录');
  expect(bar).toHaveTextContent('系统维护至 18:00');
  await pickCountry('新加坡');
  expect(screen.getByLabelText('邮箱')).toBeDisabled();
  expect(screen.getByRole('button', { name: '发送验证码' })).toBeDisabled();
  expect(screen.getByRole('button', { name: /^注\s?册$/ })).toBeDisabled();
  expect(calls.some((c) => c.path.endsWith('/code'))).toBe(false);
});

test('AC-01-06 页面打开后注册才被关：发验证码回 403 REGISTER_PAUSED，页面改显示后端给的原因、各栏变灰', async () => {
  backend({ 'POST /api/portal/auth/code': { status: 403, body: { code: 'REGISTER_PAUSED', message: '系统维护至 18:00', traceId: 't' } } });
  renderAt('/register');
  await fill();
  await userEvent.click(screen.getByRole('button', { name: '发送验证码' }));
  expect(await screen.findByTestId('register-paused')).toHaveTextContent('系统维护至 18:00');
  expect(screen.getByLabelText('邮箱')).toBeDisabled();
  expect(screen.queryByTestId('form-error')).toBeNull();
});

test('AC-01-51 推广链接带来的推广码：不改就不提交（后端按 Cookie）；改了才提交改后的', async () => {
  const calls = backend({}, { referrer: '张**', promoCode: 'IB0A1B2C3D' });
  renderAt('/register');
  const bar = await screen.findByTestId('referrer-bar');
  await waitFor(() => expect(bar).toHaveTextContent('推荐人：张**'));
  expect(bar).toHaveTextContent('已从推广链接自动填入；你改了就按你填的');
  await waitFor(() => expect(screen.getByLabelText('推广码（选填）')).toHaveValue('IB0A1B2C3D'));
  await fill();
  await userEvent.type(screen.getByLabelText('验证码'), '123456');
  await userEvent.type(screen.getByLabelText('密码'), 'Passw0rd!x');
  await userEvent.click(screen.getByRole('button', { name: /^注\s?册$/ }));
  await screen.findByTestId('register-done');
  expect(calls.find((c) => c.path.endsWith('/register'))?.body).not.toHaveProperty('promoCode');
});

test('AC-01-51 改了推广码：推荐人条变成"将按你填的推广码注册"，提交改后的码', async () => {
  const calls = backend({}, { referrer: '张**', promoCode: 'IB0A1B2C3D' });
  renderAt('/register');
  const promo = await screen.findByLabelText('推广码（选填）');
  await waitFor(() => expect(promo).toHaveValue('IB0A1B2C3D'));
  await fill();
  await userEvent.clear(promo);
  await userEvent.type(promo, 'IBFFFFFFFF');
  expect(screen.getByTestId('referrer-bar')).toHaveTextContent('将按你填的推广码注册');
  await userEvent.type(screen.getByLabelText('验证码'), '123456');
  await userEvent.type(screen.getByLabelText('密码'), 'Passw0rd!x');
  await userEvent.click(screen.getByRole('button', { name: /^注\s?册$/ }));
  await screen.findByTestId('register-done');
  expect(calls.find((c) => c.path.endsWith('/register'))?.body).toMatchObject({ promoCode: 'IBFFFFFFFF' });
});

test('AC-01-51 /promo 记不上（限流）时降级：网址里的码按"推广链接"提交（promoVia LINK）', async () => {
  const calls = backend({ 'GET /api/portal/auth/promo': { status: 429, body: { code: 'TOO_FREQUENT', retryAfter: 60 } } });
  renderAt('/r/IB0A1B2C3D');
  await waitFor(() => expect(screen.getByTestId('where')).toHaveTextContent('/register'));
  await fill();
  await userEvent.type(screen.getByLabelText('验证码'), '123456');
  await userEvent.type(screen.getByLabelText('密码'), 'Passw0rd!x');
  await userEvent.click(screen.getByRole('button', { name: /^注\s?册$/ }));
  await screen.findByTestId('register-done');
  expect(calls.find((c) => c.path.endsWith('/register'))?.body).toMatchObject({ promoCode: 'IB0A1B2C3D', promoVia: 'LINK' });
});

test.each([
  ['WRONG', '验证码不对'],
  ['EXPIRED', '验证码已过期，请重新发送'],
  ['USED_UP', '验证码已失效，请重新发送'],
])('验证码错 %s → %s', async (reason, text) => {
  backend({ 'POST /api/portal/auth/register': { status: 400, body: { code: 'CODE_INVALID', reason } } });
  renderAt('/register');
  await fill();
  await userEvent.type(screen.getByLabelText('验证码'), '000000');
  await userEvent.type(screen.getByLabelText('密码'), 'Passw0rd!x');
  await userEvent.click(screen.getByRole('button', { name: /^注\s?册$/ }));
  expect(await screen.findByText(text)).toBeInTheDocument();
  expect(screen.getByText('还有 1 项要改')).toBeInTheDocument();
});

test('发码 429 → 按 retryAfter 取分钟、按钮倒计时置灰；发码 503 和提交 503 是两句不同的话', async () => {
  let n = 0;
  backend({
    'POST /api/portal/auth/code': () =>
      ++n === 1 ? { status: 503, body: { code: 'LIMITER_UNAVAILABLE' } } : { status: 429, body: { code: 'TOO_FREQUENT', retryAfter: 125 } },
    'POST /api/portal/auth/register': { status: 503, body: { code: 'LIMITER_UNAVAILABLE' } },
  });
  renderAt('/register');
  await fill();
  await userEvent.click(screen.getByRole('button', { name: '发送验证码' }));
  expect(await screen.findByTestId('form-error')).toHaveTextContent('系统繁忙，验证码没有发出，请稍后再试');
  expect(screen.getByRole('button', { name: '发送验证码' })).toBeEnabled(); // 503 不进倒计时
  await userEvent.click(screen.getByRole('button', { name: '发送验证码' }));
  await waitFor(() => expect(screen.getByTestId('form-error')).toHaveTextContent('操作太频繁，请 3 分钟后再试'));
  // 冷却期按 retryAfter 倒计时、按钮置灰（crm-regression-fix-a#1）
  expect(screen.getByRole('button', { name: "约 3 分钟后可重发" })).toBeDisabled();
  await userEvent.type(screen.getByLabelText('验证码'), '123456');
  await userEvent.type(screen.getByLabelText('密码'), 'Passw0rd!x');
  await userEvent.click(screen.getByRole('button', { name: /^注\s?册$/ }));
  await waitFor(() => expect(screen.getByTestId('form-error')).toHaveTextContent('系统繁忙，你的资料没有提交，请稍后再试'));
});

test('crm-a-batch#1#6 同一网络注册太多（429 REGISTER_IP_LIMITED）：讲清是"这个网络注册的账号太多"，2 小时内按分钟、更久按小时；中英文都对', async () => {
  backend({
    'POST /api/portal/auth/code': { status: 429, body: { code: 'REGISTER_IP_LIMITED', limit: 10, window: 'hour', retryAfter: 1500 } },
    'POST /api/portal/auth/register': { status: 429, body: { code: 'REGISTER_IP_LIMITED', limit: 30, window: 'day', retryAfter: 50000 } },
  });
  renderAt('/register');
  await fill();
  await userEvent.click(screen.getByRole('button', { name: '发送验证码' }));
  await waitFor(() => expect(screen.getByTestId('form-error')).toHaveTextContent('这个网络注册的账号太多了，请 25 分钟后再试'));
  await userEvent.type(screen.getByLabelText('验证码'), '123456');
  await userEvent.type(screen.getByLabelText('密码'), 'Passw0rd!x');
  await userEvent.click(screen.getByRole('button', { name: /^注\s?册$/ }));
  await waitFor(() => expect(screen.getByTestId('form-error')).toHaveTextContent('这个网络注册的账号太多了，请 14 小时后再试'));
  await i18n.changeLanguage('en');
  await userEvent.click(screen.getByRole('button', { name: 'Sign up' }));
  await waitFor(() => expect(screen.getByTestId('form-error')).toHaveTextContent('Too many accounts have been registered from this network. Try again in 14 h'));
});

test('AC-01-05 邮箱已注册：提示里带"去登录"链接（预填邮箱）；网络断开提示内容还在', async () => {
  let n = 0;
  const calls = backend({ 'POST /api/portal/auth/code': () => (++n === 1 ? { status: 409, body: { code: 'EMAIL_TAKEN' } } : { body: {} }) });
  renderAt('/register');
  await fill();
  await userEvent.click(screen.getByRole('button', { name: '发送验证码' }));
  const taken = await screen.findByTestId('email-taken');
  expect(within(taken).getByRole('link', { name: '去登录' })).toHaveAttribute('href', '/login?email=demo%40example.invalid');
  vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new TypeError('offline')));
  await userEvent.click(screen.getByRole('button', { name: '发送验证码' }));
  expect(await screen.findByTestId('form-error')).toHaveTextContent('没连上服务器，你填的内容还在');
  expect(screen.getByLabelText('邮箱')).toHaveValue('demo@example.invalid');
  expect(calls.length).toBeGreaterThan(0);
});

test('前端先拦：邮箱格式、密码弱；输入框上限和后端一致', async () => {
  backend();
  renderAt('/register');
  await fill('bad');
  await userEvent.click(screen.getByRole('button', { name: /^注\s?册$/ }));
  expect(await screen.findByText('邮箱格式不对')).toBeInTheDocument();
  expect(screen.getByText('至少 8 位，同时有字母和数字', { selector: '.ant-form-item-explain-error' })).toBeInTheDocument();
  expect(screen.getByText('还有 3 项要改')).toBeInTheDocument();
  expect(screen.getByLabelText('邮箱')).toHaveAttribute('maxlength', String(EMAIL_MAX));
  expect(screen.getByLabelText('验证码')).toHaveAttribute('maxlength', String(CODE_INPUT_MAX));
  expect(screen.getByLabelText('密码')).toHaveAttribute('maxlength', String(PASSWORD_MAX));
});

test('英文界面：注册页文案、复数', async () => {
  await i18n.changeLanguage('en');
  backend({ 'POST /api/portal/auth/register': { status: 400, body: { code: 'CODE_INVALID', reason: 'EXPIRED' } } });
  renderAt('/register');
  expect(await screen.findByTestId('referrer-bar')).toHaveTextContent('Direct sign-up: no referrer needed');
  const sel = await screen.findByRole('combobox', { name: 'Country of residence' });
  fireEvent.mouseDown(sel);
  fireEvent.change(sel, { target: { value: 'Singapore' } });
  const opts = await screen.findAllByTitle(/^Singapore/);
  await userEvent.click(opts[opts.length - 1]);
  await userEvent.type(screen.getByLabelText('Email'), 'demo@example.invalid');
  await userEvent.type(screen.getByLabelText('Verification code'), '1');
  await userEvent.type(screen.getByLabelText('Password'), 'Passw0rd!x');
  await userEvent.click(screen.getByRole('button', { name: 'Sign up' }));
  expect(await screen.findByText('This code has expired. Please request a new one.')).toBeInTheDocument();
  expect(screen.getByText('1 field needs attention')).toBeInTheDocument();
});
