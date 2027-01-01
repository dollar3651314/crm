import { act, render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, useLocation } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { ME, SA, apiError, bodyOf, json, loggedIn, stubApi } from '../testsupport/api';
import { LONG, setupUser } from '../testsupport/user';

// 第 1 批 D1：员工禁用 / 恢复 / 改角色、邀请已作废的显示、角色列表和编辑角色、"权限已变更"。后端是假的（按网址回固定数据），
// 每个被拒的操作都核对"没调接口"或"接口只调了被拒的那一次"。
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

const row = (over: object = {}) => ({
  id: 9, name: 'F9', email: 'f9@example.test', roleId: 4, roleName: '财务', roleCode: 'fn', status: 'ACTIVE', has2fa: true, resetPending: false,
  resetExpired: false, lastLoginAt: '2026-12-09 10:00', createdAt: '2026-12-01 09:00', self: false, canReset2fa: false, canResendInvite: false,
  canDisable: false, canRestore: false, canChangeRole: false, lastSuperAdmin: false, ...over,
});
const okBtn = (dialog: HTMLElement, text: string) => within(dialog).getAllByRole('button').find((b) => b.textContent?.replace(/\s/g, '') === text)!;

const GROUPS = [
  { group: 'funds', perms: [{ code: 'ZJ-01', name: '看资金流水', highRisk: false, assignable: true }, { code: 'ZJ-02', name: '日报查看', highRisk: false, assignable: true }, { code: 'ZJ-04', name: '资金单人工标完成 / 标失败', highRisk: true, assignable: false }] },
  { group: 'customer', perms: [{ code: 'KH-01', name: '看客户列表和档案概况', highRisk: false, assignable: true }] },
];
const asSa = (gs: typeof GROUPS) => gs.map((g) => ({ ...g, perms: g.perms.map((p) => ({ ...p, assignable: true })) }));
const ROLES = [
  { id: 1, code: 'sa', name: '超级管理员', dataScope: 'ALL', builtin: true, superAdmin: true, status: 'ACTIVE', version: 0, users: 1, permCount: 72 },
  { id: 4, code: 'fn', name: '财务', dataScope: 'ALL', builtin: true, superAdmin: false, status: 'ACTIVE', version: 3, users: 2, permCount: 20 },
  { id: 20, code: '', name: '财务助理', dataScope: 'ALL', builtin: false, superAdmin: false, status: 'ACTIVE', version: 1, users: 1, permCount: 1 },
  { id: 21, code: '', name: '旧角色', dataScope: 'OWN', builtin: false, superAdmin: false, status: 'DISABLED', version: 2, users: 0, permCount: 2 },
];

// 宽屏（antd 表格 responsive: ['md'] 的列、列表行里的按钮只在宽屏显示）：matchMedia 对 min-width 都回 true、max-width 都回 false
function wide() {
  vi.stubGlobal('matchMedia', vi.fn((q: string) => ({ matches: !q.includes('max-width'), media: q, addEventListener: () => {}, removeEventListener: () => {}, addListener: () => {}, removeListener: () => {}, onchange: null, dispatchEvent: () => false })));
}

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
  wide();
});
afterEach(() => {
  vi.unstubAllGlobals();
});

// ---------------------------------------------------------------- 员工：邀请已作废（🟡2 Amos 12-10 按默认）

test('🟡2 邀请已作废：列表里是单独的状态"邀请已作废"，统计卡"已禁用"不算它（另起一行说明），详情显示原因、时间、谁，没有任何按钮', async () => {
  loggedIn(
    {
      '/api/admin/staff': () =>
        json([row(), row({ id: 10, name: 'D1', status: 'DISABLED', canRestore: true }), row({ id: 11, name: 'V1', status: 'VOIDED' }), row({ id: 12, name: 'V2', status: 'VOIDED' })]),
      '/api/admin/roles': () => json(ROLES),
      '/api/admin/staff/11': () => json(row({ id: 11, name: 'V1', status: 'VOIDED', voided: { at: '2026-12-10 09:30', by: 'Amos', reason: '首位超管激活时自动作废' } })),
    },
    SA,
  );
  const { unmount } = renderAt('/staff');
  const table = await screen.findByRole('table');
  expect(await within(table).findAllByText('邀请已作废')).toHaveLength(2);
  expect(within(table).getAllByText('已禁用')).toHaveLength(1);
  expect(within(screen.getByTestId('kpi-disabled')).getByText('1')).toBeInTheDocument();
  expect(within(screen.getByTestId('kpi-all')).getByText('4')).toBeInTheDocument();
  expect(screen.getByTestId('kpi-all')).toHaveTextContent('其中 2 个邀请已作废（不算已禁用）');
  // 标签页：员工 4、角色 4
  expect(screen.getByRole('tab', { name: '员工 4' })).toHaveAttribute('aria-selected', 'true');
  expect(screen.getByRole('tab', { name: '角色 4' })).toBeInTheDocument();
  unmount();
  renderAt('/staff/11');
  const v = await screen.findByTestId('voided');
  expect(v).toHaveTextContent('邀请已作废');
  expect(v).toHaveTextContent('原因：首位超管激活时自动作废；时间：2026-12-10 09:30（服务器时间）；操作人：Amos。这个邀请不能恢复、不能重发；要用请用同一邮箱新建员工。');
  expect(v).not.toHaveTextContent('联系 Amos');
  for (const b of ['恢复', '重发邀请', '禁用', '改角色', '重置 2FA']) expect(screen.queryByRole('button', { name: b })).toBeNull();
  await act(() => i18n.changeLanguage('en'));
  expect(await screen.findByText('Reason: Voided automatically when the first super admin activated. Time: 2026-12-10 09:30 (server time). By: Amos. This invite cannot be restored or resent. To use this email, create a new staff member with it.')).toBeInTheDocument();
  expect(screen.getAllByText('Invite voided').length).toBeGreaterThan(0);
});

