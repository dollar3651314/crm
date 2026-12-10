import { act, render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, useLocation } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { ME, SA, apiError, bodyOf, json, loggedIn, stubApi, type Handler } from '../testsupport/api';
import { passwordOk } from './InvitePage';
import shellCss from '../styles/shell.css?raw';

vi.mock('qrcode', () => ({ default: { toDataURL: vi.fn(async (uri: string) => `data:image/png;base64,${btoa(uri)}`) } }));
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

const F9 = { id: 9, name: 'F9', email: 'f9@example.test', roleId: 4, roleName: '财务', roleCode: 'fn', status: 'ACTIVE', has2fa: true, resetPending: false, resetExpired: false, lastLoginAt: '2026-12-09 10:00', createdAt: '2026-12-01 09:00' };
const detail = (over: object = {}) => ({ ...F9, self: false, canReset2fa: true, canResendInvite: false, ...over });

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
});
afterEach(() => {
  vi.unstubAllGlobals();
});

test('AC-14-64 超管看自己的员工详情没有"重置 2FA"；没有 XT-09 的"人事"看 F9 的详情也没有（按钮按后端算好的 canReset2fa 显示）', async () => {
  loggedIn({ '/api/admin/staff/1': () => json(detail({ ...SA, id: 1, self: true, canReset2fa: false })) }, SA);
  const { unmount } = renderAt('/staff/1');
  expect(await screen.findByText('2026-12-01 09:00')).toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '重置 2FA' })).toBeNull();
  unmount();
  loggedIn({ '/api/admin/staff/9': () => json(detail({ canReset2fa: false })) }, ME);
  renderAt('/staff/9');
  expect(await screen.findByText('f9@example.test')).toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '重置 2FA' })).toBeNull();
});

test('AC-14-63 超管给 F9 点"重置 2FA"：不写原因被拦、不勾二次确认被拦，都不调接口；写了原因并确认后调接口，显示已重置', async () => {
  let reset = false;
  const f = loggedIn(
    {
      '/api/admin/staff/9': () => json(detail(reset ? { resetPending: true, has2fa: false } : {})),
      '/api/admin/staff/9/reset-2fa': () => {
        reset = true;
        return json({ ok: true });
      },
    },
    SA,
  );
  renderAt('/staff/9');
  await userEvent.click(await screen.findByRole('button', { name: '重置 2FA' }));
  const dialog = await screen.findByRole('dialog');
  expect(within(dialog).getByText(/全部登录马上失效/)).toBeInTheDocument();
  // 提示里不用"他"（产品审查 🟢）
  expect(dialog.textContent).not.toMatch(/他/);
  const ok = () => within(dialog).getAllByRole('button').find((b) => b.textContent?.replace(/\s/g, '') === '重置2FA')!;
  await userEvent.click(ok());
  expect(await within(dialog).findByTestId('modal-error')).toHaveTextContent('原因必填');
  await userEvent.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '手机丢了');
  await userEvent.click(ok());
  expect(within(dialog).getByTestId('modal-error')).toHaveTextContent('请先勾选二次确认');
  expect(bodyOf(f, '/api/admin/staff/9/reset-2fa')).toEqual([]);
  await userEvent.click(within(dialog).getByRole('checkbox', { name: '我已确认这是高危操作' }));
  await userEvent.click(ok());
  expect(await screen.findByTestId('done')).toHaveTextContent('已重置');
  expect(bodyOf(f, '/api/admin/staff/9/reset-2fa')).toEqual([{ reason: '手机丢了', confirm: true }]);
  expect(await screen.findByText('2FA 已重置·待重新绑定')).toBeInTheDocument();
  expect(screen.queryByText(/他/)).toBeNull();
});

