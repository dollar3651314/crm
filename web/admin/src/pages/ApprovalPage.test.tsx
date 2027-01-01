import { act, render, screen, within } from '@testing-library/react';
import { MemoryRouter, useNavigate } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { ME, apiError, bodyOf, json, loggedIn, type Handler, gateFirst, settle } from '../testsupport/api';
import { LONG, setupUser } from '../testsupport/user';
import { clearListState } from '../listState';
import { waitFor } from '@testing-library/react';

vi.setConfig({ testTimeout: 20_000 });

function renderAt(path: string) {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <Providers>
        <App />
      </Providers>
    </MemoryRouter>,
  );
}

/** 客服：有 SP-01（审批中心查看）和测试类型的审核权限（测试类型也用 SP-01） */
const CS = { ...ME, name: '客服K1', perms: ['SP-01'] };

const row = (over: object = {}) => ({
  id: 1,
  no: 'APR-2026-0001',
  type: 'TEST',
  typeName: { zh: '测试审批', en: 'Test approval' },
  summary: '测试单 A',
  initiatorType: 'STAFF',
  initiatorName: '发起人I',
  createdAt: '2026-12-09 10:00:00',
  status: 'PENDING',
  claimedByName: null,
  claimedByMe: false,
  due: { state: 'NORMAL', seconds: 86400, deadline: '2026-12-10 10:00:00' },
  finishedAt: null,
  canAct: true,
  ...over,
});
const list = (rows: object[], over: object = {}) => ({
  rows,
  types: [{ type: 'TEST', zh: '测试审批', en: 'Test approval' }],
  limit: 500,
  claimMinutes: 30,
  canCreateTest: true,
  ...over,
});
const detail = (over: object = {}) => ({
  ...row(),
  refId: null,
  resultReason: null,
  canWithdraw: false,
  suspends: [],
  history: [{ at: '2026-12-09 10:00:00', actor: '发起人I', actorType: 'STAFF', action: '新建', after: '{"status":"PENDING"}' }],
  claimMinutes: 30,
  isTest: true,
  ...over,
});

const routes = (extra: Record<string, Handler> = {}) => ({
  // n = 能领的（菜单角标、首页），mine = 能领的 + 我领取着的（"我的待办"标签，产品审查 PR #17 🟡6）
  '/api/admin/approvals/badge': () => json({ n: 2, mine: 3 }),
  ...extra,
});

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
  // B6-9b：时间段记在 sessionStorage（LB-6），每条用例从默认近 30 天开始
  clearListState();
});
afterEach(() => {
  vi.unstubAllGlobals();
});

test('AC-16-53 截止时间：剩正好 4 小时不标色，剩 3:59:59 标橙，正好到截止仍是橙（剩不到 1 分钟），过截止 1 秒标红（已超时）；已超时计入统计卡；截止时刻是服务器时间', async () => {
  loggedIn(
    routes({
      '/api/admin/approvals?tab=all&span=30d': () =>
        json(
          list([
            row({ id: 1, no: 'N-4H', due: { state: 'NORMAL', seconds: 14400, deadline: '2026-12-10 10:00:00' } }),
            row({ id: 2, no: 'N-4H-1S', due: { state: 'ORANGE', seconds: 14399, deadline: '2026-12-10 10:00:00' } }),
            row({ id: 3, no: 'N-0', due: { state: 'ORANGE', seconds: 0, deadline: '2026-12-10 10:00:00' } }),
            row({ id: 4, no: 'N-RED', due: { state: 'RED', seconds: -1, deadline: '2026-12-10 10:00:00' } }),
            row({ id: 5, no: 'N-DONE', status: 'APPROVED', due: null, finishedAt: '2026-12-09 11:00:00', canAct: false, why: 'FINISHED' }),
          ], { now: '2026-12-10 06:00:00' }),
        ),
    }),
    CS,
  );
  renderAt('/approvals?tab=all');
  const table = await screen.findByRole('table');
  const dueOf = async (no: string) => within((await within(table).findByRole('link', { name: no }, LONG)).closest('tr')!).queryByTestId('due');
  const n4 = (await dueOf('N-4H'))!;
  expect(n4).toHaveAttribute('data-state', 'NORMAL');
  expect(n4).toHaveTextContent('剩 4 小时 0 分钟');
  expect(n4.querySelector('.ant-tag')).toBeNull();
  const o = (await dueOf('N-4H-1S'))!;
  expect(o).toHaveAttribute('data-state', 'ORANGE');
  expect(o.querySelector('.ant-tag-orange')).toHaveTextContent('剩 3 小时 59 分钟');
  const z = (await dueOf('N-0'))!;
  expect(z.querySelector('.ant-tag-orange')).toHaveTextContent('剩 不到 1 分钟');
  const r = (await dueOf('N-RED'))!;
  expect(r.querySelector('.ant-tag-red')).toHaveTextContent('已超时 不到 1 分钟');
  expect(r).toHaveTextContent('截止 2026-12-10 10:00:00');
  // 页面不自动刷新：截止那一列表头写这份数据截至几点（服务器时间，PR #17 测试审查 🟢4）
  expect(screen.getByTestId('as-of')).toHaveTextContent('截至 06:00');
  expect(await dueOf('N-DONE')).toBeNull();
  expect(screen.getByTestId('kpi-overdue')).toHaveTextContent('1');
  expect(screen.getByTestId('kpi-finished')).toHaveTextContent('1');
  expect(screen.getByTestId('kpi-pending')).toHaveTextContent('4');
  // 英文
  await act(() => i18n.changeLanguage('en'));
  expect(await screen.findByText('Overdue by under 1 minute')).toBeInTheDocument();
  expect(screen.getByText('3h 59m left')).toBeInTheDocument();
});