test('PR #14 产品审查 🟡1 邀请已作废、邮箱已用于新建员工：详情写"这个邮箱已用于新建员工「新的」（#12）"并链到新记录，不再写"要用请用同一邮箱新建员工"（中英文）', async () => {
  const voided = { at: '2026-12-10 09:30', by: 'Amos', reason: '首位超管激活时自动作废' };
  loggedIn(
    {
      '/api/admin/staff/11': () => json(row({ id: 11, name: 'V1', status: 'VOIDED', voided, reusedBy: { id: 12, name: '新的' } })),
      '/api/admin/staff/12': () => json(row({ id: 12, name: '新的', status: 'INVITED' })),
    },
    SA,
  );
  renderAt('/staff/11');
  const v = await screen.findByTestId('voided');
  expect(v).toHaveTextContent('原因：首位超管激活时自动作废；时间：2026-12-10 09:30（服务器时间）；操作人：Amos。这个邀请不能恢复、不能重发。');
  expect(v).not.toHaveTextContent('要用请用同一邮箱新建员工');
  const link = within(v).getByTestId('reused-by');
  expect(link).toHaveTextContent('这个邮箱已用于新建员工「新的」（#12）');
  expect(link).toHaveAttribute('href', '/staff/12');
  await act(() => i18n.changeLanguage('en'));
  expect(within(screen.getByTestId('voided')).getByTestId('reused-by')).toHaveTextContent('This email has been used for a new staff member: 新的 (#12).');
  expect(screen.getByTestId('voided')).not.toHaveTextContent('To use this email');
  await setupUser().click(within(screen.getByTestId('voided')).getByTestId('reused-by'));
  await vi.waitFor(() => expect(screen.getByTestId('where')).toHaveTextContent('/staff/12'), LONG);
  expect(await screen.findByRole('heading', { name: /新的/ }, LONG)).toBeInTheDocument();
  expect(screen.queryByTestId('voided')).toBeNull();
});

// ---------------------------------------------------------------- 员工：禁用 / 恢复 / 改角色

test('禁用 F9：不写原因、不勾确认都不调接口；确认后调接口、提示会话已失效；按钮只按后端的 canDisable / canRestore 显示', async () => {
  let st = 'ACTIVE';
  const f = loggedIn(
    {
      '/api/admin/staff/9': () => json(row(st === 'ACTIVE' ? { canDisable: true, canChangeRole: true } : { status: 'DISABLED', canRestore: true })),
      '/api/admin/staff/9/disable': () => {
        st = 'DISABLED';
        return json({ ok: true });
      },
      '/api/admin/staff/9/restore': () => {
        st = 'ACTIVE';
        return json({ ok: true });
      },
    },
    SA,
  );
  renderAt('/staff/9');
  expect(screen.queryByRole('button', { name: '恢复' })).toBeNull();
  await userEvent.click(await screen.findByRole('button', { name: '禁用' }));
  const dialog = await screen.findByRole('dialog');
  expect(within(dialog).getByText('离职或停用用『禁用』：对方所有会话立刻失效，不能再登录；可以恢复。')).toBeInTheDocument();
  await userEvent.click(okBtn(dialog, '禁用'));
  expect(await within(dialog).findByTestId('modal-error')).toHaveTextContent('原因必填');
  await userEvent.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '离职');
  await userEvent.click(okBtn(dialog, '禁用'));
  expect(within(dialog).getByTestId('modal-error')).toHaveTextContent('请先勾选二次确认');
  expect(bodyOf(f, '/api/admin/staff/9/disable')).toEqual([]);
  await userEvent.click(within(dialog).getByRole('checkbox', { name: '我已确认这是高危操作' }));
  await userEvent.click(okBtn(dialog, '禁用'));
  expect(await screen.findByTestId('done')).toHaveTextContent('已禁用 F9，对方的会话已全部失效');
  expect(bodyOf(f, '/api/admin/staff/9/disable')).toEqual([{ reason: '离职', confirm: true }]);
  // 刷新后是已禁用：只有"恢复"
  await userEvent.click(await screen.findByRole('button', { name: '恢复' }));
  expect(screen.queryByRole('button', { name: '禁用' })).toBeNull();
  const d2 = await screen.findByRole('dialog');
  await userEvent.type(within(d2).getByLabelText('原因（必填，写进审计）'), '回来上班');
  await userEvent.click(within(d2).getByRole('checkbox'));
  await userEvent.click(okBtn(d2, '恢复'));
  expect(await screen.findByTestId('done')).toHaveTextContent('已恢复 F9');
  expect(bodyOf(f, '/api/admin/staff/9/restore')).toEqual([{ reason: '回来上班', confirm: true }]);
});

test('恢复被后端拒（从没激活过 NEVER_ACTIVATED）：弹窗里显示原因，不关弹窗', async () => {
  const f = loggedIn(
    {
      '/api/admin/staff/9': () => json(row({ status: 'DISABLED', canRestore: true })),
      '/api/admin/staff/9/restore': () => apiError(409, 'NEVER_ACTIVATED', 'x'),
    },
    SA,
  );
  renderAt('/staff/9');
  await userEvent.click(await screen.findByRole('button', { name: '恢复' }));
  const dialog = await screen.findByRole('dialog');
  await userEvent.type(within(dialog).getByLabelText('原因（必填，写进审计）'), 'x');
  await userEvent.click(within(dialog).getByRole('checkbox'));
  await userEvent.click(okBtn(dialog, '恢复'));
  expect(await within(dialog).findByTestId('modal-error')).toHaveTextContent('这位员工从没激活过');
  expect(within(dialog).queryByRole('button', { name: /刷\s*新/ })).toBeNull();
  expect(screen.queryByTestId('done')).toBeNull();
  expect(bodyOf(f, '/api/admin/staff/9/restore')).toHaveLength(1);
});

// ---------------------------------------------------------------- PR #13 产品审查：恢复时角色已停用（🟡2）、STATE_CHANGED 给"刷新"（🟡4）、文案（🟢3）

const gets = (f: ReturnType<typeof loggedIn>, url: string) => f.mock.calls.filter(([u, init]) => u === url && (init as RequestInit | undefined)?.body === undefined).length;

