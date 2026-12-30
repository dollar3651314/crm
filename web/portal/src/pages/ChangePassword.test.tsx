import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, useLocation } from 'react-router-dom';
import { Providers } from '../Providers';
import { AppRoutes } from '../App';
import i18n from '../i18n';
import { ANON, CONFIG, ME, mockApi, type Reply } from '../test/mockApi';

// crm-proto-gap#1 第 1 项：门户 我的 › 安全 › 改登录密码（原型 me 页"安全"卡）。复用找回密码的两个接口：
// 验证码发到自己的邮箱（code purpose=reset）→ 验证码 + 新密码（reset-password）→ 服务器撤销全部会话 → 本页退出、去登录页提示"用新密码登录"。
vi.setConfig({ testTimeout: 30_000 });

function Where() {
  const loc = useLocation();
  return <output data-testid="where">{loc.pathname + loc.search}</output>;
}
const where = () => screen.getByTestId('where').textContent;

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

function backend(routes: Record<string, Reply> = {}) {
  let out = false;
  const calls = mockApi({
    'GET /api/portal/auth/me': () => (out ? ANON : { body: ME }),
    'GET /api/portal/kyc': { body: { status: 'NONE', canEdit: true } },
    'GET /api/portal/auth/config': CONFIG,
    'GET /api/portal/auth/referrer': { body: { referrer: null, promoCode: null } },
    'POST /api/portal/auth/code': { body: { ok: true } },
    'POST /api/portal/auth/reset-password': () => {
      out = true;
      return { body: { ok: true } };
    },
    ...routes,
  });
  return calls;
}

async function openDialog() {
  renderAt('/me');
  const sec = await screen.findByTestId('me-security');
  expect(within(sec).getByRole('heading', { level: 2, name: '安全' })).toBeInTheDocument();
  expect(sec).toHaveTextContent('改登录密码');
  await userEvent.click(within(sec).getByTestId('pwd-open'));
  return await screen.findByRole('dialog', { name: '改登录密码' });
}

beforeEach(async () => {
  localStorage.clear();
  await i18n.changeLanguage('zh-CN');
});

test('改登录密码主流程：验证码发到自己的邮箱 → 输验证码和新密码 → 提交的是本人邮箱 → 退出到登录页，提示"密码已修改，所有设备都已退出"', async () => {
  const calls = backend();
  const dlg = await openDialog();
  expect(dlg).toHaveTextContent(ME.email);
  expect(within(dlg).getByTestId('pwd-submit')).toBeDisabled();
  await userEvent.click(within(dlg).getByTestId('pwd-send'));
  expect(await within(dlg).findByTestId('pwd-sent')).toBeInTheDocument();
  expect(calls.find((c) => c.path === '/api/portal/auth/code')?.body).toEqual({ email: ME.email, purpose: 'reset' });
  await userEvent.type(within(dlg).getByLabelText('验证码'), '123456');
  await userEvent.type(within(dlg).getByLabelText('新密码'), 'NewPassw0rd!');
  await userEvent.type(within(dlg).getByLabelText('再输一遍新密码'), 'NewPassw0rd!');
  await userEvent.click(within(dlg).getByTestId('pwd-submit'));
  await waitFor(() => expect(where()).toBe('/login?changed=1'));
  expect(calls.find((c) => c.path === '/api/portal/auth/reset-password')?.body).toEqual({ email: ME.email, code: '123456', password: 'NewPassw0rd!' });
  expect(await screen.findByTestId('pwd-changed')).toHaveTextContent('密码已修改，所有设备都已退出，请用新密码登录');
});

test('改登录密码的意外：两次不一样、密码太弱前端拦下不发请求；验证码不对照接口提示、还在本页没退出；发码太频繁照接口提示', async () => {
  const calls = backend({
    'POST /api/portal/auth/reset-password': { status: 400, body: { code: 'CODE_INVALID', message: '验证码不对', reason: 'WRONG' } },
  });
  const dlg = await openDialog();
  await userEvent.click(within(dlg).getByTestId('pwd-send'));
  await within(dlg).findByTestId('pwd-sent');
  await userEvent.type(within(dlg).getByLabelText('验证码'), '111111');
  await userEvent.type(within(dlg).getByLabelText('新密码'), 'NewPassw0rd!');
  await userEvent.type(within(dlg).getByLabelText('再输一遍新密码'), 'NewPassw0rd?');
  await userEvent.click(within(dlg).getByTestId('pwd-submit'));
  expect(await within(dlg).findByTestId('pwd-error')).toHaveTextContent('两次输入的新密码不一样');
  await userEvent.clear(within(dlg).getByLabelText('新密码'));
  await userEvent.type(within(dlg).getByLabelText('新密码'), 'abc');
  await userEvent.clear(within(dlg).getByLabelText('再输一遍新密码'));
  await userEvent.type(within(dlg).getByLabelText('再输一遍新密码'), 'abc');
  await userEvent.click(within(dlg).getByTestId('pwd-submit'));
  expect(within(dlg).getByTestId('pwd-error')).toHaveTextContent('至少 8 位，同时有字母和数字');
  expect(calls.filter((c) => c.path === '/api/portal/auth/reset-password')).toHaveLength(0);

  await userEvent.clear(within(dlg).getByLabelText('新密码'));
  await userEvent.type(within(dlg).getByLabelText('新密码'), 'NewPassw0rd!');
  await userEvent.clear(within(dlg).getByLabelText('再输一遍新密码'));
  await userEvent.type(within(dlg).getByLabelText('再输一遍新密码'), 'NewPassw0rd!');
  await userEvent.click(within(dlg).getByTestId('pwd-submit'));
  await waitFor(() => expect(within(dlg).getByTestId('pwd-error')).toHaveTextContent('验证码不对'));
  expect(calls.filter((c) => c.path === '/api/portal/auth/reset-password')).toHaveLength(1);
  expect(where()).toBe('/me');
});

test('发验证码太频繁：照接口提示，不进入"已发出"', async () => {
  backend({ 'POST /api/portal/auth/code': { status: 429, body: { code: 'TOO_FREQUENT', message: '操作太频繁，请 29 分钟后再试', retryAfter: 1740 } } });
  const dlg = await openDialog();
  await userEvent.click(within(dlg).getByTestId('pwd-send'));
  expect(await within(dlg).findByTestId('pwd-error')).toHaveTextContent('操作太频繁');
  expect(within(dlg).queryByTestId('pwd-sent')).toBeNull();
  expect(within(dlg).getByTestId('pwd-submit')).toBeDisabled();
  // 冷却期按 retryAfter 倒计时、发码按钮置灰（crm-regression-fix-a#1）
  expect(within(dlg).getByTestId('pwd-send')).toHaveTextContent(/17(40|39) 秒后可重发/);
  expect(within(dlg).getByTestId('pwd-send')).toBeDisabled();
});

test('英文界面：安全卡和弹窗', async () => {
  backend();
  await i18n.changeLanguage('en');
  renderAt('/me');
  const sec = await screen.findByTestId('me-security');
  expect(within(sec).getByRole('heading', { level: 2, name: 'Security' })).toBeInTheDocument();
  await userEvent.click(within(sec).getByTestId('pwd-open'));
  expect(await screen.findByRole('dialog', { name: 'Change password' })).toHaveTextContent(ME.email);
});