test('AC-16-54 领取后过了 30 分钟再点通过：提示"已被释放，请重新领取"，页面刷新成待领取、出现"领取这张单"', async () => {
  let released = false;
  const f = loggedIn(
    routes({
      '/api/admin/approvals/1': () =>
        json(
          released
            ? detail()
            : detail({ status: 'CLAIMED', claimedByName: '客服K1', claimedByMe: true, claimUntil: '2026-12-09 10:30:00' }),
        ),
      '/api/admin/approvals/1/approve': () => {
        released = true;
        return apiError(409, 'CLAIM_EXPIRED', '已被释放，请重新领取');
      },
    }),
    CS,
  );
  const user = setupUser();
  renderAt('/approvals/1');
  expect(await screen.findByTestId('claim-until', {}, LONG)).toHaveTextContent('请在 2026-12-09 10:30:00 前提交');
  await user.click(screen.getByRole('button', { name: '通过' }));
  const dialog = await screen.findByRole('dialog');
  await user.click(within(dialog).getByRole('button', { name: '通过' }));
  expect(await screen.findByTestId('error')).toHaveTextContent('已被释放，请重新领取');
  expect(await screen.findByRole('button', { name: '领取这张单' }, LONG)).toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '驳回' })).toBeNull();
  expect(bodyOf(f, '/api/admin/approvals/1/approve')).toEqual([{}]);
});

test('AC-16-56 驳回原因必填：空的、只有空格和看不见的字都被拦、不调接口；可以换行，原样提交；后端拒绝（不允许的字符）的原因显示在弹窗里', async () => {
  let n = 0;
  const f = loggedIn(
    routes({
      '/api/admin/approvals/1': () => json(detail({ status: 'CLAIMED', claimedByName: '客服K1', claimedByMe: true, claimUntil: '2026-12-09 10:30:00' })),
      '/api/admin/approvals/1/reject': () => (n++ === 0 ? apiError(400, 'REASON_BAD_CHAR', 'x') : json({ ok: true })),
    }),
    CS,
  );
  const user = setupUser();
  renderAt('/approvals/1');
  await user.click(await screen.findByRole('button', { name: '驳回' }, LONG));
  const dialog = await screen.findByRole('dialog');
  const ok = () => within(dialog).getAllByRole('button').find((b) => b.textContent?.replace(/\s/g, '') === '驳回')!;
  await user.click(ok());
  expect(await within(dialog).findByTestId('modal-error')).toHaveTextContent('驳回原因必填');
  const box = within(dialog).getByLabelText('驳回原因（必填，会告诉提交人）');
  await user.type(box, '   \u200B\u3164 ');
  await user.click(ok());
  expect(within(dialog).getByTestId('modal-error')).toHaveTextContent('驳回原因必填');
  expect(bodyOf(f, '/api/admin/approvals/1/reject')).toEqual([]);
  await user.clear(box);
  await user.type(box, '资料不全{Enter}请补交护照');
  await user.click(ok());
  expect(await within(dialog).findByText('原因里有不允许的字符（控制字符、方向控制或看不见的字）')).toBeInTheDocument();
  await user.click(ok());
  expect(await screen.findByTestId('done')).toHaveTextContent('已驳回');
  expect(bodyOf(f, '/api/admin/approvals/1/reject')).toEqual([{ reason: '资料不全\n请补交护照' }, { reason: '资料不全\n请补交护照' }]);
});

test('我的待办：标签上是"能领的 + 我领取的"（不是角标的只数能领的）；统计卡也是 5 张（已挂起、已结束在这里是 0，crm-proto-gap-2 H8）；只有能领的单能勾选，批量领取提交勾选的单号，显示领到几张、跳过几张', async () => {
  const f = loggedIn(
    routes({
      '/api/admin/approvals?tab=mine&span=30d': () =>
        json(
          list([
            row({ id: 1, no: 'A1' }),
            row({ id: 2, no: 'A2' }),
            row({ id: 3, no: 'A3', status: 'CLAIMED', claimedByName: '客服K1', claimedByMe: true, canAct: true }),
            row({ id: 4, no: 'A4', canAct: false, why: 'SELF_INITIATED' }),
          ]),
        ),
      '/api/admin/approvals/claim-batch': () => json({ claimed: 1, skipped: 1, items: [] }),
    }),
    CS,
  );
  const user = setupUser();
  renderAt('/approvals');
  const table = await screen.findByRole('table');
  // 不能审的原因在宽屏的最后一列（jsdom 没有 matchMedia，按窄屏渲染不显示；详情页的用例验原因）
  expect(await within(table).findByText('A4', {}, LONG)).toBeInTheDocument();
  expect(await screen.findByTestId('tab-n-mine')).toHaveTextContent('3');
  expect(screen.getByTestId('kpi-pending')).toBeInTheDocument();
  // crm-proto-gap-2 H8（Amos 2026-12-30 定）：我的待办也是 5 张卡；这里没有已挂起、已结束的单，两张都是 0
  expect(screen.getByTestId('kpi-suspended')).toHaveTextContent('0');
  expect(screen.getByTestId('kpi-finished')).toHaveTextContent('0');
  expect(screen.getByTestId('kpi-pending')).toHaveTextContent('3');
  expect(screen.getByTestId('kpi-claimed')).toHaveTextContent('1');
  expect(within(table).getByText('我领取的')).toBeInTheDocument();
  // 按行找勾选框（*ByRole 在大表格里很慢，见 testsupport/user.ts）
  const cb = (no: string) => within(table).getByText(no).closest('tr')!.querySelector<HTMLInputElement>('input[type=checkbox]')!;
  expect(cb('A3')).toBeDisabled();
  expect(cb('A4')).toBeDisabled();
  expect(cb('A1')).toBeEnabled();
  const batch = () => screen.getByText(/批量领取/).closest('button')!;
  expect(batch()).toBeDisabled();
  await user.click(cb('A1'));
  await user.click(cb('A2'));
  expect(batch()).toHaveTextContent('批量领取（2）');
  await user.click(batch());
  expect(await screen.findByTestId('done')).toHaveTextContent('领到 1 张，跳过 1 张');
  expect(bodyOf(f, '/api/admin/approvals/claim-batch')).toEqual([{ ids: [1, 2] }]);
});

test('筛选和搜索：按状态、来源筛，搜单号 / 内容 / 提交人；统计卡跟着筛选后的结果', async () => {
  loggedIn(
    routes({
      '/api/admin/approvals?tab=all&span=30d': () =>
        json(
          list([
            row({ id: 1, no: 'B1', summary: '出金 1,200 USDT' }),
            row({ id: 2, no: 'B2', summary: '改杠杆', initiatorType: 'CUSTOMER', initiatorName: 'Sarah' }),
            row({ id: 3, no: 'B3', status: 'REJECTED', due: null, canAct: false, why: 'FINISHED' }),
          ]),
        ),
    }),
    CS,
  );
  const user = setupUser();
  renderAt('/approvals?tab=all');
  const table = await screen.findByRole('table');
  await within(table).findByRole('link', { name: 'B3' }, LONG);
  await user.type(screen.getByRole('searchbox', { name: '搜单号、内容、提交人' }), 'sarah');
  expect(within(table).queryByRole('link', { name: 'B1' })).toBeNull();
  expect(within(table).getByRole('link', { name: 'B2' })).toBeInTheDocument();
  expect(screen.getByTestId('kpi-pending')).toHaveTextContent('1');
  await user.clear(screen.getByRole('searchbox', { name: '搜单号、内容、提交人' }));
  expect(within(table).getByRole('link', { name: 'B1' })).toBeInTheDocument();
  expect(screen.getByTestId('kpi-finished')).toHaveTextContent('1');
});