test('2FA 一栏：重置后待重新绑定、重置已过期（24 小时没绑，写明要再重置一次）在列表和详情都写明、长标签可换行；手机上姓名、状态、2FA、角色在前，邮箱不显示（PR #10 产品 🟡2 🟢）', async () => {
  const pending = { ...F9, id: 10, name: 'F10', email: 'f10@example.test', has2fa: false, resetPending: true };
  const expired = { ...F9, id: 11, name: 'F11', email: 'f11@example.test', has2fa: false, resetExpired: true };
  loggedIn({ '/api/admin/staff': () => json([F9, pending, expired]), '/api/admin/staff/11': () => json(detail(expired)) }, SA);
  // 页面实际用的 shell.css（main.tsx 引入；测试里按原文装上）
  const style = document.createElement('style');
  style.textContent = shellCss;
  document.head.appendChild(style);
  onTestFinished(() => style.remove());
  const { unmount } = renderAt('/staff');
  expect(await screen.findByRole('link', { name: 'F11' }, { timeout: 5000 })).toBeInTheDocument();
  const pendingTag = screen.getByText('2FA 已重置·待重新绑定');
  expect(screen.getByText('2FA 重置已过期·要再重置一次')).toBeInTheDocument();
  // 手机 390 宽时长标签换行、限宽，不把角色一栏挤出去（PR #10 产品复审 🟢1）
  expect(getComputedStyle(pendingTag).whiteSpace).toBe('normal');
  expect(getComputedStyle(pendingTag).maxWidth).toBe('10em');
  const heads = screen.getAllByRole('columnheader').map((h) => h.textContent);
  expect(heads.slice(0, 4)).toEqual(['姓名', '状态', '2FA', '角色']);
  unmount();
  renderAt('/staff/11');
  expect(await screen.findByText('f11@example.test')).toBeInTheDocument();
  expect(screen.getByText('2FA 重置已过期·要再重置一次')).toBeInTheDocument();
});

test('重置 2FA 时后端拒绝（例如越权）：原因显示在弹窗里', async () => {
  loggedIn(
    {
      '/api/admin/staff/9': () => json(detail()),
      '/api/admin/staff/9/reset-2fa': () => apiError(403, 'FORBIDDEN', '没有权限'),
    },
    SA,
  );
  renderAt('/staff/9');
  await userEvent.click(await screen.findByRole('button', { name: '重置 2FA' }));
  const dialog = await screen.findByRole('dialog');
  await userEvent.type(within(dialog).getByLabelText('原因（必填，写进审计）'), 'x');
  await userEvent.click(within(dialog).getByRole('checkbox'));
  await userEvent.click(within(dialog).getAllByRole('button').find((b) => b.textContent?.replace(/\s/g, '') === '重置2FA')!);
  expect(await within(dialog).findByTestId('modal-error')).toHaveTextContent('没有权限');
});

