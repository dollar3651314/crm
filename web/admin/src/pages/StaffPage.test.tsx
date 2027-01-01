import { act, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, useLocation, useNavigate } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { ME, SA, apiError, bodyOf, json, loggedIn, stubApi, type Handler, gateFirst, settle } from '../testsupport/api';
import { LONG, setupUser } from '../testsupport/user';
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

// AC-14-02 拆成两条（PR #13 测试审查 🔴1：原来一条在 CPU 紧张时 20/20 超时，根因是 jsdom getComputedStyle，见 testsupport/user.ts）
function createRoutes() {
  const posts: unknown[] = [];
  const routes: Record<string, Handler> = {
    '/api/admin/staff': (init) => {
      if (init?.method === 'POST') {
        const b = JSON.parse(String(init.body));
        posts.push(b);
        if (b.email === 'F1@Example.com') return apiError(409, 'EMAIL_EXISTS', '邮箱已存在');
        return json({ id: 12 });
      }
      return json([F9]);
    },
    '/api/admin/staff/roles': () => json([{ id: 4, name: '财务', code: 'fn' }]),
    '/api/admin/staff/12': () => json(detail({ id: 12, name: 'F12', email: 'f12@example.test', status: 'INVITED', has2fa: false, canReset2fa: false, canResendInvite: true })),
  };
  return { posts, routes };
}

/** 打开员工列表 → 新建员工弹窗，填好邮箱、姓名、角色"财务"、原因，勾二次确认，点"发邀请"；回弹窗 */
async function createStaff(user: ReturnType<typeof setupUser>, email: string) {
  renderAt('/staff');
  const table = await screen.findByRole('table', { hidden: true }, LONG);
  expect(await within(table).findByRole('link', { name: 'F9', hidden: true }, LONG)).toBeInTheDocument();
  expect(within(table).getByText('在职')).toBeInTheDocument();
  await user.click(screen.getByRole('button', { name: '新建员工', hidden: true }));
  const dialog = await screen.findByRole('dialog', { hidden: true }, LONG);
  await user.type(within(dialog).getByLabelText('邮箱'), email);
  await user.type(within(dialog).getByLabelText('姓名'), 'X');
  await user.click(within(dialog).getByRole('combobox', { name: '角色', hidden: true }));
  await user.click(await screen.findByTitle('财务', {}, LONG));
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '入职');
  await user.click(within(dialog).getByRole('checkbox', { hidden: true }));
  await user.click(within(dialog).getAllByRole('button', { hidden: true }).find((b) => b.textContent?.replace(/\s/g, '') === '发邀请')!);
  return dialog;
}

test('AC-14-02 新建员工：邮箱和已有的只差大小写 → 弹窗里提示"邮箱已存在"，不跳转；只发了一次、发的是这个邮箱', async () => {
  const { posts, routes } = createRoutes();
  loggedIn(routes, SA);
  const dialog = await createStaff(setupUser(), 'F1@Example.com');
  expect(await within(dialog).findByTestId('modal-error', {}, LONG)).toHaveTextContent('邮箱已存在');
  expect(screen.getByTestId('where')).toHaveTextContent(/^\/staff$/);
  // 被拒的那次只发了一次，发的是 F1 的邮箱（测试审查 🟢）
  expect(posts).toEqual([{ email: 'F1@Example.com', name: 'X', roleId: 4, reason: '入职', confirm: true }]);
});

test('AC-14-02 新建员工成功：进新员工的详情，已邀请的有"重发邀请"；请求体是填的内容', async () => {
  const { posts, routes } = createRoutes();
  loggedIn(routes, SA);
  await createStaff(setupUser(), 'f12@example.test');
  expect(await screen.findByRole('button', { name: '重发邀请', hidden: true }, LONG)).toBeInTheDocument();
  expect(screen.getByTestId('where')).toHaveTextContent('/staff/12');
  expect(posts).toEqual([{ email: 'f12@example.test', name: 'X', roleId: 4, reason: '入职', confirm: true }]);
});