test('crm-regression-fix-b#1 第 17 项：英文界面审批列表的摘要翻成英文（"KYC 认证 v1（C…）"）；搜英文、原中文都能搜到', async () => {
  await i18n.changeLanguage('en');
  loggedIn(
    routes({
      '/api/admin/approvals?tab=all&span=30d': () =>
        json(list([row({ id: 1, no: 'B1', summary: 'KYC 认证 v1（C8M3QZ7KD2X6）' }), row({ id: 2, no: 'B2', summary: '测试单 Z' })])),
    }),
    CS,
  );
  const user = setupUser();
  renderAt('/approvals?tab=all');
  const table = await screen.findByRole('table');
  await within(table).findByRole('link', { name: 'B1' }, LONG);
  expect(within(table).getByText('KYC verification v1 (C8M3QZ7KD2X6)')).toBeInTheDocument();
  expect(within(table).queryByText('KYC 认证 v1（C8M3QZ7KD2X6）')).toBeNull();
  const box = screen.getAllByRole('searchbox')[0];
  await user.type(box, 'verification');
  expect(within(table).getByRole('link', { name: 'B1' })).toBeInTheDocument();
  expect(within(table).queryByRole('link', { name: 'B2' })).toBeNull();
  await user.clear(box);
  await user.type(box, '认证');
  expect(within(table).getByRole('link', { name: 'B1' })).toBeInTheDocument();
  expect(within(table).queryByRole('link', { name: 'B2' })).toBeNull();
});

test('详情：别人审核中时写原因、没有领取按钮；已挂起时列出原因；已结束写结果和驳回原因；审批记录里系统释放写明原因', async () => {
  const d = (over: object) => () => json(detail(over));
  loggedIn(
    routes({
      '/api/admin/approvals/1': d({ status: 'CLAIMED', claimedByName: '客服K2', canAct: false, why: 'CLAIMED_BY_OTHER' }),
      '/api/admin/approvals/2': d({ id: 2, status: 'SUSPENDED', canAct: false, why: 'SUSPENDED', suspends: [{ id: 7, reason: '风控复核', at: '2026-12-09 10:05:00', by: '风控R' }] }),
      '/api/admin/approvals/3': d({
        id: 3,
        status: 'REJECTED',
        due: null,
        canAct: false,
        why: 'FINISHED',
        resultReason: '资料不全',
        finishedAt: '2026-12-09 11:00:00',
        claimMinutes: 45,
        history: [
          { at: '2026-12-09 10:00:00', actor: '发起人I', actorType: 'STAFF', action: '新建', after: '{}' },
          { at: '2026-12-09 10:01:00', actor: '客服K1', actorType: 'STAFF', action: '领取', after: '{}' },
          { at: '2026-12-09 10:46:00', actor: '系统', actorType: 'SYSTEM', action: '释放', after: '{"status":"PENDING","why":"TIMEOUT"}' },
          { at: '2026-12-09 11:00:00', actor: '客服K2', actorType: 'STAFF', action: '驳回', reason: '资料不全', after: '{}' },
        ],
      }),
    }),
    CS,
  );
  const r1 = renderAt('/approvals/1');
  expect(await screen.findByTestId('why', {}, LONG)).toHaveTextContent('你现在不能审：客服K2 审核中');
  expect(screen.queryByRole('button', { name: '领取这张单' })).toBeNull();
  r1.unmount();
  const r2 = renderAt('/approvals/2');
  expect(await screen.findByTestId('suspends', {}, LONG)).toHaveTextContent('风控复核（风控R · 2026-12-09 10:05:00）');
  r2.unmount();
  renderAt('/approvals/3');
  expect(await screen.findByTestId('result', {}, LONG)).toHaveTextContent('这张单的结果：已驳回，原因：资料不全');
  // 分钟数取配置（这里 45），不写死 30（产品审查 🟢3）
  expect(screen.getByText('2026-12-09 10:46:00 · 系统 · 释放（超过 45 分钟没提交）')).toBeInTheDocument();
});

test('发起人撤回：先弹确认（撤回不能恢复），取消不调接口；确认才调；撤回被拒（别人已领取）显示原因；自己建的单顶部提示换账号领取', async () => {
  const f = loggedIn(
    routes({
      '/api/admin/approvals/1': () => json(detail({ canWithdraw: true, canAct: false, why: 'SELF_INITIATED' })),
      '/api/admin/approvals/1/withdraw': () => apiError(409, 'NOT_WITHDRAWABLE', 'x', { by: '客服K2' }),
    }),
    CS,
  );
  const user = setupUser();
  renderAt('/approvals/1');
  expect(await screen.findByTestId('self-hint', {}, LONG)).toHaveTextContent('你自己不能审自己建的单：请用另一个有审批中心权限的账号领取');
  expect(screen.queryByTestId('why')).toBeNull();
  await user.click(await screen.findByRole('button', { name: '撤回' }, LONG));
  let dialog = await screen.findByRole('dialog');
  expect(within(dialog).getByTestId('withdraw-confirm')).toHaveTextContent('撤回后这张单结束，审核人不能再领取或审批，撤回不能恢复');
  await user.click(within(dialog).getByRole('button', { name: /取\s*消/ }));
  expect(bodyOf(f, '/api/admin/approvals/1/withdraw')).toEqual([]);
  await user.click(screen.getByRole('button', { name: '撤回' }));
  dialog = await screen.findByRole('dialog');
  await user.click(within(dialog).getAllByRole('button').find((b) => b.textContent?.replace(/\s/g, '') === '撤回')!);
  expect(await screen.findByTestId('error')).toHaveTextContent('客服K2 已领取，不能撤回');
  expect(bodyOf(f, '/api/admin/approvals/1/withdraw')).toEqual([{}]);
});