test('🟡2 角色已停用的员工：恢复按钮灰掉、写明"角色「财务助理」已停用：先到「角色」页重新启用，才能恢复"（详情和宽屏列表行；中英文）', async () => {
  const blocked = row({ status: 'DISABLED', roleName: '财务助理', canRestore: false, restoreBlocked: 'ROLE_DISABLED' });
  const f = loggedIn({ '/api/admin/staff/9': () => json(blocked), '/api/admin/staff': () => json([blocked]), '/api/admin/roles': () => json(ROLES) }, SA);
  const { unmount } = renderAt('/staff/9');
  const btn = await screen.findByRole('button', { name: '恢复' });
  expect(btn).toBeDisabled();
  expect(screen.getByTestId('restore-blocked')).toHaveTextContent('角色「财务助理」已停用：先到「角色」页重新启用，才能恢复');
  expect(btn).toHaveAccessibleDescription('角色「财务助理」已停用：先到「角色」页重新启用，才能恢复');
  await userEvent.click(btn);
  expect(screen.queryByRole('dialog')).toBeNull();
  expect(bodyOf(f, '/api/admin/staff/9/restore')).toEqual([]);
  unmount();
  renderAt('/staff');
  expect(await screen.findByTestId('restore-blocked')).toHaveTextContent('角色「财务助理」已停用');
  expect(screen.getByRole('button', { name: '恢复' })).toBeDisabled();
  await act(() => i18n.changeLanguage('en'));
  expect(await screen.findByTestId('restore-blocked')).toHaveTextContent('Role "财务助理" is disabled: re-enable it on the Roles page before restoring');
  // 能恢复的（canRestore）照常是可点的按钮，没有灰掉的说明
});

test('🟡2 能恢复的员工：按钮可点、没有"角色已停用"的说明', async () => {
  loggedIn({ '/api/admin/staff/9': () => json(row({ status: 'DISABLED', canRestore: true, restoreBlocked: null })) }, SA);
  renderAt('/staff/9');
  expect(await screen.findByRole('button', { name: '恢复' })).toBeEnabled();
  expect(screen.queryByTestId('restore-blocked')).toBeNull();
});

for (const lang of ['zh-CN', 'en'] as const) {
  test(`🟡2 恢复被拒 ROLE_INVALID（角色已停用，${lang}）：专门的提示"先到角色页重新启用它，再来恢复"，不说"换个角色"；弹窗不关、没有"刷新"`, async () => {
    await i18n.changeLanguage(lang);
    const f = loggedIn(
      {
        '/api/admin/staff/9': () => json(row({ status: 'DISABLED', canRestore: true })),
        '/api/admin/staff/9/restore': () => apiError(400, 'ROLE_INVALID', 'x', { reason: 'ROLE_DISABLED', role: '财务助理' }),
      },
      SA,
    );
    renderAt('/staff/9');
    const zh = lang === 'zh-CN';
    await userEvent.click(await screen.findByRole('button', { name: zh ? '恢复' : 'Restore' }));
    const dialog = await screen.findByRole('dialog');
    await userEvent.type(within(dialog).getByRole('textbox'), 'x');
    await userEvent.click(within(dialog).getByRole('checkbox'));
    await userEvent.click(okBtn(dialog, zh ? '恢复' : 'Restore'));
    const err = await within(dialog).findByTestId('modal-error');
    expect(err).toHaveTextContent(
      zh ? '这位员工的角色「财务助理」已停用，请先到「角色」页重新启用它，再来恢复' : 'This staff member\'s role "财务助理" is disabled. Re-enable it on the Roles page first, then restore them.',
    );
    expect(err.textContent).not.toMatch(zh ? /换|其他角色|别的角色/ : /switch|another role|different role/i);
    expect(within(dialog).queryByRole('button', { name: zh ? '刷新' : 'Refresh' })).toBeNull();
    expect(screen.queryByTestId('done')).toBeNull();
    expect(bodyOf(f, '/api/admin/staff/9/restore')).toHaveLength(1);
  });
}

test('🟡4 🟢3 详情页恢复时回 STATE_CHANGED：红框写"这位员工刚被别人改过，请刷新后再试"，带"刷新"按钮；点了关弹窗、重新拉详情（显示最新状态）', async () => {
  let fresh = false;
  const f = loggedIn(
    {
      '/api/admin/staff/9': () => json(fresh ? row({ status: 'ACTIVE', canDisable: true }) : row({ status: 'DISABLED', canRestore: true })),
      '/api/admin/staff/9/restore': () => {
        fresh = true; // 别人刚把他恢复了
        return apiError(409, 'STATE_CHANGED', 'x');
      },
    },
    SA,
  );
  renderAt('/staff/9');
  await userEvent.click(await screen.findByRole('button', { name: '恢复' }));
  const dialog = await screen.findByRole('dialog');
  await userEvent.type(within(dialog).getByLabelText('原因（必填，写进审计）'), 'x');
  await userEvent.click(within(dialog).getByRole('checkbox'));
  await userEvent.click(okBtn(dialog, '恢复'));
  expect(await within(dialog).findByTestId('modal-error')).toHaveTextContent('这位员工刚被别人改过，请刷新后再试');
  const before = gets(f, '/api/admin/staff/9');
  await userEvent.click(within(dialog).getByRole('button', { name: /刷\s*新/ }));
  await vi.waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  expect(gets(f, '/api/admin/staff/9')).toBe(before + 1);
  expect(await screen.findByRole('button', { name: '禁用' })).toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '恢复' })).toBeNull();
  expect(bodyOf(f, '/api/admin/staff/9/restore')).toHaveLength(1);
  expect(screen.queryByTestId('done')).toBeNull();
});

test('🟡4 宽屏列表行里禁用时回 STATE_CHANGED：点"刷新"关弹窗、重新拉列表；英文按钮是 Refresh', async () => {
  await i18n.changeLanguage('en');
  let fresh = false;
  const f = loggedIn(
    {
      '/api/admin/staff': () => json([fresh ? row({ status: 'DISABLED', canRestore: true }) : row({ canDisable: true })]),
      '/api/admin/roles': () => json(ROLES),
      '/api/admin/staff/9/disable': () => {
        fresh = true;
        return apiError(409, 'STATE_CHANGED', 'x');
      },
    },
    SA,
  );
  renderAt('/staff');
  await userEvent.click(await screen.findByRole('button', { name: 'Disable' }));
  const dialog = await screen.findByRole('dialog');
  await userEvent.type(within(dialog).getByRole('textbox'), 'x');
  await userEvent.click(within(dialog).getByRole('checkbox'));
  await userEvent.click(okBtn(dialog, 'Disable'));
  expect(await within(dialog).findByTestId('modal-error')).toHaveTextContent('Someone else just changed this staff member. Refresh and try again.');
  const before = gets(f, '/api/admin/staff');
  await userEvent.click(within(dialog).getByRole('button', { name: 'Refresh' }));
  await vi.waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  expect(gets(f, '/api/admin/staff')).toBe(before + 1);
  expect(await screen.findByRole('button', { name: 'Restore' })).toBeInTheDocument();
  expect(bodyOf(f, '/api/admin/staff/9/disable')).toHaveLength(1);
});