test('团队（B5 我方先给第 7 项）：新建销售不选团队 → 弹窗提示"请选团队"、没发请求；选了团队 → 请求体带 teamId', async () => {
  const posts: unknown[] = [];
  loggedIn(
    {
      '/api/admin/staff': (init) => {
        if (init?.method === 'POST') {
          posts.push(JSON.parse(String(init.body)));
          return json({ id: 12 });
        }
        return json([F9]);
      },
      '/api/admin/staff/roles': () => json([{ id: 4, name: '财务', code: 'fn' }, { id: 6, name: '销售', code: 'sl', needsTeam: true }]),
      '/api/admin/teams?size=50': () => json({ items: [{ id: 3, name: '一组', status: 'ACTIVE', members: 1 }], total: 1, size: 1, next: null, stats: {} }),
      '/api/admin/staff/12': () => json(detail({ id: 12, name: 'X', email: 's12@example.test', status: 'INVITED', has2fa: false, canReset2fa: false, canResendInvite: true })),
    },
    SA,
  );
  const user = setupUser();
  renderAt('/staff');
  const table = await screen.findByRole('table', { hidden: true }, LONG);
  expect(await within(table).findByRole('link', { name: 'F9', hidden: true }, LONG)).toBeInTheDocument();
  await user.click(screen.getByRole('button', { name: '新建员工', hidden: true }));
  const dialog = await screen.findByRole('dialog', { hidden: true }, LONG);
  await user.type(within(dialog).getByLabelText('邮箱'), 's12@example.test');
  await user.type(within(dialog).getByLabelText('姓名'), 'X');
  await user.click(within(dialog).getByRole('combobox', { name: '角色', hidden: true }));
  await user.click(await screen.findByTitle('销售', {}, LONG));
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '入职');
  await user.click(within(dialog).getByRole('checkbox', { hidden: true }));
  const send = () => within(dialog).getAllByRole('button', { hidden: true }).find((b) => b.textContent?.replace(/\s/g, '') === '发邀请')!;
  await user.click(send());
  expect(await within(dialog).findByTestId('modal-error', {}, LONG)).toHaveTextContent('请选团队');
  expect(posts).toEqual([]);
  await user.click(within(dialog).getByRole('combobox', { name: '团队', hidden: true }));
  await user.click(await screen.findByTitle('一组', {}, LONG));
  await user.click(send());
  expect(await screen.findByRole('button', { name: '重发邀请', hidden: true }, LONG)).toBeInTheDocument();
  expect(posts).toEqual([{ email: 's12@example.test', name: 'X', roleId: 6, teamId: 3, reason: '入职', confirm: true }]);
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

test('谁都不能禁用自己（Amos 2026-12-11）：自己的详情没有"禁用"、顶部说明为什么（中英；超管、最后一个超管看自己也有）；看别人照常有"禁用"、没有这条说明；绕过页面时后端回 CANNOT_DISABLE_SELF 显示在弹窗里', async () => {
  const self = detail({ ...F9, id: 7, name: '刘洁', self: true, canReset2fa: false, canDisable: false, canChangeRole: false });
  loggedIn({ '/api/admin/staff/7': () => json(self) }, ME);
  const r1 = renderAt('/staff/7');
  expect(await screen.findByTestId('self-hint', {}, LONG)).toHaveTextContent('这是你自己的账号：不能禁用自己、不能改自己的角色');
  expect(screen.queryByRole('button', { name: '禁用' })).toBeNull();
  r1.unmount();
  // 超管看自己、又是最后一个在职超管：两条都显示（PR #20 审查 🟡5，测试服只有一个超管时照验收步骤也看得到"不能禁用自己"）
  loggedIn({ '/api/admin/staff/8': () => json(detail({ ...F9, id: 8, name: '超管', self: true, lastSuperAdmin: true, canReset2fa: false, canDisable: false, canChangeRole: false })) }, ME);
  const r3 = renderAt('/staff/8');
  expect(await screen.findByTestId('self-hint', {}, LONG)).toHaveTextContent('不能禁用自己');
  expect(screen.getByTestId('last-sa-hint')).toHaveTextContent('最后一个在职超管');
  r3.unmount();
  loggedIn({ '/api/admin/staff/7': () => json(self) }, ME);
  await act(() => i18n.changeLanguage('en'));
  const r2 = renderAt('/staff/7');
  expect(await screen.findByTestId('self-hint', {}, LONG)).toHaveTextContent('you cannot disable yourself or change your own role');
  r2.unmount();
  await act(() => i18n.changeLanguage('zh-CN'));
  // 看别人：有"禁用"，没有说明；后端（例如页面没刷新、其实是自己）回 CANNOT_DISABLE_SELF → 弹窗里写清楚
  loggedIn(
    {
      '/api/admin/staff/9': () => json(detail({ canDisable: true })),
      '/api/admin/staff/9/disable': () => apiError(403, 'CANNOT_DISABLE_SELF', 'x'),
    },
    ME,
  );
  renderAt('/staff/9');
  await userEvent.click(await screen.findByRole('button', { name: '禁用' }, LONG));
  expect(screen.queryByTestId('self-hint')).toBeNull();
  const dialog = await screen.findByRole('dialog');
  await userEvent.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '离职');
  await userEvent.click(within(dialog).getByRole('checkbox'));
  await userEvent.click(within(dialog).getAllByRole('button').find((b) => b.textContent?.replace(/\s/g, '') === '禁用')!);
  expect(await within(dialog).findByTestId('modal-error')).toHaveTextContent('不能禁用自己，请另一位有权限的人来操作');
});