test('通过时原流程检查不过（测试单）：提示不能通过、留在审核中', async () => {
  loggedIn(
    routes({
      '/api/admin/approvals/1': () => json(detail({ status: 'CLAIMED', claimedByName: '客服K1', claimedByMe: true })),
      '/api/admin/approvals/1/approve': () => apiError(409, 'HANDLER_REJECTED', 'x', { why: 'TEST_CHECK_FAILED' }),
    }),
    CS,
  );
  const user = setupUser();
  renderAt('/approvals/1');
  await user.click(await screen.findByRole('button', { name: '通过' }, LONG));
  await user.click(within(await screen.findByRole('dialog')).getByRole('button', { name: '通过' }));
  expect(await screen.findByTestId('error')).toHaveTextContent('不能通过：测试单模拟原流程的检查没过，单子留在审核中（可以驳回）');
});

test('#347 审查 crm-review#79 🔴1：旧 IB 申请单通过时后端回 HANDLER_REJECTED、why = OLD_APPLY_RESAVE → 按 why 显示"先在 IB 申请页第 1 步保存"', async () => {
  loggedIn(
    routes({
      '/api/admin/approvals/1': () => json(detail({ status: 'CLAIMED', claimedByName: '客服K1', claimedByMe: true })),
      '/api/admin/approvals/1/approve': () => apiError(409, 'HANDLER_REJECTED', '不能通过：x', { why: 'OLD_APPLY_RESAVE' }),
    }),
    CS,
  );
  const user = setupUser();
  renderAt('/approvals/1');
  await user.click(await screen.findByRole('button', { name: '通过' }, LONG));
  await user.click(within(await screen.findByRole('dialog')).getByRole('button', { name: '通过' }));
  expect(await screen.findByTestId('error')).toHaveTextContent('不能通过：这是 2026-12-23 之前提交的旧申请，缺上级信息：请在 IB 申请页审核第 1 步点“保存”补上，再点通过');
});

test('R-16-10：会产生生效时刻的类型在夏令时结束那一小时（dstLocked）"通过"灰、看到提示，驳回照常；后端拒时（DST_END_HOUR）提示同一句', async () => {
  loggedIn(
    routes({
      '/api/admin/approvals/1': () => json(detail({ status: 'CLAIMED', claimedByName: '客服K1', claimedByMe: true, dstLocked: true })),
    }),
    CS,
  );
  renderAt('/approvals/1');
  expect(await screen.findByRole('button', { name: '通过' }, LONG)).toBeDisabled();
  expect(screen.getByTestId('dst-locked')).toHaveTextContent('夏令时切换中，请 09:00 后再批');
  expect(screen.getByRole('button', { name: '驳回' })).toBeEnabled();
});

test('R-16-10：页面打开时还没到那一小时、点通过时后端回 409 DST_END_HOUR → 提示"夏令时切换中，请 09:00 后再批"', async () => {
  loggedIn(
    routes({
      '/api/admin/approvals/1': () => json(detail({ status: 'CLAIMED', claimedByName: '客服K1', claimedByMe: true, dstLocked: false })),
      '/api/admin/approvals/1/approve': () => apiError(409, 'DST_END_HOUR', 'x'),
    }),
    CS,
  );
  const user = setupUser();
  renderAt('/approvals/1');
  await user.click(await screen.findByRole('button', { name: '通过' }, LONG));
  await user.click(within(await screen.findByRole('dialog')).getByRole('button', { name: '通过' }));
  expect(await screen.findByTestId('error')).toHaveTextContent('夏令时切换中，请 09:00 后再批');
  expect(screen.queryByTestId('dst-locked')).toBeNull();
});

test('新建测试审批单：只在后端说能建（非生产）时有按钮；"审什么"必填，提交后进详情', async () => {
  const f = loggedIn(
    routes({
      '/api/admin/approvals?tab=mine&span=30d': () => json(list([])),
      '/api/admin/approvals/test': () => json({ id: 9 }),
      '/api/admin/approvals/9': () => json(detail({ id: 9, no: 'APR-9', summary: '演示单' })),
    }),
    CS,
  );
  const user = setupUser();
  const r = renderAt('/approvals');
  await user.click(await screen.findByRole('button', { name: '新建测试审批单' }, LONG));
  const dialog = await screen.findByRole('dialog');
  const ok = () => within(dialog).getAllByRole('button').find((b) => b.textContent?.replace(/\s/g, '') === '新建')!;
  await user.click(ok());
  expect(await within(dialog).findByTestId('modal-error')).toHaveTextContent('"审什么"必填');
  // 截止三选一（默认 24 小时后），提示自动释放要等的分钟数（取配置）、自己建的单自己审不了
  expect(within(dialog).getByText('自动释放要等 30 分钟：领取后 30 分钟内不提交，单子自动回到待领取。')).toBeInTheDocument();
  expect(within(dialog).getByTestId('self-hint')).toHaveTextContent('你自己不能审自己建的单');
  const radios = within(dialog).getAllByRole('radio');
  expect(radios.map((x) => x.closest('label')!.textContent)).toEqual(['24 小时后（默认）', '3 小时后（看橙色）', '1 小时前已超时（看红色）']);
  expect(radios[0]).toBeChecked();
  await user.type(within(dialog).getByLabelText('审什么（必填，最多 200 个字）'), '演示单');
  await user.click(radios[1]);
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(ok());
  expect(await screen.findByText('演示单', {}, LONG)).toBeInTheDocument();
  expect(bodyOf(f, '/api/admin/approvals/test')).toEqual([{ summary: '演示单', failOnApprove: true, deadlineMinutes: 180 }]);
  r.unmount();
  loggedIn(routes({ '/api/admin/approvals?tab=mine&span=30d': () => json(list([], { canCreateTest: false })) }), CS);
  renderAt('/approvals');
  expect(await screen.findByText('你现在没有要审的单子（切到"全部"能看到别人的单子）', {}, LONG)).toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '新建测试审批单' })).toBeNull();
});