test('改角色：不选新角色不调接口；新角色下拉不含现在的角色；选了"财务助理"、写原因、确认后调接口', async () => {
  const f = loggedIn(
    {
      '/api/admin/staff/9': () => json(row({ canDisable: true, canChangeRole: true })),
      '/api/admin/staff/roles': () => json([{ id: 4, name: '财务', code: 'fn' }, { id: 20, name: '财务助理', code: '' }]),
      '/api/admin/staff/9/role': () => json({ ok: true }),
    },
    SA,
  );
  renderAt('/staff/9');
  await userEvent.click(await screen.findByRole('button', { name: '改角色' }));
  const dialog = await screen.findByRole('dialog');
  await userEvent.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '转岗');
  await userEvent.click(within(dialog).getByRole('checkbox'));
  await userEvent.click(okBtn(dialog, '保存'));
  expect(await within(dialog).findByTestId('modal-error')).toHaveTextContent('请选新角色');
  expect(bodyOf(f, '/api/admin/staff/9/role')).toEqual([]);
  await userEvent.click(within(dialog).getByRole('combobox', { name: '新角色' }));
  expect(await screen.findByTitle('财务助理')).toBeInTheDocument();
  expect(screen.queryByTitle('财务')).toBeNull();
  await userEvent.click(screen.getByTitle('财务助理'));
  await userEvent.click(okBtn(dialog, '保存'));
  expect(await screen.findByTestId('done')).toHaveTextContent('已把 F9 改成新角色');
  expect(bodyOf(f, '/api/admin/staff/9/role')).toEqual([{ roleId: 20, reason: '转岗', confirm: true }]);
});

test('AC-14-52 最后一个在职超管：列表行、详情都没有禁用 / 改角色按钮，写明原因', async () => {
  loggedIn(
    {
      '/api/admin/staff': () => json([row({ id: 1, name: 'SA1', roleName: '超级管理员', roleCode: 'sa', self: true, lastSuperAdmin: true })]),
      '/api/admin/roles': () => json(ROLES),
      '/api/admin/staff/1': () => json(row({ id: 1, name: 'SA1', roleName: '超级管理员', roleCode: 'sa', self: true, lastSuperAdmin: true })),
    },
    SA,
  );
  const { unmount } = renderAt('/staff');
  expect(await screen.findByText('最后一个在职超管：不能禁用、不能改角色')).toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '禁用' })).toBeNull();
  unmount();
  renderAt('/staff/1');
  expect(await screen.findByText('最后一个在职超管：不能禁用、不能改角色')).toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '禁用' })).toBeNull();
  expect(screen.queryByRole('button', { name: '改角色' })).toBeNull();
});

// ---------------------------------------------------------------- 角色列表

test('角色列表：权限点 n / 总数、数据范围、用的员工、状态；"超管"角色是"查看"、没有停用；统计卡', async () => {
  loggedIn({ '/api/admin/roles': () => json(ROLES), '/api/admin/roles/permissions': () => json(GROUPS), '/api/admin/staff': () => json([row()]) }, SA);
  renderAt('/staff/roles');
  const table = await screen.findByRole('table');
  const rows = await within(table).findAllByRole('row');
  const saRow = rows.find((r) => r.textContent?.includes('超级管理员'))!;
  expect(saRow).toHaveTextContent('72 / 4');
  expect(within(saRow).getByRole('link', { name: '查看' })).toBeInTheDocument();
  expect(within(saRow).queryByRole('button', { name: /停\s*用/ })).toBeNull();
  const fa = rows.find((r) => r.textContent?.includes('财务助理'))!;
  expect(fa).toHaveTextContent('1 / 4');
  expect(within(fa).getByRole('link', { name: '编辑' })).toHaveAttribute('href', '/staff/roles/20');
  expect(within(fa).getByRole('link', { name: '复制' })).toHaveAttribute('href', '/staff/roles/20/copy');
  const old = rows.find((r) => r.textContent?.includes('旧角色'))!;
  expect(old).toHaveTextContent('名下');
  expect(old).toHaveTextContent('已停用');
  // PR #12 产品审查 🟢2：角色状态是"启用 / 已停用"（不是"生效中"）
  expect(within(fa).getByText('启用')).toBeInTheDocument();
  expect(table).not.toHaveTextContent('生效中');
  expect(within(old).getByRole('button', { name: /启\s*用/ })).toBeInTheDocument();
  expect(screen.getByTestId('kpi-roles')).toHaveTextContent('4');
  expect(screen.getByTestId('kpi-roles')).toHaveTextContent('已停用 1 个');
  expect(screen.getByTestId('kpi-custom')).toHaveTextContent('2');
  expect(screen.getByTestId('kpi-users')).toHaveTextContent('4');
  expect(screen.getByRole('tab', { name: '角色 4' })).toHaveAttribute('aria-selected', 'true');
});

test('AC-14-51 停用有员工在用的"财务助理"：弹窗里显示"先把 1 位员工换成别的角色"，列表不变；不写原因不调接口', async () => {
  const f = loggedIn(
    {
      '/api/admin/roles': () => json(ROLES),
      '/api/admin/roles/permissions': () => json(GROUPS),
      '/api/admin/staff': () => json([row()]),
      '/api/admin/roles/20/disable': () => apiError(409, 'ROLE_IN_USE', '先把 1 位员工换成别的角色', { n: 1 }),
    },
    SA,
  );
  renderAt('/staff/roles');
  const table = await screen.findByRole('table');
  const fa = (await within(table).findAllByRole('row')).find((r) => r.textContent?.includes('财务助理'))!;
  await userEvent.click(within(fa).getByRole('button', { name: /停\s*用/ }));
  const dialog = await screen.findByRole('dialog');
  await userEvent.click(okBtn(dialog, '停用'));
  expect(await within(dialog).findByTestId('modal-error')).toHaveTextContent('原因必填');
  expect(bodyOf(f, '/api/admin/roles/20/disable')).toEqual([]);
  await userEvent.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '不用了');
  await userEvent.click(within(dialog).getByRole('checkbox'));
  await userEvent.click(okBtn(dialog, '停用'));
  expect(await within(dialog).findByTestId('modal-error')).toHaveTextContent('先把 1 位员工换成别的角色');
  expect(bodyOf(f, '/api/admin/roles/20/disable')).toEqual([{ version: 1, reason: '不用了', confirm: true }]);
  expect(screen.queryByTestId('done')).toBeNull();
});

// ---------------------------------------------------------------- 编辑角色

