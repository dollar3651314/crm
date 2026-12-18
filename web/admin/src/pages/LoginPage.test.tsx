import { act, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, useLocation } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { safeBack } from '../auth/me';
import { FULL as ME, apiError, bodyOf, json, stubApi, type Handler } from '../testsupport/api';
// 登录后要回到客户、审批中心等页：用每一页都能看的员工（第 1 批 D1 起菜单、占位页按权限点显示）
import shellCss from '../styles/shell.css?raw';

// jsdom 没有 canvas：二维码换成固定图片，只核对"拿到的 otpauth 地址交给了它"
vi.mock('qrcode', () => ({ default: { toDataURL: vi.fn(async (uri: string) => `data:image/png;base64,${btoa(uri)}`) } }));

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

/** 后端：me 先回 401（code），登录成功后回 ME；其余按 extra */
function backend(meCode: string, extra: Record<string, Handler> = {}) {
  let signedIn = false;
  return stubApi({
    '/api/admin/me': () => (signedIn ? json(ME) : apiError(401, meCode, '请重新登录')),
    '/api/ping': () => json({ serverOffsetHours: 2 }),
    '/api/admin/auth/login': () => json({ next: 'TOTP', ticket: 'tk-1' }),
    '/api/admin/auth/totp': () => {
      signedIn = true;
      return json({ staffId: ME.staffId, name: ME.name });
    },
    '/api/admin/auth/logout': () => {
      signedIn = false;
      return json({ ok: true });
    },
    ...extra,
  });
}
async function typePassword(email = 'f9@example.test', pw = 'Passw0rd!x') {
  await userEvent.type(await screen.findByLabelText('邮箱'), email);
  await userEvent.type(screen.getByLabelText('密码'), pw);
  await userEvent.click(screen.getByRole('button', { name: '下一步' }));
}

// 整段登录流程点很多下（jsdom + Ant Design 较慢），单个用例给 20 秒
vi.setConfig({ testTimeout: 20_000 });

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
});
afterEach(() => {
  vi.unstubAllGlobals();
});

test('AC-14-56 空闲 30 分钟后点页面：去登录页并说明原因；邮箱 + 密码 → 2FA → 回到原来那一页（带查询参数）', async () => {
  const f = backend('SESSION_IDLE');
  // 原来用 /customers（占位页）；客户页第 2 批做好了（标题随数据范围变），换成 /mt5；MT5 页第 2 批也做好了，再换成还是占位页的 /funds，测的仍是"回到原页、带查询参数"
  renderAt('/funds?tab=kyc');
  expect(await screen.findByText('30 分钟没有操作，请重新登录（登录后回到原页）')).toBeInTheDocument();
  expect(where()).toBe('/login?back=%2Ffunds%3Ftab%3Dkyc&reason=SESSION_IDLE');
  await typePassword();
  expect(bodyOf(f, '/api/admin/auth/login')).toEqual([{ email: 'f9@example.test', password: 'Passw0rd!x' }]);
  expect(await screen.findByText('已验证密码。请输入 Authenticator 上的 2FA 6 位码。')).toBeInTheDocument();
  await userEvent.type(screen.getByLabelText('6 位码'), '123456');
  await userEvent.click(screen.getByRole('button', { name: '登录' }));
  expect(await screen.findByRole('heading', { name: '资金管理' })).toBeInTheDocument();
  expect(where()).toBe('/funds?tab=kyc');
  expect(bodyOf(f, '/api/admin/auth/totp')).toEqual([{ ticket: 'tk-1', code: '123456' }]);
  expect(screen.getByTestId('me-name')).toHaveTextContent('刘洁');
});

test('AC-14-62 一直在操作也到 12 小时：下一次点页面就去登录页（原因"满 12 小时"），回原页地址带上', async () => {
  let expired = false;
  stubApi({
    '/api/admin/me': () => (expired ? apiError(401, 'SESSION_EXPIRED') : json(ME)),
    '/api/ping': () => json({ serverOffsetHours: 2 }),
  });
  renderAt('/home');
  await screen.findByRole('heading', { name: '首页待办' });
  await userEvent.click(screen.getByRole('link', { name: '审批中心' }));
  expect(await screen.findByRole('heading', { name: '审批中心' })).toBeInTheDocument();
  expired = true;
  await userEvent.click(screen.getByRole('link', { name: '资金管理' }));
  expect(await screen.findByText('已登录满 12 小时，请重新登录（登录后回到原页）')).toBeInTheDocument();
  expect(where()).toBe('/login?back=%2Ffunds&reason=SESSION_EXPIRED');
});

