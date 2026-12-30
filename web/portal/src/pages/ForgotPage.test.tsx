import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, useLocation } from 'react-router-dom';
import { Providers } from '../Providers';
import { AppRoutes } from '../App';
import i18n from '../i18n';
import { ANON, mockApi } from '../test/mockApi';

function Where() {
  const loc = useLocation();
  return <output data-testid="where">{loc.pathname}</output>;
}

vi.setConfig({ testTimeout: 20000 });
beforeEach(async () => {
  localStorage.clear();
  await i18n.changeLanguage('zh-CN');
});
afterEach(() => vi.unstubAllGlobals());

test('找回密码：发码不说邮箱注册没有 → 验证码 + 新密码 → 成功提示"所有设备已退出" → 去登录', async () => {
  const calls = mockApi({
    'GET /api/portal/auth/me': ANON,
    'POST /api/portal/auth/code': { body: { sent: true } },
    'POST /api/portal/auth/reset-password': { body: { ok: true } },
  });
  render(
    <Providers>
      <MemoryRouter initialEntries={['/forgot']}>
        <AppRoutes />
        <Where />
      </MemoryRouter>
    </Providers>,
  );
  await userEvent.type(await screen.findByLabelText('邮箱'), 'demo@example.invalid');
  await userEvent.click(screen.getByRole('button', { name: '发送验证码' }));
  expect(await screen.findByTestId('reset-sent')).toHaveTextContent('如果这个邮箱注册过，验证码已发出，5 分钟内有效');
  expect(calls.find((c) => c.path.endsWith('/code'))?.body).toMatchObject({ email: 'demo@example.invalid', purpose: 'reset' });
  await userEvent.type(screen.getByLabelText('验证码'), '123456');
  await userEvent.type(screen.getByLabelText('新密码'), 'short');
  await userEvent.click(screen.getByRole('button', { name: '重设密码' }));
  expect(await screen.findByTestId('forgot-error')).toHaveTextContent('至少 8 位，同时有字母和数字');
  await userEvent.clear(screen.getByLabelText('新密码'));
  await userEvent.type(screen.getByLabelText('新密码'), 'Passw0rd!x');
  await userEvent.click(screen.getByRole('button', { name: '重设密码' }));
  expect(await screen.findByText('密码已重设，所有设备已退出，请用新密码登录')).toBeInTheDocument();
  expect(calls.find((c) => c.path.endsWith('/reset-password'))?.body).toEqual({ email: 'demo@example.invalid', code: '123456', password: 'Passw0rd!x' });
  await userEvent.click(screen.getByRole('button', { name: /去\s?登\s?录/ }));
  await waitFor(() => expect(screen.getByTestId('where')).toHaveTextContent('/login'));
});

test('#263 审查遗留：冷却 600 秒显示"约 10 分钟后可重发"，121 秒显示"约 3 分钟"、120 秒按秒', async () => {
  for (const [wait, text] of [[600, '约 10 分钟后可重发'], [121, '约 3 分钟后可重发'], [120, /1[12]\d 秒后可重发/]] as const) {
    mockApi({
      'GET /api/portal/auth/me': ANON,
      'POST /api/portal/auth/code': { status: 429, body: { code: 'TOO_FREQUENT', retryAfter: wait } },
    });
    const v = render(<Providers><MemoryRouter initialEntries={['/forgot']}><AppRoutes /></MemoryRouter></Providers>);
    await userEvent.type(await screen.findByLabelText('邮箱'), 'demo@example.invalid');
    await userEvent.click(screen.getByRole('button', { name: '发送验证码' }));
    expect(await screen.findByRole('button', { name: text })).toBeDisabled();
    v.unmount();
    vi.unstubAllGlobals();
  }
});

test('冷却期：发码回 429 时按 retryAfter 倒计时、按钮置灰，到点后恢复', async () => {
  let n = 0;
  mockApi({
    'GET /api/portal/auth/me': ANON,
    'POST /api/portal/auth/code': () => (++n === 1 ? { status: 429, body: { code: 'TOO_FREQUENT', retryAfter: 2 } } : { body: { sent: true } }),
  });
  render(<Providers><MemoryRouter initialEntries={['/forgot']}><AppRoutes /></MemoryRouter></Providers>);
  await userEvent.type(await screen.findByLabelText('邮箱'), 'demo@example.invalid');
  await userEvent.click(screen.getByRole('button', { name: '发送验证码' }));
  expect(await screen.findByTestId('forgot-error')).toHaveTextContent('操作太频繁');
  expect(screen.getByRole('button', { name: /[12] 秒后可重发/ })).toBeDisabled();
  expect(await screen.findByRole('button', { name: '发送验证码' }, { timeout: 4000 })).toBeEnabled();
  await userEvent.click(screen.getByRole('button', { name: '发送验证码' }));
  expect(await screen.findByTestId('reset-sent')).toBeInTheDocument();
  expect(n).toBe(2);
});