const detailOf = (id: number, perms: string[]) => ({ ...ROLES.find((r) => r.id === id)!, perms });

test('AC-31-04 有 XT-01 但不是超管的"人事"打开编辑角色页：★ 权限点的勾选框都不能勾，模块全选也不勾 ★；提示 ★ 只有超管能分', async () => {
  loggedIn({ '/api/admin/roles/permissions': () => json(GROUPS), '/api/admin/roles/20': () => json(detailOf(20, ['ZJ-01'])) }, ME);
  renderAt('/staff/roles/20');
  const star = await screen.findByRole('checkbox', { name: /ZJ-04/ });
  expect(star).toBeDisabled();
  expect(screen.getByText(/资金单人工标完成 \/ 标失败 ★/)).toHaveClass('star');
  expect(screen.getByText('★ 权限点只有超管能分：你保存时 ★ 权限点保持原样。')).toBeInTheDocument();
  // 模块全选：只勾能勾的
  const funds = document.querySelector('fieldset[data-group="funds"]') as HTMLElement;
  await userEvent.click(within(funds).getByRole('checkbox', { name: '资金' }));
  expect(screen.getByRole('checkbox', { name: /ZJ-02/ })).toBeChecked();
  expect(star).not.toBeChecked();
  expect(screen.getByTestId('perm-count')).toHaveTextContent('已选 2 / 4');
});

/** 编辑角色页底部的"保存"（只在底部操作条里找：整页按名字找按钮要算每个按钮的可见性，jsdom 里很慢，PR #13 测试审查 🔴1） */
const saveBtn = () => within(screen.getByTestId('role-actions')).getByRole('button', { name: /保\s*存/, hidden: true });

test('AC-14-60 超管编辑"财务助理"：★ 能勾；有员工在用时提示下一次请求生效；保存带版本号；被别人先改过 → "角色已被别人改过，请刷新"，点刷新重新取', async () => {
  let fetched = 0;
  const f = loggedIn(
    {
      '/api/admin/roles/permissions': () => json(asSa(GROUPS)),
      '/api/admin/roles/20': (init) => {
        if (init?.method === 'POST') return apiError(409, 'ROLE_CHANGED', '角色已被别人改过，请刷新');
        fetched++;
        return json(detailOf(20, ['ZJ-01']));
      },
    },
    SA,
  );
  const user = setupUser();
  renderAt('/staff/roles/20');
  const star = await screen.findByLabelText(/ZJ-04/, {}, LONG);
  expect(star).toHaveAttribute('type', 'checkbox');
  expect(star).toBeEnabled();
  expect(screen.getByText('1 个员工在用这个角色：保存后他们下一次请求就按新权限，菜单和按钮跟着变，并提示"权限已变更"。')).toBeInTheDocument();
  await user.click(screen.getByLabelText(/KH-01/));
  await user.click(saveBtn());
  expect(await screen.findByTestId('form-error', {}, LONG)).toHaveTextContent('原因必填');
  await user.type(screen.getByLabelText('原因（必填，写进审计）'), '加看客户');
  await user.click(saveBtn());
  expect(screen.getByTestId('form-error')).toHaveTextContent('请先勾选二次确认');
  expect(bodyOf(f, '/api/admin/roles/20')).toEqual([]);
  await user.click(screen.getByLabelText('我已确认这是高危操作'));
  await user.click(saveBtn());
  expect(await screen.findByTestId('form-error', {}, LONG)).toHaveTextContent('角色已被别人改过，请刷新');
  expect(bodyOf(f, '/api/admin/roles/20')).toEqual([{ name: '财务助理', dataScope: 'ALL', perms: ['ZJ-01', 'KH-01'], reason: '加看客户', confirm: true, version: 1 }]);
  expect(screen.getByTestId('where')).toHaveTextContent('/staff/roles/20');
  const n = fetched;
  await user.click(within(screen.getByTestId('form-error')).getByRole('button', { name: /刷\s*新/, hidden: true }));
  await vi.waitFor(() => expect(fetched).toBe(n + 1), LONG);
  expect(await screen.findByLabelText(/KH-01/, {}, LONG)).not.toBeChecked();
});

test('AC-14-52 "超管"角色只能看：名称、数据范围、权限点都不能改，没有保存、停用按钮', async () => {
  loggedIn({ '/api/admin/roles/permissions': () => json(asSa(GROUPS)), '/api/admin/roles/1': () => json(detailOf(1, ['ZJ-01', 'ZJ-02', 'ZJ-04', 'KH-01'])) }, SA);
  renderAt('/staff/roles/1');
  expect(await screen.findByText('超级管理员角色拥有全部权限点：不能删、不能停用、不能去掉权限（只能看）。')).toBeInTheDocument();
  for (const c of screen.getAllByRole('checkbox')) expect(c).toBeDisabled();
  expect(screen.getByRole('textbox')).toBeDisabled();
  expect(screen.queryByRole('button', { name: /保\s*存/ })).toBeNull();
  expect(screen.queryByRole('button', { name: /停\s*用/ })).toBeNull();
});

test('AC-14-01 复制"财务"为"财务助理"、只留 ZJ-01：名称默认"财务（复制）"，带出原权限点；名称重复时字段下面显示；成功后回角色列表', async () => {
  let n = 0;
  const f = loggedIn(
    {
      '/api/admin/roles/permissions': () => json(asSa(GROUPS)),
      '/api/admin/roles/4': () => json(detailOf(4, ['ZJ-01', 'ZJ-02', 'KH-01'])),
      '/api/admin/roles': (init) => {
        if (init?.method !== 'POST') return json(ROLES);
        return ++n === 1 ? apiError(409, 'ROLE_NAME_EXISTS', '已有同名角色', { fields: { name: '已有同名角色' } }) : json({ id: 20 });
      },
      '/api/admin/staff': () => json([row()]),
    },
    SA,
  );
  const user = setupUser();
  renderAt('/staff/roles/4/copy');
  const name = await screen.findByLabelText('角色', { selector: 'input' }, LONG);
  expect(name).toHaveValue('财务（复制）');
  expect(name).toBeEnabled();
  expect(screen.getByText('复制 = 带出"财务"的权限点和数据范围，改名另存为新角色。')).toBeInTheDocument();
  expect(screen.getByLabelText(/ZJ-02/)).toBeChecked();
  await user.click(screen.getByLabelText(/ZJ-02/));
  await user.click(screen.getByLabelText(/KH-01/));
  await user.type(screen.getByLabelText('原因（必填，写进审计）'), '新岗位');
  await user.click(screen.getByLabelText('我已确认这是高危操作'));
  await user.click(saveBtn());
  expect(await screen.findByText('已有同名角色', { selector: '.field-error' }, LONG)).toBeInTheDocument();
  await user.clear(name);
  await user.type(name, '财务助理');
  await user.click(saveBtn());
  await vi.waitFor(() => expect(screen.getByTestId('where')).toHaveTextContent(/^\/staff\/roles$/), LONG);
  const posts = bodyOf(f, '/api/admin/roles');
  expect(posts).toHaveLength(2);
  expect(posts[1]).toEqual({ name: '财务助理', dataScope: 'ALL', perms: ['ZJ-01'], reason: '新岗位', confirm: true });
});