test('AC-14-03 白名单外的 IP：登录被拒，页面写明 IP、"请联系管理员"、"已记日志"；英文界面同样有 IP', async () => {
  backend('UNAUTHORIZED', {
    '/api/admin/auth/login': () => apiError(403, 'IP_DENIED', '登录被拒：你的 IP 198.51.100.7 不在白名单。请联系管理员。已记日志。', { ip: '198.51.100.7' }),
  });
  renderAt('/home');
  await typePassword();
  expect(await screen.findByTestId('login-error')).toHaveTextContent('登录被拒：你的 IP 198.51.100.7 不在白名单。请联系管理员。已记日志。');
  expect(screen.queryByLabelText('6 位码')).toBeNull();
  await act(() => i18n.changeLanguage('en'));
  await userEvent.click(screen.getByRole('button', { name: 'Next' }));
  await waitFor(() => expect(screen.getByTestId('login-error')).toHaveTextContent('Sign-in refused: your IP 198.51.100.7 is not on the allowlist.'));
});

test('AC-14-59 AC-14-61 锁定：提示剩余分钟数；2FA 码不对照原型提示；登录票据过期回到第一步', async () => {
  let n = 0;
  backend('UNAUTHORIZED', {
    '/api/admin/auth/login': () => (n++ === 0 ? apiError(423, 'LOCKED', '失败次数过多，账号已锁定，请 15 分钟后再试', { minutes: 15 }) : json({ next: 'TOTP', ticket: 'tk' })),
    '/api/admin/auth/totp': () => (n++ === 2 ? apiError(401, 'BAD_TOTP', '2FA 码不对') : apiError(401, 'TICKET_INVALID', '登录已过期')),
  });
  renderAt('/home');
  await typePassword();
  expect(await screen.findByTestId('login-error')).toHaveTextContent('失败次数过多，账号已锁定，请 15 分钟后再试');
  await userEvent.click(screen.getByRole('button', { name: '下一步' }));
  await userEvent.type(await screen.findByLabelText('6 位码'), '000000');
  await userEvent.click(screen.getByRole('button', { name: '登录' }));
  expect(await screen.findByTestId('login-error')).toHaveTextContent('2FA 码不对或已过期，请看 Authenticator 上最新的码');
  await userEvent.click(screen.getByRole('button', { name: '登录' }));
  expect(await screen.findByTestId('login-error')).toHaveTextContent('登录已过期，请重新输入密码');
  expect(screen.getByRole('button', { name: '下一步' })).toBeInTheDocument();
  // 密码过了一步就清掉，回到第一步要重输；不是 6 位数字不发请求
  expect(screen.getByLabelText('密码')).toHaveValue('');
  await userEvent.type(screen.getByLabelText('密码'), 'Passw0rd!x');
  await userEvent.click(screen.getByRole('button', { name: '下一步' }));
  await userEvent.type(await screen.findByLabelText('6 位码'), '12a');
  const before = n;
  await userEvent.click(screen.getByRole('button', { name: '登录' }));
  expect(await screen.findByTestId('login-error')).toHaveTextContent('请输入 6 位数字');
  expect(n).toBe(before);
});

