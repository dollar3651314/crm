import { act, render, screen, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { ME, apiError, bodyOf, json, loggedIn, type Handler } from '../testsupport/api';
import { LONG, setupUser } from '../testsupport/user';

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
  '/api/admin/approvals/badge': () => json({ n: 2 }),
  ...extra,
});

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
});
afterEach(() => {
  vi.unstubAllGlobals();
});

test('AC-16-53 截止时间：剩正好 4 小时不标色，剩 3:59:59 标橙，正好到截止仍是橙（剩不到 1 分钟），过截止 1 秒标红（已超时）；已超时计入统计卡；截止时刻是服务器时间', async () => {
  loggedIn(
    routes({
      '/api/admin/approvals?tab=all': () =>
        json(
          list([
            row({ id: 1, no: 'N-4H', due: { state: 'NORMAL', seconds: 14400, deadline: '2026-12-10 10:00:00' } }),
            row({ id: 2, no: 'N-4H-1S', due: { state: 'ORANGE', seconds: 14399, deadline: '2026-12-10 10:00:00' } }),
            row({ id: 3, no: 'N-0', due: { state: 'ORANGE', seconds: 0, deadline: '2026-12-10 10:00:00' } }),
            row({ id: 4, no: 'N-RED', due: { state: 'RED', seconds: -1, deadline: '2026-12-10 10:00:00' } }),
            row({ id: 5, no: 'N-DONE', status: 'APPROVED', due: null, finishedAt: '2026-12-09 11:00:00', canAct: false, why: 'FINISHED' }),
          ]),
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

test('我的待办：标签上是待领取数；只有能领的单能勾选，批量领取提交勾选的单号，显示领到几张、跳过几张', async () => {
  const f = loggedIn(
    routes({
      '/api/admin/approvals?tab=mine': () =>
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
  expect(await screen.findByTestId('tab-n-mine')).toHaveTextContent('2');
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
      '/api/admin/approvals?tab=all': () =>
        json(
          list([
            row({ id: 1, no: 'B1', summary: '出金 1,200 USD' }),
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
        history: [
          { at: '2026-12-09 10:00:00', actor: '发起人I', actorType: 'STAFF', action: '新建', after: '{}' },
          { at: '2026-12-09 10:01:00', actor: '客服K1', actorType: 'STAFF', action: '领取', after: '{}' },
          { at: '2026-12-09 10:31:00', actor: '系统', actorType: 'SYSTEM', action: '释放', after: '{"status":"PENDING","why":"TIMEOUT"}' },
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
  expect(screen.getByText('2026-12-09 10:31:00 · 系统 · 释放（超过 30 分钟没提交）')).toBeInTheDocument();
});

test('发起人撤回、放弃领取：按钮按后端的 canWithdraw / claimedByMe 显示，调对应接口；撤回被拒（别人已领取）显示原因', async () => {
  const f = loggedIn(
    routes({
      '/api/admin/approvals/1': () => json(detail({ canWithdraw: true, canAct: false, why: 'SELF_INITIATED' })),
      '/api/admin/approvals/1/withdraw': () => apiError(409, 'NOT_WITHDRAWABLE', 'x', { by: '客服K2' }),
    }),
    CS,
  );
  const user = setupUser();
  renderAt('/approvals/1');
  await user.click(await screen.findByRole('button', { name: '撤回' }, LONG));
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

test('新建测试审批单：只在后端说能建（非生产）时有按钮；"审什么"必填，提交后进详情', async () => {
  const f = loggedIn(
    routes({
      '/api/admin/approvals?tab=mine': () => json(list([])),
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
  await user.type(within(dialog).getByLabelText('审什么（必填，最多 200 个字）'), '演示单');
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(ok());
  expect(await screen.findByText('演示单', {}, LONG)).toBeInTheDocument();
  expect(bodyOf(f, '/api/admin/approvals/test')).toEqual([{ summary: '演示单', failOnApprove: true }]);
  r.unmount();
  loggedIn(routes({ '/api/admin/approvals?tab=mine': () => json(list([], { canCreateTest: false })) }), CS);
  renderAt('/approvals');
  expect(await screen.findByText('你现在没有要审的单子（切到"全部"能看到别人的单子）', {}, LONG)).toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '新建测试审批单' })).toBeNull();
});

test('R-12 首页待办只放审批：有 SP-01 的看到"待领取的审批单"张数，菜单"审批中心"带角标；没有 SP-01 的看不到这张卡、不调接口', async () => {
  const f = loggedIn(routes({ '/api/admin/approvals/badge': () => json({ n: 3 }) }), CS);
  const r = renderAt('/home');
  expect(await screen.findByTestId('home-approvals', {}, LONG)).toHaveTextContent('待领取的审批单3');
  const nav = screen.getByRole('navigation', { name: '主菜单' });
  expect(within(nav).getByRole('link', { name: /审批中心/ })).toHaveTextContent('审批中心3');
  r.unmount();
  vi.unstubAllGlobals();
  const g = loggedIn({}, { ...ME, perms: ['ZJ-01'] });
  renderAt('/home');
  expect(await screen.findByText('现在没事要做', {}, LONG)).toBeInTheDocument();
  expect(screen.queryByTestId('home-approvals')).toBeNull();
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