test('预置角色不能改名（名称框灰掉，写明原因），权限点可以改', async () => {
  loggedIn({ '/api/admin/roles/permissions': () => json(asSa(GROUPS)), '/api/admin/roles/4': () => json(detailOf(4, ['ZJ-01'])) }, SA);
  renderAt('/staff/roles/4');
  expect(await screen.findByRole('textbox', { name: '角色' })).toBeDisabled();
  expect(screen.getByText('预置角色不能改名，权限点和数据范围可以改')).toBeInTheDocument();
  expect(screen.getByRole('checkbox', { name: /ZJ-02/ })).toBeEnabled();
});

// ---------------------------------------------------------------- 权限已变更（R-14-08、AC-14-01）

test('AC-14-01 R-14-08 F9 被改成"财务"后下一次请求：响应头 X-Perm-Changed → 提示"权限已变更"、重新拉 /me，菜单多出审批中心；点"知道了"收起', async () => {
  let perms = ['ZJ-01'];
  let changed = false;
  const f = stubApi({
    '/api/admin/me': () => json({ staffId: 9, name: 'F9', superAdmin: false, testAdmin: false, perms }),
    '/api/ping': () => (changed ? new Response(JSON.stringify({ serverOffsetHours: 2 }), { headers: { 'X-Perm-Changed': '1' } }) : json({ serverOffsetHours: 2 })),
  });
  renderAt('/home');
  const nav = await screen.findByRole('navigation', { name: '主菜单' });
  expect(within(nav).getAllByRole('link').map((a) => a.textContent)).toEqual(['首页待办', '资金管理']);
  expect(screen.queryByTestId('perm-changed')).toBeNull();
  perms = ['ZJ-01', 'SP-01', 'KH-01'];
  changed = true;
  const meCalls = () => f.mock.calls.filter(([u]) => u === '/api/admin/me').length;
  const before = meCalls();
  // 任何接口带这个头都行：这里让 /api/ping 带（外壳每小时取一次；直接调 api 模拟"下一次请求"）
  const { api } = await import('../api');
  await act(async () => {
    await api('/api/ping');
  });
  expect(await screen.findByTestId('perm-changed')).toHaveTextContent('你的权限已变更：菜单和按钮已按新权限刷新。');
  await vi.waitFor(() => expect(meCalls()).toBe(before + 1));
  expect(await within(nav).findByRole('link', { name: '审批中心' })).toBeInTheDocument();
  expect(within(nav).getAllByRole('link').map((a) => a.textContent)).toEqual(['首页待办', '审批中心', '客户', '资金管理']);
  await userEvent.click(screen.getByRole('button', { name: /知\s*道\s*了/ }));
  expect(screen.queryByTestId('perm-changed')).toBeNull();
});

test('R-14-08 被拒的那次请求是 403 PERM_CHANGED（权限被去掉）：一样提示"权限已变更"并重新拉 /me；错误文字说明没有这项权限了', async () => {
  let perms = ['XT-01'];
  const f = stubApi({
    '/api/admin/me': () => json({ staffId: 7, name: '刘洁', superAdmin: false, testAdmin: false, perms }),
    '/api/ping': () => json({ serverOffsetHours: 2 }),
    '/api/admin/staff': () => {
      perms = ['ZJ-01'];
      return apiError(403, 'PERM_CHANGED', '权限已变更');
    },
    '/api/admin/roles': () => json(ROLES),
  });
  renderAt('/staff');
  expect(await screen.findByTestId('perm-changed')).toBeInTheDocument();
  await vi.waitFor(() => expect(f.mock.calls.filter(([u]) => u === '/api/admin/me').length).toBeGreaterThanOrEqual(2));
  // 新权限没有 XT-01：员工页变成"没有权限"，菜单里没有员工与角色
  expect(await screen.findByText('没有权限')).toBeInTheDocument();
  expect(within(screen.getByRole('navigation', { name: '主菜单' })).queryByRole('link', { name: '员工与角色' })).toBeNull();
});

// ---------------------------------------------------------------- PR #12 产品审查：英文单复数、IB 申请只认 SP-08、无权限页"回首页"

test('🟡2 🟢1 统计卡"其中 N 个邀请已作废"：英文 1 个是单数 invite、2 个是复数 invites；中文 1 个也对', async () => {
  const staff = (n: number) => [row(), ...Array.from({ length: n }, (_, i) => row({ id: 30 + i, name: `V${i}`, status: 'VOIDED' }))];
  let n = 1;
  loggedIn({ '/api/admin/staff': () => json(staff(n)), '/api/admin/roles': () => json(ROLES) }, SA);
  const first = renderAt('/staff');
  expect(await screen.findByTestId('kpi-all')).toHaveTextContent('其中 1 个邀请已作废（不算已禁用）');
  await act(() => i18n.changeLanguage('en'));
  expect(screen.getByTestId('kpi-all')).toHaveTextContent('Includes 1 voided invite (not counted as disabled)');
  first.unmount();
  n = 2;
  renderAt('/staff');
  await vi.waitFor(() => expect(screen.getByTestId('kpi-all')).toHaveTextContent('Includes 2 voided invites (not counted as disabled)'));
});

test('🟢1 英文单复数：编辑角色的"有员工在用"提示、停用被拒 ROLE_IN_USE 的错误文字，1 个用单数、2 个用复数', async () => {
  const { ApiError, errorText } = await import('../api');
  await i18n.changeLanguage('en');
  const t = i18n.t.bind(i18n);
  expect(t('role.usersWarn', { count: 1 })).toMatch(/^1 staff member uses this role\./);
  expect(t('role.usersWarn', { count: 2 })).toMatch(/^2 staff members use this role\./);
  const err = (n: number) => new ApiError(409, 'ROLE_IN_USE', '先把 n 位员工换成别的角色', { n });
  expect(errorText(t, err(1))).toBe('First move 1 staff member to another role.');
  expect(errorText(t, err(2))).toBe('First move 2 staff members to another role.');
  await i18n.changeLanguage('zh-CN');
  expect(errorText(i18n.t.bind(i18n), err(3))).toBe('先把 3 位员工换成别的角色');
});