test('AC-14-02 员工列表 → 新建员工：邮箱已存在时弹窗里提示"邮箱已存在"；成功后进新员工的详情，已邀请的有"重发邀请"', async () => {
  let created = false;
  const routes: Record<string, Handler> = {
    '/api/admin/staff': (init) => {
      if (init?.method === 'POST') {
        const b = JSON.parse(String(init.body));
        if (b.email === 'F1@Example.com') return apiError(409, 'EMAIL_EXISTS', '邮箱已存在');
        created = true;
        return json({ id: 12 });
      }
      return json([F9]);
    },
    '/api/admin/staff/roles': () => json([{ id: 4, name: '财务', code: 'fn' }]),
    '/api/admin/staff/12': () => json(detail({ id: 12, name: 'F12', email: 'f12@example.test', status: 'INVITED', has2fa: false, canReset2fa: false, canResendInvite: true })),
  };
  const f = loggedIn(routes, SA);
  renderAt('/staff');
  expect(await screen.findByRole('link', { name: 'F9' }, { timeout: 5000 })).toBeInTheDocument();
  expect(within(screen.getByRole('table')).getByText('在职')).toBeInTheDocument();
  await userEvent.click(screen.getByRole('button', { name: '新建员工' }));
  const dialog = await screen.findByRole('dialog');
  await userEvent.type(within(dialog).getByLabelText('邮箱'), 'F1@Example.com');
  await userEvent.type(within(dialog).getByLabelText('姓名'), 'X');
  await userEvent.click(within(dialog).getByRole('combobox', { name: '角色' }));
  await userEvent.click(await screen.findByTitle('财务'));
  await userEvent.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '入职');
  await userEvent.click(within(dialog).getByRole('checkbox'));
  const send = () => within(dialog).getAllByRole('button').find((b) => b.textContent?.replace(/\s/g, '') === '发邀请')!;
  await userEvent.click(send());
  expect(await within(dialog).findByTestId('modal-error')).toHaveTextContent('邮箱已存在');
  expect(created).toBe(false);
  const postsOf = () => f.mock.calls.filter(([u, init]) => u === '/api/admin/staff' && (init as RequestInit | undefined)?.method === 'POST');
  // 被拒的那次只发了一次，发的是 F1 的邮箱（测试审查 🟢）
  expect(postsOf()).toHaveLength(1);
  expect(JSON.parse(String((postsOf()[0][1] as RequestInit).body)).email).toBe('F1@Example.com');
  await userEvent.clear(within(dialog).getByLabelText('邮箱'));
  await userEvent.type(within(dialog).getByLabelText('邮箱'), 'f12@example.test');
  await userEvent.click(send());
  expect(await screen.findByRole('button', { name: '重发邀请' }, { timeout: 5000 })).toBeInTheDocument();
  expect(screen.getByTestId('where')).toHaveTextContent('/staff/12');
  const posts = postsOf();
  expect(posts).toHaveLength(2);
  expect(JSON.parse(String((posts[1][1] as RequestInit).body))).toEqual({ email: 'f12@example.test', name: 'X', roleId: 4, reason: '入职', confirm: true });
});

// ---------- 接受邀请（/invite#<令牌>） ----------
function invite(token: string, routes: Record<string, Handler>) {
  window.location.hash = token;
  return stubApi({ '/api/ping': () => json({ serverOffsetHours: 2 }), ...routes });
}

test('AC-14-55 接受邀请：设密码（规则不对、两次不一样不提交）→ 扫码 → 输 6 位码，绑好才显示"已激活，请登录"；令牌放在请求体里', async () => {
  const f = invite('#tok-1', {
    '/api/admin/auth/invite/check': () => json({ maskedEmail: 'f***@example.test', name: 'F9', passwordSet: false }),
    '/api/admin/auth/invite/password': () => json({ otpauthUri: 'otpauth://totp/crm:f9?secret=ABC', manualKey: 'ABC' }),
    '/api/admin/auth/invite/confirm': (init) => (JSON.parse(String(init?.body)).code === '000000' ? apiError(401, 'BAD_TOTP', '') : json({ activated: true })),
  });
  renderAt('/invite');
  expect(await screen.findByTestId('invite-who')).toHaveTextContent('F9（f***@example.test）');
  await userEvent.type(screen.getByLabelText('设置密码'), 'onlyletters');
  await userEvent.type(screen.getByLabelText('再输一次'), 'onlyletters');
  await userEvent.click(screen.getByRole('button', { name: '下一步' }));
  expect(screen.getByTestId('invite-error')).toHaveTextContent('密码至少 8 位');
  await userEvent.clear(screen.getByLabelText('设置密码'));
  await userEvent.clear(screen.getByLabelText('再输一次'));
  await userEvent.type(screen.getByLabelText('设置密码'), 'Passw0rd9');
  await userEvent.type(screen.getByLabelText('再输一次'), 'Passw0rd8');
  await userEvent.click(screen.getByRole('button', { name: '下一步' }));
  expect(screen.getByTestId('invite-error')).toHaveTextContent('两次输入的密码不一样');
  expect(bodyOf(f, '/api/admin/auth/invite/password')).toEqual([]);
  await userEvent.clear(screen.getByLabelText('再输一次'));
  await userEvent.type(screen.getByLabelText('再输一次'), 'Passw0rd9');
  await userEvent.click(screen.getByRole('button', { name: '下一步' }));
  expect(await screen.findByTestId('manual-key')).toHaveTextContent('ABC');
  expect(bodyOf(f, '/api/admin/auth/invite/password')).toEqual([{ token: 'tok-1', password: 'Passw0rd9' }]);
  await userEvent.type(screen.getByLabelText('Authenticator 上的 6 位码'), '000000');
  await userEvent.click(screen.getByRole('button', { name: '绑定' }));
  expect(await screen.findByTestId('invite-error')).toHaveTextContent('2FA 码不对');
  expect(screen.queryByText('已激活，请登录')).toBeNull();
  await userEvent.clear(screen.getByLabelText('Authenticator 上的 6 位码'));
  await userEvent.type(screen.getByLabelText('Authenticator 上的 6 位码'), '123456');
  await userEvent.click(screen.getByRole('button', { name: '绑定' }));
  expect(await screen.findByText('已激活，请登录')).toBeInTheDocument();
  expect(screen.getByRole('link', { name: '去登录' })).toBeInTheDocument();
  expect(bodyOf(f, '/api/admin/auth/invite/confirm').slice(-1)[0]).toEqual({ token: 'tok-1', code: '123456' });
});