test('R-12 首页待办（第 1 批 D4-b 起按各模块的待办合起来，审批合成一条）：有 SP-01 的看到"待领取审批单 3 张"排在最上面、按钮进审批中心，菜单"审批中心"带角标 3、"首页待办"带角标 1；没有 SP-01 的看不到审批这一条、不调审批接口', async () => {
  const todo = { source: 'APPROVAL', titleZh: '待领取审批单 3 张', titleEn: '3 approvals waiting to be claimed', dueAt: '2026-12-10 10:00:00', overdue: false, link: '/approvals', actionZh: '去审批中心领取', actionEn: 'Go to approvals' };
  const f = loggedIn(routes({ '/api/admin/approvals/badge': () => json({ n: 3 }), '/api/admin/home/todos': () => json({ items: [todo], now: '2026-12-10 08:00:00' }) }), CS);
  const r = renderAt('/home');
  const hero = await screen.findByTestId('home-hero', {}, LONG);
  expect(within(hero).getByTestId('hero-title')).toHaveTextContent('待领取审批单 3 张');
  expect(within(hero).getByRole('button', { name: '去审批中心领取' })).toBeInTheDocument();
  const nav = screen.getByRole('navigation', { name: '主菜单' });
  expect(within(nav).getByRole('link', { name: /审批中心/ })).toHaveTextContent('审批中心3');
  expect(within(nav).getByRole('link', { name: /首页待办/ })).toHaveTextContent('首页待办1');
  r.unmount();
  vi.unstubAllGlobals();
  const g = loggedIn({ '/api/admin/home/todos': () => json({ items: [], now: '2026-12-10 08:00:00' }) }, { ...ME, perms: ['ZJ-01'] });
  renderAt('/home');
  expect(await screen.findByText('现在没事要做', {}, LONG)).toBeInTheDocument();
  expect(screen.queryByTestId('home-hero')).toBeNull();
  expect(g.mock.calls.some(([u]) => String(u).startsWith('/api/admin/approvals'))).toBe(false);
  expect(f).toHaveBeenCalled();
});

test('没有 SP-01：直接输审批中心、审批单网址显示"没有权限"，不调审批接口', async () => {
  const f = loggedIn({}, { ...ME, perms: ['ZJ-01'] });
  const r = renderAt('/approvals/1');
  expect(await screen.findByText('没有权限', {}, LONG)).toBeInTheDocument();
  r.unmount();
  renderAt('/approvals');
  expect(await screen.findByText('没有权限', {}, LONG)).toBeInTheDocument();
  expect(f.mock.calls.some(([u]) => String(u).startsWith('/api/admin/approvals'))).toBe(false);
});

test('测试单专用区（产品审查 PR #17 🔴1）：虚线框写明只在测试环境有；模拟挂起要填原因（空的不调接口），调 test-suspend；每条原因后"解除这个原因"调 test-unsuspend；不是测试单、已结束的没有这一块', async () => {
  let suspends = [{ id: 5, reason: '风控限制出金', at: '2026-12-09 10:05:00', by: '发起人I' }];
  const f = loggedIn(
    routes({
      '/api/admin/approvals/1': () => json(detail({ status: suspends.length ? 'SUSPENDED' : 'PENDING', canAct: false, why: 'SELF_INITIATED', suspends })),
      '/api/admin/approvals/1/test-suspend': () => json({ suspendId: 6 }),
      '/api/admin/approvals/1/test-unsuspend/5': () => {
        suspends = [];
        return json({ left: 0 });
      },
      '/api/admin/approvals/2': () => json(detail({ id: 2, isTest: false })),
      '/api/admin/approvals/3': () => json(detail({ id: 3, status: 'APPROVED', due: null, canAct: false, why: 'FINISHED', finishedAt: '2026-12-09 11:00:00' })),
    }),
    CS,
  );
  const user = setupUser();
  const r1 = renderAt('/approvals/1');
  const box = await screen.findByTestId('test-box', {}, LONG);
  expect(box).toHaveTextContent('测试用');
  expect(box).toHaveTextContent('只在测试环境有');
  expect(box).toHaveTextContent('风控限制出金');
  await user.click(within(box).getByRole('button', { name: '模拟挂起' }));
  const dialog = await screen.findByRole('dialog');
  const ok = () => within(dialog).getAllByRole('button').find((b) => b.textContent?.replace(/\s/g, '') === '模拟挂起')!;
  await user.click(ok());
  expect(await within(dialog).findByTestId('modal-error')).toHaveTextContent('挂起原因必填');
  expect(bodyOf(f, '/api/admin/approvals/1/test-suspend')).toEqual([]);
  await user.type(within(dialog).getByLabelText('挂起原因（必填，最多 200 个字）'), '入金冲正');
  await user.click(ok());
  expect(await screen.findByTestId('done')).toHaveTextContent('已挂起');
  expect(bodyOf(f, '/api/admin/approvals/1/test-suspend')).toEqual([{ reason: '入金冲正' }]);
  await user.click(within(screen.getByTestId('test-box')).getByRole('button', { name: '解除这个原因' }));
  expect(await screen.findByText('已解除这个原因')).toBeInTheDocument();
  expect(bodyOf(f, '/api/admin/approvals/1/test-unsuspend/5')).toEqual([{}]);
  expect(await within(await screen.findByTestId('test-box')).findByText('现在没有挂起原因')).toBeInTheDocument();
  r1.unmount();
  const r2 = renderAt('/approvals/2');
  expect(await screen.findByText('测试单 A', {}, LONG)).toBeInTheDocument();
  expect(screen.queryByTestId('test-box')).toBeNull();
  r2.unmount();
  renderAt('/approvals/3');
  expect(await screen.findByTestId('result', {}, LONG)).toBeInTheDocument();
  expect(screen.queryByTestId('test-box')).toBeNull();
});

test('列表整行单击进详情（产品审查 PR #17 🟡1）：点"审什么"那一格就进；键盘 Tab 到行上按回车也进；点勾选框只勾选、不跳', async () => {
  loggedIn(
    routes({
      '/api/admin/approvals?tab=mine&span=30d': () => json(list([row({ id: 1, no: 'A1', summary: '点我' }), row({ id: 2, no: 'A2', summary: '按回车' })])),
      '/api/admin/approvals/1': () => json(detail({ id: 1, no: 'A1', summary: '详情一' })),
      '/api/admin/approvals/2': () => json(detail({ id: 2, no: 'A2', summary: '详情二' })),
    }),
    CS,
  );
  const user = setupUser();
  const r = renderAt('/approvals');
  const table = await screen.findByRole('table');
  const tr = (no: string) => within(table).getByText(no).closest('tr')!;
  await within(table).findByText('A1', {}, LONG);
  await user.click(tr('A1').querySelector<HTMLInputElement>('input[type=checkbox]')!);
  expect(tr('A1').querySelector<HTMLInputElement>('input[type=checkbox]')).toBeChecked();
  expect(screen.queryByText('详情一')).toBeNull();
  await user.click(within(table).getByText('点我'));
  expect(await screen.findByText('详情一', {}, LONG)).toBeInTheDocument();
  r.unmount();
  renderAt('/approvals');
  const t2 = await screen.findByRole('table');
  await within(t2).findByText('A2', {}, LONG);
  const row2 = within(t2).getByText('A2').closest('tr')!;
  expect(row2).toHaveAttribute('tabindex', '0');
  act(() => row2.focus());
  await user.keyboard('{Enter}');
  expect(await screen.findByText('详情二', {}, LONG)).toBeInTheDocument();
});