test('AC-14-63 AC-14-66 2FA 被重置过：密码对了只能进"绑定 2FA"；先发、验邮箱验证码（输错不给二维码），验过才出二维码；输对新码绑好后回到输 2FA、登录进去', async () => {
  let mailTries = 0;
  const f = backend('UNAUTHORIZED', {
    '/api/admin/auth/login': () => json({ next: 'REBIND', ticket: 'rb-1', maskedEmail: 'f***@example.test', rebindDeadline: '2026-12-10 10:00' }),
    '/api/admin/auth/rebind/send-code': () => json({ sent: true }),
    '/api/admin/auth/rebind/verify-code': () =>
      mailTries++ === 0 ? apiError(400, 'BAD_EMAIL_CODE', '邮箱验证码不对') : json({ otpauthUri: 'otpauth://totp/crm:f9?secret=ABC', manualKey: 'ABCD EFGH' }),
    '/api/admin/auth/rebind/confirm': () => json({ next: 'TOTP', ticket: 'tk-2' }),
  });
  renderAt('/staff');
  await typePassword();
  expect(await screen.findByText('你的 2FA 已被超管重置。先验邮箱验证码，再绑定新的 2FA（24 小时内要绑好）。')).toBeInTheDocument();
  // 验证码发到哪（打码的邮箱）、几点前要绑好（服务器时间）：PR #8 产品 🟡2
  expect(screen.getByTestId('rebind-where')).toHaveTextContent('验证码会发到 f***@example.test；请在 2026-12-10 10:00（服务器时间）前绑好。');
  expect(screen.queryByLabelText('6 位码')).toBeNull();
  expect(screen.getByRole('button', { name: '绑定' })).toBeDisabled();
  await userEvent.click(screen.getByRole('button', { name: '发送验证码' }));
  expect(await screen.findByRole('button', { name: /秒后可重发/ })).toBeDisabled();
  expect(bodyOf(f, '/api/admin/auth/rebind/send-code')).toEqual([{ ticket: 'rb-1' }]);
  await userEvent.type(screen.getByLabelText('邮箱验证码'), '111111');
  await userEvent.click(screen.getByRole('button', { name: '验证' }));
  expect(await screen.findByTestId('login-error')).toHaveTextContent('邮箱验证码不对，请重新输入');
  expect(screen.queryByRole('img', { name: /二维码/ })).toBeNull();
  expect(screen.getByRole('button', { name: '绑定' })).toBeDisabled();
  await userEvent.clear(screen.getByLabelText('邮箱验证码'));
  await userEvent.type(screen.getByLabelText('邮箱验证码'), '222222');
  await userEvent.click(screen.getByRole('button', { name: '验证' }));
  const qr = await screen.findByRole('img', { name: /二维码/ });
  expect(qr.getAttribute('src')).toBe(`data:image/png;base64,${btoa('otpauth://totp/crm:f9?secret=ABC')}`);
  expect(screen.getByTestId('manual-key')).toHaveTextContent('ABCD EFGH');
  await userEvent.type(screen.getByLabelText('Authenticator 上的 6 位码'), '654321');
  await userEvent.click(screen.getByRole('button', { name: '绑定' }));
  expect(await screen.findByText('新的 2FA 已绑好，请输入它上面的 6 位码登录')).toBeInTheDocument();
  expect(bodyOf(f, '/api/admin/auth/rebind/confirm')).toEqual([{ ticket: 'rb-1', code: '654321' }]);
  await userEvent.type(screen.getByLabelText('6 位码'), '777777');
  await userEvent.click(screen.getByRole('button', { name: '登录' }));
  expect(await screen.findByRole('heading', { name: '员工与角色' })).toBeInTheDocument();
  expect(bodyOf(f, '/api/admin/auth/totp')).toEqual([{ ticket: 'tk-2', code: '777777' }]);
});

test('AC-14-66 重置过了 24 小时：提示"2FA 重置已过期，请联系超管"；禁用、没激活的账号各有说明', async () => {
  const answers = [
    apiError(403, 'RESET_EXPIRED', '2FA 重置已过期，请联系超管'),
    apiError(403, 'NOT_ACTIVE', 'x', { reason: 'DISABLED' }),
    apiError(403, 'NOT_ACTIVE', 'x', { reason: 'INVITED' }),
    apiError(429, 'RATE_LIMITED', 'x', { minutes: 1, retryAfterSeconds: 15 }),
  ];
  backend('UNAUTHORIZED', { '/api/admin/auth/login': () => answers.shift()! });
  renderAt('/home');
  await typePassword();
  expect(await screen.findByTestId('login-error')).toHaveTextContent('2FA 重置已过期，请联系超管');
  for (const text of ['这个账号已被禁用，不能登录', '还没激活：请先打开邀请邮件设置密码并绑 2FA', '操作太频繁，请 1 分钟后再试']) {
    await userEvent.click(screen.getByRole('button', { name: '下一步' }));
    await waitFor(() => expect(screen.getByTestId('login-error')).toHaveTextContent(text));
  }
});