test('已邀请（没激活）的员工也能禁用（crm-accept-fix#1）：详情有"禁用"，弹窗提示"邀请链接立刻失效、不能恢复、同一邮箱能重新邀请、发错的邀请用这里"（crm-accept-fix#2），不说"可以恢复"；确认后调禁用接口', async () => {
  let disabled = false;
  const f = loggedIn(
    {
      '/api/admin/staff/12': () =>
        json(detail({ id: 12, name: 'F12', email: 'f12@example.test', status: disabled ? 'DISABLED' : 'INVITED', has2fa: false, canReset2fa: false,
          canResendInvite: !disabled, canDisable: !disabled })),
      '/api/admin/staff/12/disable': () => {
        disabled = true;
        return json({ ok: true });
      },
    },
    SA,
  );
  renderAt('/staff/12');
  await userEvent.click(await screen.findByRole('button', { name: '禁用' }, LONG));
  const dialog = await screen.findByRole('dialog');
  expect(within(dialog).getByText(/禁用后邀请链接立刻失效/)).toBeInTheDocument();
  // crm-accept-fix#2：不能恢复，但同一邮箱能重新邀请；发错的邀请就用这里（审查 #38 🟡2：没有单独的"作废邀请"按钮）
  expect(dialog.textContent).toContain('不能恢复，但可以用同一个邮箱重新邀请');
  expect(dialog.textContent).toContain('发错的邀请就在这里禁用');
  expect(dialog.textContent).not.toContain('可以恢复。');
  expect(dialog.textContent).not.toContain('离职或停用');
  await act(() => i18n.changeLanguage('en'));
  expect(screen.getByRole('dialog').textContent).toContain('you can invite the same email again. Use this to cancel an invite sent by mistake.');
  await act(() => i18n.changeLanguage('zh-CN'));
  await userEvent.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '发错人了');
  await userEvent.click(within(dialog).getByRole('checkbox'));
  await userEvent.click(within(dialog).getAllByRole('button').find((b) => b.textContent?.replace(/\s/g, '') === '禁用')!);
  expect(await screen.findByTestId('done', {}, LONG)).toHaveTextContent('已禁用 F12');
  expect(bodyOf(f, '/api/admin/staff/12/disable')).toEqual([{ reason: '发错人了', confirm: true }]);
});

test('原因按换行显示（Amos 2026-12-11）：Bidi multiline 的样式是 white-space: pre-line，还在 bdi（unicode-bidi: isolate）里', () => {
  expect(shellCss).toMatch(/\.bidi\{unicode-bidi:isolate\}/);
  expect(shellCss).toMatch(/\.bidi-ml\{white-space:pre-line;overflow-wrap:anywhere\}/);
});

/** 宽屏（≥ 768 的 md 断点成立、不是 ≤ 860 的手机）：antd 的 responsive 列按 matchMedia 显示（setupTests 的默认替身一律不匹配，md 列不出来） */
function wide() {
  const orig = window.matchMedia;
  window.matchMedia = ((q: string) => ({
    matches: /min-width/.test(q), media: q, onchange: null, addListener: () => {}, removeListener: () => {},
    addEventListener: () => {}, removeEventListener: () => {}, dispatchEvent: () => false,
  })) as typeof window.matchMedia;
  onTestFinished(() => {
    window.matchMedia = orig;
  });
}