test('🟡4 IB 申请只认 SP-08：只有 KH-14 的员工菜单里没有"IB 申请"，直接输网址是"没有权限"；点"回首页"回到首页。有 SP-08 的能看', async () => {
  stubApi({
    '/api/admin/me': () => json({ staffId: 5, name: '销售', superAdmin: false, testAdmin: false, perms: ['KH-01', 'KH-14'] }),
    '/api/ping': () => json({ serverOffsetHours: 2 }),
  });
  const first = renderAt('/ibapps');
  expect(await screen.findByText('没有权限')).toBeInTheDocument();
  expect(within(screen.getByRole('navigation', { name: '主菜单' })).queryByRole('link', { name: 'IB 申请' })).toBeNull();
  await userEvent.click(screen.getByRole('button', { name: /回\s*首\s*页/ }));
  expect(screen.getByTestId('where')).toHaveTextContent(/^\/home$/);
  expect(screen.queryByText('没有权限')).toBeNull();
  first.unmount();
  vi.unstubAllGlobals();
  wide();
  stubApi({
    '/api/admin/me': () => json({ staffId: 6, name: '审核', superAdmin: false, testAdmin: false, perms: ['SP-01', 'SP-08'] }),
    '/api/ping': () => json({ serverOffsetHours: 2 }),
  });
  renderAt('/ibapps');
  expect(await within(await screen.findByRole('navigation', { name: '主菜单' })).findByRole('link', { name: 'IB 申请' })).toBeInTheDocument();
  expect(screen.queryByText('没有权限')).toBeNull();
  expect(screen.getByRole('heading', { name: 'IB 申请' })).toBeInTheDocument();
});

// ---------------------------------------------------------------- Amos 12-10 默认③：★ 角色只有超管能分

const STAR_ROLES = [
  { id: 20, name: '财务助理', code: '', highRisk: false, assignable: true },
  { id: 30, name: '带星', code: '', highRisk: true, assignable: false },
];

test('默认③ 不是超管（人事）改角色：带 ★ 的角色在下拉里灰掉、写"★ 只有超管能分"，点了选不上、不调接口；超管看是正常选项', async () => {
  const user = setupUser();
  const f = loggedIn(
    {
      '/api/admin/staff/9': () => json(row({ canDisable: true, canChangeRole: true })),
      '/api/admin/staff/roles': () => json(STAR_ROLES),
      '/api/admin/staff/9/role': () => json({ ok: true }),
    },
    ME,
  );
  const { unmount } = renderAt('/staff/9');
  await user.click(await screen.findByRole('button', { name: '改角色', hidden: true }, LONG));
  const dialog = await screen.findByRole('dialog', { hidden: true }, LONG);
  await user.click(within(dialog).getByRole('combobox', { name: '新角色', hidden: true }));
  const star = await screen.findByTitle('带星（★ 只有超管能分）', {}, LONG);
  expect(star).toHaveClass('ant-select-item-option-disabled');
  expect(screen.getByTitle('财务助理')).not.toHaveClass('ant-select-item-option-disabled');
  await user.click(star);
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '转岗');
  await user.click(within(dialog).getByRole('checkbox', { hidden: true }));
  await user.click(okBtn(dialog, '保存'));
  expect(await within(dialog).findByTestId('modal-error', {}, LONG)).toHaveTextContent('请选新角色');
  expect(bodyOf(f, '/api/admin/staff/9/role')).toEqual([]);
  unmount();
  loggedIn(
    {
      '/api/admin/staff/9': () => json(row({ canDisable: true, canChangeRole: true })),
      '/api/admin/staff/roles': () => json(STAR_ROLES.map((r) => ({ ...r, assignable: true }))),
    },
    SA,
  );
  renderAt('/staff/9');
  await user.click(await screen.findByRole('button', { name: '改角色', hidden: true }, LONG));
  const d2 = await screen.findByRole('dialog', { hidden: true }, LONG);
  await user.click(within(d2).getByRole('combobox', { name: '新角色', hidden: true }));
  expect(await screen.findByTitle('带星', {}, LONG)).not.toHaveClass('ant-select-item-option-disabled');
  expect(screen.queryByTitle('带星（★ 只有超管能分）')).toBeNull();
});

test('PR #14 产品审查 🟡2 英文下灰掉的选项是半角括号"带星 (★ super admin only)"，中文全角"带星（★ 只有超管能分）"', async () => {
  const user = setupUser();
  loggedIn({ '/api/admin/staff/9': () => json(row({ canChangeRole: true })), '/api/admin/staff/roles': () => json(STAR_ROLES) }, ME);
  await i18n.changeLanguage('en');
  renderAt('/staff/9');
  await user.click(await screen.findByRole('button', { name: 'Change role', hidden: true }, LONG));
  const dialog = await screen.findByRole('dialog', { hidden: true }, LONG);
  await user.click(within(dialog).getByRole('combobox', { hidden: true }));
  expect(await screen.findByTitle('带星 (★ super admin only)', {}, LONG)).toHaveClass('ant-select-item-option-disabled');
  expect(screen.queryByTitle(/（/)).toBeNull();
});