test('退出：调退出接口后回登录页；再进后台页面要重新登录', async () => {
  const f = backend('UNAUTHORIZED');
  renderAt('/home');
  await typePassword();
  await userEvent.type(await screen.findByLabelText('6 位码'), '123456');
  await userEvent.click(screen.getByRole('button', { name: '登录' }));
  await screen.findByRole('heading', { name: '首页待办' });
  await userEvent.click(screen.getByRole('button', { name: /退出/ }));
  await waitFor(() => expect(where()).toBe('/login'));
  expect(f.mock.calls.some(([u]) => u === '/api/admin/auth/logout')).toBe(true);
});

test('AC-14-03 白名单外打开任意后台页：门禁显示 IP 被拒的原因（带 IP），不是"连不上服务器"、不跳登录；英文界面同样有 IP（PR #8 产品 🔴1）', async () => {
  stubApi({
    '/api/admin/me': () => apiError(403, 'IP_DENIED', '登录被拒：你的 IP 198.51.100.7 不在白名单。请联系管理员。已记日志。', { ip: '198.51.100.7' }),
    '/api/ping': () => json({ serverOffsetHours: 2 }),
  });
  renderAt('/funds');
  expect(await screen.findByText('登录被拒：你的 IP 198.51.100.7 不在白名单。请联系管理员。已记日志。')).toBeInTheDocument();
  expect(screen.queryByText('连不上服务器，请稍后再试')).toBeNull();
  expect(screen.queryByRole('button', { name: '重试' })).toBeNull();
  expect(where()).toBe('/funds');
  await act(() => i18n.changeLanguage('en'));
  expect(await screen.findByText('Sign-in refused: your IP 198.51.100.7 is not on the allowlist. Contact an administrator. This was logged.')).toBeInTheDocument();
  await act(() => i18n.changeLanguage('zh-CN'));
});

test('取不到真实 IP（入口代理没配好，503 CLIENT_IP_UNKNOWN）：门禁显示原因，不是"连不上服务器"', async () => {
  stubApi({ '/api/admin/me': () => apiError(503, 'CLIENT_IP_UNKNOWN', 'x'), '/api/ping': () => json({ serverOffsetHours: 2 }) });
  renderAt('/home');
  expect(await screen.findByText(/取不到你的真实 IP/)).toBeInTheDocument();
  expect(screen.queryByText('连不上服务器，请稍后再试')).toBeNull();
});

test('连不上服务器：门禁显示"连不上服务器"，不进后台也不跳登录', async () => {
  stubApi({});
  renderAt('/home');
  expect(await screen.findByText('连不上服务器，请稍后再试')).toBeInTheDocument();
  expect(where()).toBe('/home');
});

test('登录后回哪：只认站内路径，外站地址、// 开头、登录页本身一律回首页', () => {
  expect(safeBack('/customers?x=1')).toBe('/customers?x=1');
  for (const bad of [null, '', 'https://evil.example', '//evil.example', '/\\evil.example', '/login?back=/x', 'javascript:alert(1)']) expect(safeBack(bad)).toBe('/home');
});

test('样式：输入框说明文字单独一行，密码框（Ant Design 外面包的 span）不被".field 下的说明文字"样式套住（PR #10 产品 🟡1）', async () => {
  const style = document.createElement('style');
  style.textContent = shellCss;
  document.head.appendChild(style);
  try {
    backend('UNAUTHORIZED');
    renderAt('/login');
    const pw = await screen.findByLabelText('密码');
    const wrapper = pw.closest('.ant-input-affix-wrapper') as HTMLElement;
    expect(wrapper).not.toBeNull();
    expect(getComputedStyle(wrapper).display).not.toBe('block');
    expect(getComputedStyle(wrapper).marginBottom).not.toBe('4px');
    const label = wrapper.closest('label')!.querySelector('.field-label') as HTMLElement;
    expect(label).toHaveTextContent('密码');
    expect(getComputedStyle(label).display).toBe('block');
  } finally {
    style.remove();
  }
});