test('第 1 批 D4-2 员工列表"数据范围"一列：角色上的数据范围（全部 / 本团队 / 名下），后端没给的写"—"；详情页也有；英文', async () => {
  wide();
  const t1 = { ...F9, id: 21, name: 'T1', email: 't1@example.test', dataScope: 'TEAM' };
  const o1 = { ...F9, id: 22, name: 'O1', email: 'o1@example.test', dataScope: 'OWN' };
  loggedIn({ '/api/admin/staff': () => json([{ ...F9, dataScope: 'ALL' }, t1, o1, { ...F9, id: 23, name: 'N1', email: 'n1@example.test' }]), '/api/admin/roles': () => json([]), '/api/admin/staff/21': () => json(detail(t1)) }, SA);
  const r = renderAt('/staff');
  await screen.findByRole('link', { name: 'T1' }, LONG);
  const heads = screen.getAllByRole('columnheader').map((h) => h.textContent);
  expect(heads.slice(0, 5)).toEqual(['姓名', '状态', '2FA', '角色', '数据范围']);
  const table = screen.getByRole('table');
  const cell = (name: string) => within(within(table).getByRole('link', { name }).closest('tr') as HTMLElement).getAllByRole('cell')[4].textContent;
  expect([cell('F9'), cell('T1'), cell('O1'), cell('N1')]).toEqual(['全部', '本团队', '名下', '—']);
  r.unmount();
  const d = renderAt('/staff/21');
  expect(await screen.findByText('t1@example.test', {}, LONG)).toBeInTheDocument();
  expect(screen.getByText('数据范围').closest('tr')).toHaveTextContent('数据范围本团队');
  d.unmount();
  await i18n.changeLanguage('en');
  renderAt('/staff');
  await screen.findByRole('link', { name: 'T1' }, LONG);
  expect(screen.getAllByRole('columnheader').map((h) => h.textContent)[4]).toBe('Data scope');
  expect(screen.getAllByTestId('scope-cell').map((x) => x.textContent)).toEqual(['All', 'My team', 'Own customers']);
});

test('第 1 批 D4-2 员工列表按数据范围筛：选"本团队"发 dataScope=TEAM；筛完没人写"没有符合筛选条件的结果"、给"清除筛选"，点了回到不带参数的请求；筛选记在这次会话', async () => {
  sessionStorage.clear();
  const team = '/api/admin/staff?dataScope=TEAM';
  const own = '/api/admin/staff?dataScope=OWN';
  const f = loggedIn({
    '/api/admin/staff': () => json([F9, { ...F9, id: 21, name: 'T1', email: 't1@example.test', dataScope: 'TEAM' }]),
    [team]: () => json([{ ...F9, id: 21, name: 'T1', email: 't1@example.test', dataScope: 'TEAM' }]),
    [own]: () => json([]),
    '/api/admin/roles': () => json([]),
  }, SA);
  const r = renderAt('/staff');
  await screen.findByRole('link', { name: 'F9' }, LONG);
  const user = setupUser();
  await user.click(screen.getByRole('combobox', { name: '数据范围' }));
  await screen.findByRole('listbox', {}, LONG);
  const shown = Array.from(document.querySelectorAll('.ant-select-dropdown:not(.ant-select-dropdown-hidden) .ant-select-item-option')).map((o) => o.getAttribute('title'));
  expect(shown).toEqual(['全部', '本团队', '名下']);
  await user.click(await screen.findByTitle('本团队', {}, LONG));
  await vi.waitFor(() => expect(screen.queryByRole('link', { name: 'F9' })).toBeNull(), LONG);
  expect(screen.getByRole('link', { name: 'T1' })).toBeInTheDocument();
  expect(f.mock.calls.map(([u]) => u)).toContain(team);
  // 统计卡按筛选后的结果（LB-3）
  expect(screen.getByTestId('kpi-all')).toHaveTextContent('1');
  r.unmount();
  // 记在这次会话：回来还是"本团队"
  f.mockClear();
  const r2 = renderAt('/staff');
  await screen.findByRole('link', { name: 'T1' }, LONG);
  expect(f.mock.calls.map(([u]) => u)).toContain(team);
  expect(f.mock.calls.map(([u]) => u)).not.toContain('/api/admin/staff');
  await user.click(screen.getByRole('combobox', { name: '数据范围' }));
  await user.click(await screen.findByTitle('名下', {}, LONG));
  expect(await screen.findByTestId('empty-filtered', {}, LONG)).toHaveTextContent('没有符合筛选条件的结果');
  f.mockClear();
  await user.click(screen.getByTestId('clear-filters'));
  await screen.findByRole('link', { name: 'F9' }, LONG);
  expect(f.mock.calls.map(([u]) => u)).toContain('/api/admin/staff');
  r2.unmount();
  sessionStorage.clear();
});