test('手机宽度（产品审查 PR #17 🟡2、🟢2）：统计缩成一行小字；筛选收进"筛选"按钮，点开才出来；"新建测试审批单"是文字按钮', async () => {
  vi.stubGlobal('matchMedia', (q: string) => ({ matches: true, media: q, onchange: null, addListener: () => {}, removeListener: () => {}, addEventListener: () => {}, removeEventListener: () => {}, dispatchEvent: () => false }));
  loggedIn(routes({ '/api/admin/approvals?tab=all&span=30d': () => json(list([row({ id: 1, no: 'A1' }), row({ id: 2, no: 'A2', due: { state: 'RED', seconds: -60, deadline: '2026-12-09 10:00:00' } })])) }), CS);
  const user = setupUser();
  renderAt('/approvals?tab=all');
  const line = await screen.findByTestId('kpi-line', {}, LONG);
  expect(line).toHaveTextContent('待领取 2 · 已挂起 0 · 审核中 0 · 已超时 1 · 已结束 0');
  expect(document.querySelector('.lstats')).toBeNull();
  const filters = document.getElementById('apr-filters')!;
  expect(filters).not.toBeVisible();
  const toggle = screen.getByTestId('filters-toggle');
  expect(toggle).toHaveAttribute('aria-expanded', 'false');
  await user.click(toggle);
  expect(filters).toBeVisible();
  expect(toggle).toHaveAttribute('aria-expanded', 'true');
  expect(screen.getByRole('button', { name: '新建测试审批单' })).toHaveClass('ant-btn-link');
});

test('原因可以换行（Amos 2026-12-11）：挂起原因、结果里的驳回原因、审批记录里的原因都按换行显示（bdi 隔开方向、white-space: pre-line），控制符照样看得见', async () => {
  const d = (over: object) => () => json(detail(over));
  loggedIn(
    routes({
      '/api/admin/approvals/2': d({ id: 2, status: 'SUSPENDED', canAct: false, why: 'SUSPENDED', suspends: [{ id: 7, reason: '风控复核\n第二行', at: '2026-12-09 10:05:00', by: '风控R' }] }),
      '/api/admin/approvals/3': d({
        id: 3,
        status: 'REJECTED',
        due: null,
        canAct: false,
        why: 'FINISHED',
        resultReason: '资料不全\n缺身份证‮反面',
        finishedAt: '2026-12-09 11:00:00',
        history: [{ at: '2026-12-09 11:00:00', actor: '客服K2', actorType: 'STAFF', action: '驳回', reason: '资料不全\n缺身份证‮反面', after: '{}' }],
      }),
    }),
    CS,
  );
  const r2 = renderAt('/approvals/2');
  const sus = await screen.findByTestId('suspends', {}, LONG);
  const b = sus.querySelector('bdi.bidi-ml') as HTMLElement;
  expect(b.textContent).toBe('风控复核\n第二行');
  expect(sus).toHaveTextContent('（风控R · 2026-12-09 10:05:00）');
  r2.unmount();
  renderAt('/approvals/3');
  const result = await screen.findByTestId('result', {}, LONG);
  expect(result).toHaveTextContent('这张单的结果：已驳回，原因：');
  expect((result.querySelector('bdi.bidi-ml') as HTMLElement).textContent).toBe('资料不全\n缺身份证\\u202E反面');
  const hist = document.querySelector('.aphist .apr-reason bdi.bidi-ml') as HTMLElement;
  expect(hist.textContent).toBe('资料不全\n缺身份证\\u202E反面');
});

// 第 5 批 B5-4 提佣审批（类型 CWD）：审批单详情里"提佣核对"一块；有红色异常时"通过"要写说明（R-11-12、FL-Q38）。钱和并发由 crm-app 的 CommissionWithdrawalDbTest 管。
const cwdReview = (over: object = {}) => ({
  txNo: 'CWD-1', customerNo: 'C1', customerName: 'IB-A', amount: '10.00', balance: '12.00', frozen: '10.00', available: '2.00', since: null,
  itemCount: 2, itemTotal: '12.00',
  byDay: [{ key: '2027-01-05', deals: 2, lots: '2.00', amount: '12.00' }], byCustomer: [], byProduct: [],
  recompute: { status: 'DIFF', booked: '12.00', recomputed: '10.00', diff: '2.00',
    cells: [{ cell: 'G × EURUSD', planVersion: 1, chainVersion: 1, rate: '5.00', lots: '2.00', recomputed: '10.00', booked: '12.00' }] },
  anomalies: {
    shortHold: { short: 0, total: 2, pct: 0, red: false }, sameIp: { customers: [], red: false },
    ownAccount: { deals: 0, lots: '0.00', amount: '0.00', yellow: false }, hedged: { deals: 0, yellow: false },
    commissionFrozen: { frozen: false, red: false }, month: { thisMonth: '12.00', lastMonth: '0.00', pct: null, yellow: false },
  },
  red: ['RECOMPUTE'], yellow: [], history: [],
  ...over,
});