test('PR #14 产品审查 🟡3 不是超管改"他现在的角色带 ★"的人：弹窗里提示"改走后只有超管能改回来"，照样能改走（调接口）；后端没给 fromStarRole 就不提示（中英文）', async () => {
  const user = setupUser();
  const f = loggedIn(
    {
      '/api/admin/staff/9': () => json(row({ roleName: '带星', canChangeRole: true, fromStarRole: true })),
      '/api/admin/staff/roles': () => json(STAR_ROLES),
      '/api/admin/staff/9/role': () => json({ ok: true }),
    },
    ME,
  );
  const { unmount } = renderAt('/staff/9');
  await user.click(await screen.findByRole('button', { name: '改角色', hidden: true }, LONG));
  const dialog = await screen.findByRole('dialog', { hidden: true }, LONG);
  expect(within(dialog).getByTestId('from-star-role')).toHaveTextContent('他现在的角色「带星」带 ★ 权限点：改走后只有超管能改回来。');
  await act(() => i18n.changeLanguage('en'));
  expect(within(dialog).getByTestId('from-star-role')).toHaveTextContent('Their current role "带星" has ★ permissions: once changed, only a super admin can change it back.');
  await act(() => i18n.changeLanguage('zh-CN'));
  await user.click(within(dialog).getByRole('combobox', { name: '新角色', hidden: true }));
  await user.click(await screen.findByTitle('财务助理', {}, LONG));
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '转岗');
  await user.click(within(dialog).getByRole('checkbox', { hidden: true }));
  await user.click(okBtn(dialog, '保存'));
  await vi.waitFor(() => expect(bodyOf(f, '/api/admin/staff/9/role')).toEqual([{ roleId: 20, reason: '转岗', confirm: true }]), LONG);
  unmount();
  loggedIn({ '/api/admin/staff/9': () => json(row({ canChangeRole: true, fromStarRole: false })), '/api/admin/staff/roles': () => json(STAR_ROLES) }, ME);
  renderAt('/staff/9');
  await user.click(await screen.findByRole('button', { name: '改角色', hidden: true }, LONG));
  const d2 = await screen.findByRole('dialog', { hidden: true }, LONG);
  expect(within(d2).queryByTestId('from-star-role')).toBeNull();
});

test('默认③ 改角色被后端拒 HIGH_RISK_ROLE / CANNOT_CHANGE_OWN_ROLE：弹窗里写专门的提示（中英文），弹窗不关', async () => {
  const user = setupUser();
  let code = 'HIGH_RISK_ROLE';
  loggedIn(
    {
      '/api/admin/staff/9': () => json(row({ canChangeRole: true })),
      '/api/admin/staff/roles': () => json([{ id: 20, name: '财务助理', code: '', highRisk: false, assignable: true }]),
      '/api/admin/staff/9/role': () => apiError(403, code, '', code === 'HIGH_RISK_ROLE' ? { role: '财务助理', perms: ['ZJ-04'] } : {}),
    },
    ME,
  );
  renderAt('/staff/9');
  await user.click(await screen.findByRole('button', { name: '改角色', hidden: true }, LONG));
  const dialog = await screen.findByRole('dialog', { hidden: true }, LONG);
  await user.click(within(dialog).getByRole('combobox', { name: '新角色', hidden: true }));
  await user.click(await screen.findByTitle('财务助理', {}, LONG));
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '转岗');
  await user.click(within(dialog).getByRole('checkbox', { hidden: true }));
  await user.click(okBtn(dialog, '保存'));
  expect(await within(dialog).findByTestId('modal-error', {}, LONG)).toHaveTextContent('角色「财务助理」带 ★ 权限点，只有超管能分给员工');
  code = 'CANNOT_CHANGE_OWN_ROLE';
  await user.click(okBtn(dialog, '保存'));
  await vi.waitFor(() => expect(within(dialog).getByTestId('modal-error')).toHaveTextContent('不能改自己的角色，请另一位有权限的人来改'), LONG);
  await act(() => i18n.changeLanguage('en'));
  await user.click(okBtn(dialog, 'Save'));
  await vi.waitFor(() => expect(within(dialog).getByTestId('modal-error')).toHaveTextContent('You cannot change your own role.'), LONG);
});

test('默认③ 角色带 ★、自己不是超管的已禁用员工：恢复按钮灰掉、写明"角色「带星」带 ★ 权限点：只有超管能恢复"，点了不弹窗不调接口（中英文）', async () => {
  const blocked = row({ status: 'DISABLED', roleName: '带星', canRestore: false, restoreBlocked: 'HIGH_RISK_ROLE' });
  const f = loggedIn({ '/api/admin/staff/9': () => json(blocked) }, ME);
  renderAt('/staff/9');
  const btn = await screen.findByRole('button', { name: '恢复', hidden: true }, LONG);
  expect(btn).toBeDisabled();
  expect(screen.getByTestId('restore-blocked')).toHaveTextContent('角色「带星」带 ★ 权限点：只有超管能恢复');
  await setupUser().click(btn);
  expect(screen.queryByRole('dialog', { hidden: true })).toBeNull();
  expect(bodyOf(f, '/api/admin/staff/9/restore')).toEqual([]);
  await act(() => i18n.changeLanguage('en'));
  expect(await screen.findByTestId('restore-blocked')).toHaveTextContent('Role "带星" has ★ permissions: only a super admin can restore');
});

test('默认③ 不是超管编辑带 ★ 的角色：数据范围灰掉、写明"数据范围只有超管能改"；不带 ★ 的角色能改范围；超管编辑带 ★ 的也能改；保存被拒 HIGH_RISK_SCOPE 有专门的提示', async () => {
  loggedIn({ '/api/admin/roles/permissions': () => json(GROUPS), '/api/admin/roles/20': () => json(detailOf(20, ['ZJ-01', 'ZJ-04'])) }, ME);
  const { unmount } = renderAt('/staff/roles/20');
  const scope = await screen.findByLabelText('数据范围（列表和统计只算范围内的数据）', { selector: 'input' }, LONG);
  expect(scope).toBeDisabled();
  expect(screen.getByTestId('scope-locked')).toHaveTextContent('这个角色带 ★ 权限点：数据范围只有超管能改。');
  unmount();
  loggedIn({ '/api/admin/roles/permissions': () => json(GROUPS), '/api/admin/roles/20': () => json(detailOf(20, ['ZJ-01'])) }, ME);
  const r2 = renderAt('/staff/roles/20');
  expect(await screen.findByLabelText('数据范围（列表和统计只算范围内的数据）', { selector: 'input' }, LONG)).not.toBeDisabled();
  expect(screen.queryByTestId('scope-locked')).toBeNull();
  r2.unmount();
  loggedIn({ '/api/admin/roles/permissions': () => json(asSa(GROUPS)), '/api/admin/roles/20': () => json(detailOf(20, ['ZJ-01', 'ZJ-04'])) }, SA);
  renderAt('/staff/roles/20');
  expect(await screen.findByLabelText('数据范围（列表和统计只算范围内的数据）', { selector: 'input' }, LONG)).not.toBeDisabled();
  expect(screen.queryByTestId('scope-locked')).toBeNull();
  expect(i18n.t('err.HIGH_RISK_SCOPE')).toBe('带 ★ 权限点的角色，数据范围只有超管能改');
});