/** 手机宽度（≤ 860px）：useNarrow 读 matchMedia */
function narrowScreen() {
  const orig = window.matchMedia;
  window.matchMedia = ((q: string) => ({
    matches: q.includes('860px'), media: q, onchange: null, addListener: () => {}, removeListener: () => {},
    addEventListener: () => {}, removeEventListener: () => {}, dispatchEvent: () => false,
  })) as typeof window.matchMedia;
  onTestFinished(() => {
    window.matchMedia = orig;
  });
}

test('PR #27 联合审查 🟡1 手机宽度（≤ 860）员工列表每人一张卡片（LB-13）：姓名 + 状态，2FA、角色、数据范围各一行，没有表格；筛完没人给"清除筛选"', async () => {
  narrowScreen();
  sessionStorage.clear();
  const t1 = { ...F9, id: 21, name: 'T1', email: 't1@example.test', dataScope: 'TEAM' };
  loggedIn({ '/api/admin/staff': () => json([{ ...F9, dataScope: 'ALL' }, t1]), '/api/admin/staff?dataScope=OWN': () => json([]), '/api/admin/roles': () => json([]) }, SA);
  renderAt('/staff');
  await screen.findByRole('link', { name: 'T1' }, LONG);
  expect(screen.queryByRole('table')).toBeNull();
  const cards = screen.getAllByTestId('staff-card');
  expect(cards).toHaveLength(2);
  const lines = (c: HTMLElement) => Array.from(c.children).map((x) => x.textContent?.replace(/\s+/g, ' ').trim());
  expect(lines(cards[1])).toEqual(['T1 在职', `2FA：${t1.has2fa ? '已绑定' : '没绑'}`, `角色：${t1.roleName}`, '数据范围：本团队']);
  expect(within(cards[0]).getByTestId('scope-cell')).toHaveTextContent('全部');
  // 2FA、角色、数据范围三行：标签灰（.subtle）、值正文色（行本身不是 .subtle）（PR #27 第 3 轮复审 🟢E）
  for (const line of Array.from(cards[1].children).slice(1)) {
    expect(line).not.toHaveClass('subtle');
    expect(line.firstElementChild).toHaveClass('subtle');
    expect(line.firstElementChild?.textContent).toMatch(/^(2FA|角色|数据范围)：$/);
  }
  expect(within(cards[1]).getByRole('link', { name: 'T1' })).toHaveAttribute('href', '/staff/21');
  const user = setupUser();
  await user.click(screen.getByRole('combobox', { name: '数据范围' }));
  await user.click(await screen.findByTitle('名下', {}, LONG));
  expect(await screen.findByTestId('empty-filtered', {}, LONG)).toHaveTextContent('没有符合筛选条件的结果');
  sessionStorage.clear();
});

test('PR #27 第 3 轮复审 🟢E 手机宽度员工列表加载中是骨架屏（和 DataList 一样），不是空框', async () => {
  narrowScreen();
  loggedIn({ '/api/admin/staff': () => new Promise(() => {}), '/api/admin/roles': () => json([]) }, SA);
  renderAt('/staff');
  const sk = await screen.findByTestId('list-skeleton', {}, LONG);
  expect(sk.querySelector('.ant-skeleton')).not.toBeNull();
  expect(screen.queryAllByTestId('staff-card')).toHaveLength(0);
});