test('AC-11-12 提佣审批：核对块显示金额、重算差额和红条；有红项时确认框要写说明才能点通过，说明随 approve 提交', async () => {
  const f = loggedIn(
    routes({
      '/api/admin/approvals/1': () => json(detail({ type: 'CWD', refId: '55', isTest: false, status: 'CLAIMED', claimedByName: '客服K1', claimedByMe: true })),
      '/api/admin/commission/withdrawals/55': () => json(cwdReview()),
      '/api/admin/approvals/1/approve': () => json({}),
    }),
    { ...CS, perms: ['SP-01', 'SP-07'] },
  );
  const user = setupUser();
  renderAt('/approvals/1');
  expect(await screen.findByTestId('cwd-red', {}, LONG)).toHaveTextContent('重算和入账不一致');
  expect(screen.getByTestId('cwd-diff')).toHaveTextContent('差 2.00');
  await user.click(screen.getByRole('button', { name: '通过' }));
  const dialog = await screen.findByRole('dialog');
  const ok = within(dialog).getByRole('button', { name: '通过' });
  expect(ok).toBeDisabled();
  await user.type(within(dialog).getByTestId('approve-note'), '已核对，差额是调价前的单');
  expect(ok).toBeEnabled();
  await user.click(ok);
  await vi.waitFor(() => expect(bodyOf(f, '/api/admin/approvals/1/approve')).toEqual([{ note: '已核对，差额是调价前的单' }]));
});

test('提佣审批没有红项：确认框不要说明，approve 不带 note', async () => {
  const f = loggedIn(
    routes({
      '/api/admin/approvals/1': () => json(detail({ type: 'CWD', refId: '55', isTest: false, status: 'CLAIMED', claimedByName: '客服K1', claimedByMe: true })),
      '/api/admin/commission/withdrawals/55': () => json(cwdReview({ red: [], recompute: { status: 'SAME', booked: '12.00', recomputed: '12.00', diff: '0.00', cells: [] } })),
      '/api/admin/approvals/1/approve': () => json({}),
    }),
    { ...CS, perms: ['SP-01', 'SP-07'] },
  );
  const user = setupUser();
  renderAt('/approvals/1');
  expect(await screen.findByTestId('cwd-review', {}, LONG)).toBeInTheDocument();
  expect(screen.queryByTestId('cwd-red')).toBeNull();
  await user.click(screen.getByRole('button', { name: '通过' }));
  const dialog = await screen.findByRole('dialog');
  expect(within(dialog).queryByTestId('approve-note')).toBeNull();
  await user.click(within(dialog).getByRole('button', { name: '通过' }));
  await vi.waitFor(() => expect(bodyOf(f, '/api/admin/approvals/1/approve')).toEqual([{}]));
});


// 第 6 批 B6-9b LB-2（AC-35-06 L4）：按提交时间默认近 30 天、前端显式发（后端不带时间参数不筛）
const MINE30 = '/api/admin/approvals?tab=mine&span=30d';
const calls = (f: ReturnType<typeof loggedIn>) => f.mock.calls.map(([u]) => String(u)).filter((u) => u.startsWith('/api/admin/approvals?'));

test('B6-9b L4 审批中心按提交时间：首次请求就带 span=30d、下拉显示"近 30 天"、写后端回的起止；选"近 7 天"发 span=7d；切到"全部"标签照样带时间段', async () => {
  const f = loggedIn(routes({
    [MINE30]: () => json(list([row({ id: 1, no: 'A1', summary: '近的单' })], { from: '2026-11-10', to: '2026-12-09' })),
    '/api/admin/approvals?tab=mine&span=7d': () => json(list([], { from: '2026-12-03', to: '2026-12-09' })),
    '/api/admin/approvals?tab=all&span=7d': () => json(list([], { from: '2026-12-03', to: '2026-12-09' })),
  }), CS);
  renderAt('/approvals');
  expect(await screen.findByText('近的单', {}, LONG)).toBeInTheDocument();
  expect(calls(f)[0]).toBe(MINE30);
  const box = screen.getByRole('combobox', { name: '日期范围' });
  expect(box.closest('.ant-select')).toHaveTextContent('近 30 天');
  expect(screen.getByTestId('range-hint')).toHaveTextContent('2026-11-10 至 2026-12-09');
  const user = setupUser();
  await user.click(box);
  await user.click(await screen.findByTitle('近 7 天', {}, LONG));
  await waitFor(() => expect(calls(f)).toContain('/api/admin/approvals?tab=mine&span=7d'), LONG);
  await user.click(screen.getByRole('tab', { name: /全部/ }));
  await waitFor(() => expect(calls(f)).toContain('/api/admin/approvals?tab=all&span=7d'), LONG);
  for (const u of calls(f)) expect(u).toMatch(/[?&](span|from|to)=/);
});

test('B6-9b L4（主会话 12-22 定）："我的待办"里有早于所选时间段的单 → 顶部写"另有 N 条待办早于所选时间段"，点"看全部"发 span=all；没有就不写', async () => {
  const f = loggedIn(routes({
    [MINE30]: () => json(list([row()], { from: '2026-11-10', to: '2026-12-09', olderMine: 2 })),
    '/api/admin/approvals?tab=mine&span=all': () => json(list([row()], { from: '2025-12-09', to: '2026-12-09', olderMine: 0 })),
  }), CS);
  renderAt('/approvals');
  expect(await screen.findByTestId('older-mine', {}, LONG)).toHaveTextContent('另有 2 条待办早于所选时间段');
  await setupUser().click(screen.getByTestId('older-mine-all'));
  await waitFor(() => expect(calls(f)).toContain('/api/admin/approvals?tab=mine&span=all'), LONG);
  await waitFor(() => expect(screen.queryByTestId('older-mine')).toBeNull(), LONG);
  expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('全部');
});

test('#125 审查 🟡1："我的待办"选"全部"后端真不限时间：400 天前的待办也列出来、范围提示写"全部时间"、不再提示；万一"全部"时还回了挡掉的单数，只提示不放按钮（点了也看不到更多）', async () => {
  let older = 0;
  loggedIn(routes({
    [MINE30]: () => json(list([row()], { from: '2026-11-10', to: '2026-12-09', olderMine: 1 })),
    '/api/admin/approvals?tab=mine&span=all': () => json(list([row(), row({ id: 9, no: 'APR-2025-0009', summary: '400 天前的待办', createdAt: '2025-11-04 10:00:00' })], { from: null, to: '2026-12-09', olderMine: older })),
  }), CS);
  const { unmount } = renderAt('/approvals');
  await setupUser().click(await screen.findByTestId('older-mine-all', {}, LONG));
  expect(await screen.findByText('400 天前的待办', {}, LONG)).toBeInTheDocument();
  expect(screen.getByTestId('range-hint')).toHaveTextContent('全部时间');
  expect(screen.queryByTestId('older-mine')).toBeNull();
  unmount();
  older = 3;
  renderAt('/approvals');
  expect(await screen.findByTestId('older-mine', {}, LONG)).toHaveTextContent('另有 3 条待办早于所选时间段');
  expect(screen.queryByTestId('older-mine-all')).toBeNull();
});