test('AC-14-54 邀请链接过期、已重发（旧链接）、已激活：分别说明，已激活的给"去登录"', async () => {
  for (const [code, text] of [
    ['INVITE_EXPIRED', '邀请已过期，请联系超管重发'],
    ['INVITE_INVALID', '邀请链接无效（可能已经重发过），请用最新一封邀请邮件里的链接'],
    ['INVITE_USED', '已激活，请登录'],
  ] as const) {
    invite('#tok-x', { '/api/admin/auth/invite/check': () => apiError(code === 'INVITE_EXPIRED' ? 410 : code === 'INVITE_USED' ? 409 : 404, code, '') });
    const { unmount } = renderAt('/invite');
    expect(await screen.findByText(text)).toBeInTheDocument();
    if (code === 'INVITE_USED') expect(screen.getByRole('link', { name: '去登录' })).toBeInTheDocument();
    unmount();
  }
});

test('密码规则和后端一致（S-Q42）：8～64 位，同时有字母和数字', () => {
  expect(passwordOk('abcdefg1')).toBe(true);
  expect(passwordOk('密码密码密码密码1')).toBe(true);
  expect(passwordOk('abcdefgh')).toBe(false);
  expect(passwordOk('12345678')).toBe(false);
  expect(passwordOk('abc1')).toBe(false);
  expect(passwordOk('a1'.repeat(33))).toBe(false);
});

test('PR #8 产品复审 🟡1：登录页、接受邀请页、IP 被拒页都能切语言和主题', async () => {
  stubApi({ '/api/admin/me': () => apiError(401, 'UNAUTHORIZED', ''), '/api/ping': () => json({ serverOffsetHours: 2 }) });
  const { unmount } = renderAt('/login');
  const bar = await screen.findByTestId('prefs-bar');
  expect(within(bar).getByRole('combobox', { name: '语言' })).toBeInTheDocument();
  expect(within(bar).getByRole('combobox', { name: '主题' })).toBeInTheDocument();
  await act(() => i18n.changeLanguage('en'));
  expect(await screen.findByRole('button', { name: 'Next' })).toBeInTheDocument();
  await act(() => i18n.changeLanguage('zh-CN'));
  unmount();
  stubApi({ '/api/admin/me': () => apiError(403, 'IP_DENIED', '', { ip: '198.51.100.7' }), '/api/ping': () => json({ serverOffsetHours: 2 }) });
  const r2 = renderAt('/home');
  expect(await screen.findByText(/198\.51\.100\.7 不在白名单/)).toBeInTheDocument();
  expect(within(screen.getByTestId('prefs-bar')).getByRole('combobox', { name: '语言' })).toBeInTheDocument();
  r2.unmount();
  invite('#t', { '/api/admin/auth/invite/check': () => json({ maskedEmail: 'f***@example.test', name: 'F9', passwordSet: false }) });
  renderAt('/invite');
  await screen.findByTestId('invite-who');
  expect(within(screen.getByTestId('prefs-bar')).getByRole('combobox', { name: '主题' })).toBeInTheDocument();
});