test('PR #27 联合审查 🟡1、🟢3：数据范围一列表头、单元格都不折行（.ant-table .dl-nowrap）；空状态标题用正文颜色', () => {
  expect(shellCss).toMatch(/\.ant-table \.dl-nowrap\{white-space:nowrap\}/);
  expect(shellCss).toMatch(/\.empty b\{color:var\(--text\)\}/);
  // 不许整表单元格都"可任意折行"（🔴1 审计日志宽屏被挤成逐字竖排）：见下一条（PR #27 第 3 轮复审 🟢C 放宽了匹配）
  expect(cellWrapRules(shellCss)).toEqual([]);
});

/**
 * 找出"让 DataList 表格的格子可以任意断开"的 CSS 规则：选择器里有 DataList 的表格（.dl-table，以及只给 DataList 用的 .au-table、.nt-table），
 * 并且落在格子上（td、th、.ant-table-cell、tr、tbody、thead、table、整张 .ant-table——这些都会继承到格子），声明里有
 * overflow-wrap / word-wrap: anywhere 或 break-word、word-break: break-all 或 break-word。@media 里的也算；注释不算。
 * 不算：落在格子里某个块上的（.au-name 等，页面自己标、自己给最小宽度）。
 */
function cellWrapRules(css: string): string[] {
  const out: string[] = [];
  const noComments = css.replace(/\/\*[\s\S]*?\*\//g, '');
  for (const m of noComments.matchAll(/([^{}]+)\{([^{}]*)\}/g)) {
    const body = m[2].replace(/\s+/g, '');
    if (!/(overflow-wrap|word-wrap):(anywhere|break-word)|word-break:(break-all|break-word)/i.test(body)) continue;
    for (const sel of m[1].split(',').map((x) => x.trim().replace(/^@media[^{]*$/, ''))) {
      if (!/\.(dl|au|nt)-table\b/.test(sel)) continue;
      // 最后一段（真正被选中的元素）是格子或整张表 → 会让格子断开
      const last = sel.split(/[\s>+~]+/).filter(Boolean).pop() ?? '';
      if (/^(td|th|tr|tbody|thead|table)\b|\.ant-table(-cell|-tbody|-thead|-row|-container|-content)?\b|\.(dl|au|nt)-table\b/.test(last)) out.push(`${sel}{${m[2].trim()}}`);
    }
  }
  return out;
}

test('PR #27 第 3 轮复审 🟢C：cellWrapRules 抓得到各种写法的"格子可任意断开"（反例），不误报落在格子里块上的规则（正例）', () => {
  const bad = [
    '.dl-table td{overflow-wrap:anywhere}',
    '.dl-table .ant-table .ant-table-cell{overflow-wrap: anywhere}',
    '.dl-table th{word-break:break-all}',
    '@media (min-width:861px){.x{color:red}.au-table .ant-table-tbody > tr > td{word-break: break-all}}',
    '.nt-table tbody{overflow-wrap:break-word}',
    '.dl-table{word-wrap:anywhere}',
    '.a, .dl-table .ant-table{word-break:break-word}',
  ];
  for (const b of bad) expect(cellWrapRules(b), b).toHaveLength(1);
  const ok = [
    '.au-table .au-name{overflow-wrap:anywhere}',
    '.dl-table td{white-space:nowrap}',
    '/* .dl-table td{overflow-wrap:anywhere} */',
    '.staff-table .ant-table .staff-role{overflow-wrap:anywhere}',
    '.dl-card{overflow-wrap:anywhere;word-break:break-word}',
  ];
  for (const g of ok) expect(cellWrapRules(g), g).toEqual([]);
});

// 第 6 批 B6-9f（AC-35-06 L11）：员工按创建时间筛，默认"全部"（LB-2 例外，Amos 12-22 确认）——默认不发时间参数
describe('B6-9f L11 员工时间段', () => {
  const ALL = '/api/admin/staff';
  const D30 = '/api/admin/staff?span=30d';
  const T1 = { ...F9, id: 21, name: 'T1', email: 't1@example.test' };
  const lists = (f: ReturnType<typeof loggedIn>) => f.mock.calls.map(([u]) => String(u)).filter((u) => u === ALL || u.startsWith(`${ALL}?`));
  const pick = async (user: ReturnType<typeof setupUser>, title: string) => {
    await user.click(screen.getByRole('combobox', { name: '日期范围' }));
    await user.click(await screen.findByTitle(title, {}, LONG));
  };
  beforeEach(() => sessionStorage.clear());

  // #135 复审 🟡1：时间段记在 sessionStorage（LB-6），离开再回来还是上次选的（变异"键每次随机"要红）
  it('选"近 30 天"→ 离开员工页 → 再打开：首个请求就带 span=30d、下拉还是"近 30 天"', async () => {
    const user = setupUser();
    const f = loggedIn({ [ALL]: () => json([F9, T1]), [D30]: () => json([T1]), '/api/admin/roles': () => json([]) }, SA);
    const first = renderAt('/staff');
    await screen.findByRole('link', { name: 'T1' }, LONG);
    await pick(user, '近 30 天');
    await waitFor(() => expect(lists(f).slice(-1)[0]).toBe(D30), LONG);
    first.unmount();
    f.mockClear();
    renderAt('/staff');
    await screen.findByRole('link', { name: 'T1' }, LONG);
    expect(lists(f)[0]).toBe(D30);
    expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('近 30 天');
  });

  it('默认"全部（不限时间）"、首次请求不带时间参数；选"近 30 天"发 span=30d；近 30 天没人 → 清除筛选回到不带参数的请求、下拉回"全部"', async () => {
    const user = setupUser();
    const f = loggedIn({ [ALL]: () => json([F9, T1]), [D30]: () => json([]), '/api/admin/roles': () => json([]) }, SA);
    renderAt('/staff');
    await screen.findByRole('link', { name: 'T1' }, LONG);
    expect(lists(f)[0]).toBe(ALL);
    expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('全部（不限时间）');
    await pick(user, '近 30 天');
    expect(await screen.findByTestId('empty-filtered', {}, LONG)).toHaveTextContent('没有符合筛选条件的结果');
    expect(lists(f)).toContain(D30);
    f.mockClear();
    await user.click(screen.getByTestId('clear-filters'));
    await screen.findByRole('link', { name: 'T1' }, LONG);
    expect(lists(f)).toEqual([ALL]);
    expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('全部（不限时间）');
  });

  it('选"自定义"没填日期按默认全部发；自定义超 12 个月前端拦（不发请求、写提示、不留旧行）；出错不留旧行', async () => {
    const user = setupUser();
    let fail = false;
    const f = loggedIn({ [ALL]: () => (fail ? apiError(500, 'BOOM') : json([F9, T1])), '/api/admin/roles': () => json([]) }, SA);
    renderAt('/staff');
    await screen.findByRole('link', { name: 'T1' }, LONG);
    await pick(user, '自定义');
    const start = await screen.findByPlaceholderText('开始日期', {}, LONG);
    // 选了"自定义"还没填日期：按默认"全部"发（不带时间参数），不是近 30 天
    expect(lists(f).slice(-1)[0]).toBe(ALL);
    const before = lists(f).length;
    await user.click(start);
    await user.type(start, '2025-01-01');
    const end = screen.getByPlaceholderText('结束日期');
    await user.click(end);
    await user.type(end, '2026-12-09{enter}');
    expect(await screen.findByTestId('range-err', {}, LONG)).toHaveTextContent('最长 12 个月');
    expect(lists(f).length).toBe(before);
    expect(screen.queryByRole('link', { name: 'T1' })).toBeNull();
    fail = true;
    await pick(user, '全部（不限时间）');
    await vi.waitFor(() => expect(document.querySelector('.ant-alert-error')).not.toBeNull(), LONG);
    expect(screen.queryByRole('link', { name: 'T1' })).toBeNull();
    // 选"全部"也不带时间参数（不发 span=all）
    expect(lists(f).slice(-1)[0]).toBe(ALL);
  });

  it('先有人、换成近 30 天接口出错：不留上一次的行（不然看着像近 30 天的结果），写出错', async () => {
    const user = setupUser();
    loggedIn({ [ALL]: () => json([F9, T1]), [D30]: () => apiError(500, 'BOOM'), '/api/admin/roles': () => json([]) }, SA);
    renderAt('/staff');
    await screen.findByRole('link', { name: 'T1' }, LONG);
    await pick(user, '近 30 天');
    await vi.waitFor(() => expect(document.querySelector('.ant-alert-error')).not.toBeNull(), LONG);
    expect(screen.queryByRole('link', { name: 'T1' })).toBeNull();
  });

  it('手机宽度（卡片）：近 30 天没人 → "没有符合筛选条件的结果"和"清除筛选"（时间段也算筛选）', async () => {
    narrowScreen();
    const user = setupUser();
    loggedIn({ [ALL]: () => json([F9, T1]), [D30]: () => json([]), '/api/admin/roles': () => json([]) }, SA);
    renderAt('/staff');
    expect(await screen.findAllByTestId('staff-card', {}, LONG)).toHaveLength(2);
    await pick(user, '近 30 天');
    expect(await screen.findByTestId('empty-filtered', {}, LONG)).toHaveTextContent('没有符合筛选条件的结果');
    expect(screen.getByTestId('clear-filters')).toBeInTheDocument();
  });
});

test('crm-regression-fix-b#1 第 17 项：英文界面员工列表、详情的预置角色名写英文（财务 → Finance）；改过名的角色照原名', async () => {
  await i18n.changeLanguage('en');
  sessionStorage.clear(); // 前面的用例记下的列表筛选（LB-6）会把 F9 筛掉
  const renamed = { ...F9, id: 12, name: 'F12', email: 'f12@example.test', roleName: '财务二组', roleCode: 'fn' };
  loggedIn({ '/api/admin/staff': () => json([F9, renamed]), '/api/admin/staff/9': () => json(detail()) }, SA);
  renderAt('/staff');
  const row = (await screen.findByRole('link', { name: 'F9' }, { timeout: 5000 })).closest('tr') as HTMLElement;
  expect(row).toHaveTextContent('Finance');
  expect(row).not.toHaveTextContent('财务');
  expect((screen.getByRole('link', { name: 'F12' }).closest('tr') as HTMLElement)).toHaveTextContent('财务二组');
});

// crm-latest-request#2（审查 #44 🟡1）：进页面那次（不筛）压住不回，选"本团队"后的先回来；等只在新回应里的 T1，再放行旧的——OLD9 不被盖回来
test('员工列表后发先至：进页面那次后回来，不盖掉按数据范围筛的结果', async () => {
  sessionStorage.clear();
  const g = gateFirst(() => json([{ ...F9, name: 'OLD9' }]));
  loggedIn({
    '/api/admin/staff': g.handler,
    '/api/admin/staff?dataScope=TEAM': () => json([{ ...F9, id: 21, name: 'T1', email: 't1@example.test', dataScope: 'TEAM' }]),
    '/api/admin/roles': () => json([]),
  }, SA);
  renderAt('/staff');
  await waitFor(() => expect(g.calls()).toBe(1), LONG);
  const user = setupUser();
  await user.click(await screen.findByRole('combobox', { name: '数据范围' }, LONG));
  await user.click(await screen.findByTitle('本团队', {}, LONG));
  expect(await screen.findByRole('link', { name: 'T1' }, LONG)).toBeInTheDocument();
  g.release();
  await settle();
  expect(screen.getByRole('link', { name: 'T1' })).toBeInTheDocument();
  expect(screen.queryByRole('link', { name: 'OLD9' })).toBeNull();
});

// crm-latest-request#3（审查 #45 🟡A）：员工详情页换员工时是同一个组件（/staff/:id 复用），id 变了重新拉。
// 9 号的详情压住不回，跳到 21 号的先回来；等只在新回应里的 t1@example.test，再放行 9 号的——不盖掉
test('员工详情后发先至：换了员工，上一位的详情后回来不盖掉这一位', async () => {
  let go: (p: string) => void = () => {};
  function Nav() { const n = useNavigate(); go = n; return null; }
  const g = gateFirst(() => json(detail()));
  loggedIn({
    '/api/admin/staff/9': g.handler,
    '/api/admin/staff/21': () => json(detail({ id: 21, name: 'T1', email: 't1@example.test' })),
  }, SA);
  render(<MemoryRouter initialEntries={['/staff/9']}><Providers><App /><Nav /></Providers></MemoryRouter>);
  await waitFor(() => expect(g.calls()).toBe(1), LONG);
  act(() => go('/staff/21'));
  expect(await screen.findByText('t1@example.test', {}, LONG)).toBeInTheDocument();
  g.release();
  await settle();
  expect(screen.getByText('t1@example.test')).toBeInTheDocument();
  expect(screen.queryByText('f9@example.test')).toBeNull();
});