test('B6-9b L4：选"近 7 天"没有单 →"没有符合筛选的结果"，点"清除筛选"回到近 30 天（再发 span=30d）；默认时间段下没有单 → 空状态说明只显示所选时间段', async () => {
  let n = 0;
  const f = loggedIn(routes({
    [MINE30]: () => json(list(n++ === 0 ? [row()] : [])),
    '/api/admin/approvals?tab=mine&span=7d': () => json(list([])),
  }), CS);
  renderAt('/approvals');
  await screen.findByText('测试单 A', {}, LONG);
  const user = setupUser();
  await user.click(screen.getByRole('combobox', { name: '日期范围' }));
  await user.click(await screen.findByTitle('近 7 天', {}, LONG));
  await user.click(await screen.findByTestId('clear-filters', {}, LONG));
  await waitFor(() => expect(calls(f).slice(-1)[0]).toBe(MINE30), LONG);
  expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('近 30 天');
  expect(await screen.findByTestId('empty-span', {}, LONG)).toHaveTextContent('只显示所选时间段');
});

test('B6-9b L4：选"自定义"没填日期仍发 span=30d；自定义超过 12 个月先在前端拦（不发请求、写提示）；时间段记在 sessionStorage，重新打开还是上次选的；接口出错时不留上一次的行和范围提示', async () => {
  const f = loggedIn(routes({
    [MINE30]: () => json(list([row()], { from: '2026-11-10', to: '2026-12-09' })),
    '/api/admin/approvals?tab=mine&span=7d': () => json(list([row()], { from: '2026-12-03', to: '2026-12-09' })),
    '/api/admin/approvals?tab=all&span=7d': () => apiError(500, 'BOOM'),
  }), CS);
  const { unmount } = renderAt('/approvals');
  await screen.findByText('测试单 A', {}, LONG);
  const user = setupUser();
  await user.click(screen.getByRole('combobox', { name: '日期范围' }));
  await user.click(await screen.findByTitle('自定义', {}, LONG));
  const start = await screen.findByPlaceholderText('开始日期', {}, LONG);
  for (const u of calls(f)) expect(u, '每个列表请求都带时间参数').toMatch(/[?&](span|from|to)=/);
  const before = calls(f).length;
  await user.click(start);
  await user.type(start, '2025-01-01');
  const end = screen.getByPlaceholderText('结束日期');
  await user.click(end);
  await user.type(end, '2026-12-09{enter}');
  expect(await screen.findByTestId('range-err', {}, LONG)).toHaveTextContent('最长 12 个月');
  expect(calls(f).filter((u) => u.includes('from=2025-01-01'))).toEqual([]);
  expect(calls(f).length).toBe(before);
  expect(screen.queryByText('测试单 A')).toBeNull();
  await user.click(screen.getByRole('combobox', { name: '日期范围' }));
  await user.click(await screen.findByTitle('近 7 天', {}, LONG));
  await waitFor(() => expect(screen.getByTestId('range-hint')).toHaveTextContent('2026-12-03 至 2026-12-09'), LONG);
  expect(screen.getByText('测试单 A')).toBeInTheDocument();
  // 同一页里换到出错的请求：上一次的行和范围提示都不留
  await user.click(screen.getByRole('tab', { name: /全部/ }));
  expect(await screen.findByTestId('error', {}, LONG)).toBeInTheDocument();
  expect(screen.queryByText('测试单 A')).toBeNull();
  expect(screen.queryByTestId('range-hint')).toBeNull();
  unmount();
  renderAt('/approvals');
  await waitFor(() => expect(calls(f).filter((u) => u === '/api/admin/approvals?tab=mine&span=7d').length).toBeGreaterThanOrEqual(2), LONG);
  expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('近 7 天');
});

// crm-latest-request#2（审查 #44 🟡1）："我的待办"那次压住不回，切到"全部"标签的先回来；等只在新回应里的"新标签的单"，再放行旧的——"旧标签的单"不被盖回来
test('审批列表后发先至：先发的标签后回来，不盖掉后切的标签', async () => {
  const g = gateFirst(() => json(list([row({ id: 1, no: 'A1', summary: '旧标签的单' })], { from: '2026-11-10', to: '2026-12-09' })));
  loggedIn(routes({
    [MINE30]: g.handler,
    '/api/admin/approvals?tab=all&span=30d': () => json(list([row({ id: 2, no: 'A2', summary: '新标签的单' })], { from: '2026-11-10', to: '2026-12-09' })),
  }), CS);
  renderAt('/approvals');
  await waitFor(() => expect(g.calls()).toBe(1), LONG);
  const user = setupUser();
  await user.click(await screen.findByRole('tab', { name: /全部/ }, LONG));
  expect(await screen.findByText('新标签的单', {}, LONG)).toBeInTheDocument();
  g.release();
  await settle();
  expect(screen.getByText('新标签的单')).toBeInTheDocument();
  expect(screen.queryByText('旧标签的单')).toBeNull();
});

// crm-latest-request#3（审查 #45 🟡A）：审批详情页换单时是同一个组件（/approvals/:id 复用），id 变了重新拉。
// 1 号单压住不回，跳到 2 号单的先回来；等只在新回应里的"第二张单"，再放行 1 号的——不盖掉
test('审批详情后发先至：换了审批单，上一张的详情后回来不盖掉这一张', async () => {
  let go: (p: string) => void = () => {};
  function Nav() { const n = useNavigate(); go = n; return null; }
  const g = gateFirst(() => json(detail({ summary: '第一张单' })));
  loggedIn(routes({
    '/api/admin/approvals/1': g.handler,
    '/api/admin/approvals/2': () => json(detail({ id: 2, no: 'APR-2026-0002', summary: '第二张单' })),
  }), CS);
  render(<MemoryRouter initialEntries={['/approvals/1']}><Providers><App /><Nav /></Providers></MemoryRouter>);
  await waitFor(() => expect(g.calls()).toBe(1), LONG);
  act(() => go('/approvals/2'));
  expect(await screen.findByText('第二张单', {}, LONG)).toBeInTheDocument();
  g.release();
  await settle();
  expect(screen.getByText('第二张单')).toBeInTheDocument();
  expect(screen.queryByText('第一张单')).toBeNull();
});
