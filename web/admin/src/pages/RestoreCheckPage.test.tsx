import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { ME, apiError, bodyOf, json, loggedIn } from '../testsupport/api';
import { LONG, setupUser } from '../testsupport/user';

// 第 7 批 B7-3 资金管理 › 恢复核对：确认清单计数、出金三种结论（已付要交易哈希）、门槛前"查不到"置灰、TopUP 审核中不给结论、其他类标已核对。
// 资金分支（门槛、审核中、状态已变化）以后端为准（RestoreCheckTest），这里核页面照着显示、按钮发对请求、错误码显示本页的说明。
vi.setConfig({ testTimeout: 20_000 });
const URL = '/api/admin/funds/restore-check';
const FIN = { ...ME, perms: ['ZJ-01', 'ZJ-06'] };
const ORPHANS = `${URL}/orphans`;
const NO_ORPHANS = { present: true, windowFrom: '2026-12-22T05:00:00', summary: { total: 0, done: 0, waitingAdjustment: 0, unsettled: 0 }, diffs: [], imports: [] };

const WD = {
  id: 9, txNo: 'WDR-261222-000009', customerNo: 'C8M3QZ7KD2X6', customerName: '张三', amount: '100.00', chain: 'TRC20', addressMasked: 'Tvd9ER…eSZv',
  status: 'PENDING_FIN_CONFIRM', prevStatus: 'PAYING', payoutNo: 'WD-1', payoutState: null, lastSentAt: '2026-12-22T07:00:00', gateAt: '2026-12-23T08:00:00',
  canResend: false, reviewing: false, suspendReasons: [], callbacks: [{ at: '2026-12-22T09:00:00', status: 'completed', txid: '0xabc', reason: null, held: true }], check: null,
  failedBlockedReason: null as string | null,
};
const REVIEW = { ...WD, id: 10, txNo: 'WDR-261222-000010', reviewing: true, callbacks: [{ at: '2026-12-22T09:30:00', status: 'reviewing', txid: null, reason: null, held: true }] };
const ADJ = { id: 20, txNo: 'ADJ-261222-000020', type: 'ADJUSTMENT', status: 'PENDING', frozenFailed: false, customerNo: 'C8M3QZ7KD2X7', customerName: '李四', amount: '30.00', createdAt: '2026-12-22T06:00:00', check: null };
const W2M = { ...ADJ, id: 21, txNo: 'W2M-261222-000021', type: 'WALLET_TO_MT5', status: 'FAILED', frozenFailed: true };
const page = (over: object = {}) => ({
  present: true, pending: true, restoredAt: '2026-12-22T08:00:00', restorePoint: '2026-12-22T06:00:00', serverNow: '2026-12-22T10:00:00',
  withdrawals: [WD, REVIEW], marked: [ADJ, W2M], waiting: [],
  counts: { withdrawals: { total: 2, checked: 0 }, marked: { total: 2, checked: 0 }, waiting: { total: 0, checked: 0 } }, ...over,
});

function renderAt(path: string) {
  return render(<MemoryRouter initialEntries={[path]}><Providers><App /></Providers></MemoryRouter>);
}

beforeEach(async () => { await i18n.changeLanguage('zh-CN'); });
afterEach(() => vi.unstubAllGlobals());

test('B7-3 主流程：确认清单 + 待财务确认的出金（恢复前、最后发出 / 门槛、恢复后回调）；门槛前"查不到"置灰、审核中三个都灰；已付填记录号和哈希提交 → 显示已付', async () => {
  const done = page({
    withdrawals: [{ ...WD, status: 'DONE', check: { verdict: 'PAID', topupRef: 'TopUP W-001', txHash: '0xb73', note: null, prevStatus: 'PAYING', checkedAt: '2026-12-22T10:00:00', staffName: '刘洁', at: '2026-12-22T10:00:00' } }, REVIEW],
    counts: { withdrawals: { total: 2, checked: 1 }, marked: { total: 2, checked: 0 }, waiting: { total: 0, checked: 0 } },
  });
  const f = loggedIn({ [ORPHANS]: () => json(NO_ORPHANS), [URL]: () => json(page()), [`${URL}/withdrawals/9/verdict`]: () => json(done) }, FIN);
  renderAt('/funds/restore-check');
  expect(await screen.findByRole('heading', { level: 1, name: '恢复核对' }, LONG)).toBeInTheDocument();
  expect(await screen.findByTestId('restore-check-list', {}, LONG)).toHaveTextContent('确认清单');
  expect(screen.getByText('还有 4 张没核')).toBeInTheDocument();
  const row = screen.getByText('WDR-261222-000009').closest('tr') as HTMLElement;
  expect(within(row).getByText('付款中')).toBeInTheDocument();
  expect(within(row).getByText(/门槛：2026-12-23 08:00:00/)).toBeInTheDocument();
  expect(within(row).getByText(/completed 0xabc/)).toBeInTheDocument();
  expect(within(row).getByText('TRC20 Tvd9ER…eSZv')).toBeInTheDocument();
  expect(within(row).getByRole('button', { name: '查不到 → 标再发' })).toBeDisabled();
  const rv = screen.getByText('WDR-261222-000010').closest('tr') as HTMLElement;
  expect(within(rv).getByText('TopUP 审核中，等出结果再核')).toBeInTheDocument();
  for (const n of ['已付 → 已完成', '终态失败 → 退回', '查不到 → 标再发']) expect(within(rv).getByRole('button', { name: n })).toBeDisabled();
  expect(screen.getByText('已失败·钱还冻着')).toBeInTheDocument();

  const user = setupUser();
  await user.click(within(row).getByRole('button', { name: '已付 → 已完成' }));
  const dlg = await screen.findByRole('dialog');
  expect(within(dlg).getByText('★ 核对结论记高危审计，经办人是你')).toBeInTheDocument();
  await user.click(within(dlg).getByRole('button', { name: '提交' }));
  expect(await within(dlg).findByText('请填写 TopUP 记录号或截图文件名')).toBeInTheDocument();
  expect(await within(dlg).findByText('请填写交易哈希')).toBeInTheDocument();
  expect(bodyOf(f, `${URL}/withdrawals/9/verdict`)).toHaveLength(0);
  await user.type(within(dlg).getByLabelText('TopUP 记录号或截图文件名（必填）'), 'TopUP W-001');
  await user.type(within(dlg).getByLabelText('交易哈希（必填）'), '0xb73');
  await user.click(within(dlg).getByRole('button', { name: '提交' }));
  await waitFor(() => expect(bodyOf(f, `${URL}/withdrawals/9/verdict`)).toEqual([
    { verdict: 'PAID', topupRef: 'TopUP W-001', checkedAt: '2026-12-22 10:00', txHash: '0xb73', note: null },
  ]));
  expect(await screen.findByText('已付 · 已完成', {}, LONG)).toBeInTheDocument();
  expect(screen.getByText('还有 3 张没核')).toBeInTheDocument();
});

test('B7-3 被拒：状态已变化显示本页说明（不是员工那条）', async () => {
  loggedIn({ [ORPHANS]: () => json(NO_ORPHANS),
    [URL]: () => json(page({ withdrawals: [{ ...WD, canResend: true }] })),
    [`${URL}/withdrawals/9/verdict`]: () => apiError(409, 'STATE_CHANGED', '出金单状态已变化（不是待财务确认），请刷新'),
  }, FIN);
  renderAt('/funds/restore-check');
  const user = setupUser();
  const row = (await screen.findByText('WDR-261222-000009', {}, LONG)).closest('tr') as HTMLElement;
  await user.click(within(row).getByRole('button', { name: '查不到 → 标再发' }));
  const dlg = await screen.findByRole('dialog');
  await user.type(within(dlg).getByLabelText('TopUP 记录号或截图文件名（必填）'), 'TopUP 查无此单');
  await user.click(within(dlg).getByRole('button', { name: '提交' }));
  expect(await within(dlg).findByText('这张单刚被别人处理过（不是待财务确认了），请刷新')).toBeInTheDocument();
});

test('B7-3 其他类标已核对：不写说明不发请求；写了提交后显示已核对', async () => {
  const f = loggedIn({ [ORPHANS]: () => json(NO_ORPHANS),
    [URL]: () => json(page({ withdrawals: [] })),
    [`${URL}/items/20/checked`]: () => json(page({ withdrawals: [], marked: [{ ...ADJ, check: { verdict: 'CHECKED', topupRef: null, txHash: null, note: '一致', prevStatus: 'PENDING', checkedAt: null, staffName: '刘洁', at: '2026-12-22T10:00:00' } }, W2M] })),
  }, FIN);
  renderAt('/funds/restore-check');
  const user = setupUser();
  const adj = (await screen.findByText('ADJ-261222-000020', {}, LONG)).closest('tr') as HTMLElement;
  await user.click(within(adj).getByRole('button', { name: '标已核对' }));
  const d2 = await screen.findByRole('dialog', { name: '标已核对：ADJ-261222-000020' });
  await user.click(within(d2).getByRole('button', { name: '提交' }));
  expect(await within(d2).findByText('请写核对说明')).toBeInTheDocument();
  expect(bodyOf(f, `${URL}/items/20/checked`)).toHaveLength(0);
  await user.type(within(d2).getByLabelText('备注'), '一致');
  await user.click(within(d2).getByRole('button', { name: '提交' }));
  await waitFor(() => expect(bodyOf(f, `${URL}/items/20/checked`)).toEqual([{ note: '一致' }]));
  const done = (await screen.findByText('ADJ-261222-000020', {}, LONG)).closest('tr') as HTMLElement;
  expect(await within(done).findByText('已核对', {}, LONG)).toBeInTheDocument();
  expect(within(done).queryByRole('button', { name: '标已核对' })).toBeNull();
});

test('B7-3 没有恢复记录：写"不用核对"；没有 ZJ-06：写没有权限、不发请求', async () => {
  loggedIn({ [ORPHANS]: () => json(NO_ORPHANS), [URL]: () => json({ present: false }) }, FIN);
  const { unmount } = renderAt('/funds/restore-check');
  expect(await screen.findByText('没有恢复数据记录，不用核对', {}, LONG)).toBeInTheDocument();
  unmount();
  const f = loggedIn({ [ORPHANS]: () => json(NO_ORPHANS), [URL]: () => json(page()) }, { ...ME, perms: ['ZJ-01'] });
  renderAt('/funds/restore-check');
  expect(await screen.findByText('没有恢复核对的权限（ZJ-06）', {}, LONG)).toBeInTheDocument();
  expect(f.mock.calls.filter(([u]) => u === URL)).toHaveLength(0);
});

test('#157 🔴2：终态失败被拦（查回对不上 / TopUP 已付差异没处理）→ 行里写原因、"终态失败 → 退回"置灰，已付照常可点', async () => {
  loggedIn({ [ORPHANS]: () => json(NO_ORPHANS), [URL]: () => json(page({ withdrawals: [{ ...WD, failedBlockedReason: '查回金额/地址/链对不上，不能退回' }] })) }, FIN);
  renderAt('/funds/restore-check');
  const reason = await screen.findByTestId('failed-blocked-9', {}, LONG);
  expect(reason).toHaveTextContent('不能标终态失败（退回钱包）：查回金额/地址/链对不上，不能退回');
  const row = reason.closest('tr') as HTMLElement;
  expect(within(row).getByRole('button', { name: '终态失败 → 退回' })).toBeDisabled();
  expect(within(row).getByRole('button', { name: '已付 → 已完成' })).toBeEnabled();
});

test('#327 审查 🟡4：终态失败被拦带原因码（TopUP 已付、差异没处理）→ 按码翻译带差异号；英文界面不夹中文', async () => {
  const blocked = { ...WD, failedBlockedReason: 'TopUP 已付款（对账差异 77）', failedBlockedCode: 'PAID_DIFF', failedBlockedDiff: 77 };
  loggedIn({ [ORPHANS]: () => json(NO_ORPHANS), [URL]: () => json(page({ withdrawals: [blocked] })) }, FIN);
  const { unmount } = renderAt('/funds/restore-check');
  expect(await screen.findByTestId('failed-blocked-9', {}, LONG)).toHaveTextContent('不能标终态失败（退回钱包）：TopUP 已付款（对账差异 77）');
  unmount();
  await i18n.changeLanguage('en');
  loggedIn({ [ORPHANS]: () => json(NO_ORPHANS), [URL]: () => json(page({ withdrawals: [blocked] })) }, FIN);
  renderAt('/funds/restore-check');
  const en = await screen.findByTestId('failed-blocked-9', {}, LONG);
  expect(en).toHaveTextContent('Cannot mark as finally failed (refund to wallet): TopUP has paid it (reconciliation difference 77)');
  expect(en.textContent).not.toMatch(/[\u4e00-\u9fff]/);
});

test('B7-5 恢复后孤儿差异：汇总 + 没了结的写"挡确认"；选 TopUP 付款清单 → 发文件名和原文 → 显示导入结果、列表刷新；比对到账没拉完 → 提示哪几天', async () => {
  const D = { id: 31, type: 'RESTORE_ORPHAN_PAYOUT', refNo: 'WD-901', status: 'OPEN', customerNo: 'C8M3QZ7KD2X6', amount: '300.00', detail: 'x', foundAt: '2026-12-22T10:00:00',
    seenCount: 1, adjustmentNo: null, adjustmentStatus: null, blocking: true };
  const after = { ...NO_ORPHANS, summary: { total: 1, done: 0, waitingAdjustment: 0, unsettled: 1 }, diffs: [D],
    imports: [{ id: 1, fileName: 'payouts.csv', rows: 3, inWindow: 2, orphansNew: 1, orphansSeen: 0, staffName: '刘洁', at: '2026-12-22T10:00:00' }] };
  const f = loggedIn({ [URL]: () => json(page()), [ORPHANS]: () => json(NO_ORPHANS),
    [`${ORPHANS}/import`]: () => json({ rows: 3, inWindow: 2, orphansNew: 1, orphansSeen: 0, page: after }),
    [`${ORPHANS}/scan-arrivals`]: () => json({ orphansNew: 0, orphansSeen: 0, incompleteDays: ['2026-12-22'], complete: false, page: after }) }, FIN);
  renderAt('/funds/restore-check');
  expect(await screen.findByTestId('orphan-summary', {}, LONG)).toHaveTextContent('共 0 条');
  expect(screen.getByText(/孤儿差异都已了结/)).toBeInTheDocument();
  const csv = 'withdrawal_no,merchant_ref,customer_id,chain,to_address,amount,status,created_at\nWD-901,,8,tron,T1,300.00,completed,2026-12-22T06:20:00Z\n';
  fireEvent.change(screen.getByTestId('orphan-file'), { target: { files: [new File([csv], 'payouts.csv', { type: 'text/csv' })] } });
  expect(await screen.findByTestId('orphan-note', {}, LONG)).toHaveTextContent('新差异 1 条');
  expect(bodyOf(f, `${ORPHANS}/import`)).toEqual([{ fileName: 'payouts.csv', content: csv }]);
  expect(screen.getByTestId('orphan-blocking-31')).toHaveTextContent('挡确认');
  expect(screen.getByText(/还有 1 条没了结/)).toBeInTheDocument();
  expect(screen.getByText('恢复后孤儿付款（TopUP 付了、库里没有出金单）')).toBeInTheDocument();
  await setupUser().click(screen.getByTestId('orphan-scan'));
  expect(await screen.findByText(/没拉完，请稍后再点：2026-12-22/, {}, LONG)).toBeInTheDocument();
});

test('第 7 批 B7-5 ⑧（crm-batch-b#5）孤儿付款清单格式不对（IMPORT_FORMAT）：按 reason 和行号写中文；英文界面写英文，不显示后端中文原文', async () => {
  let reply = () => apiError(400, 'IMPORT_FORMAT', '第 3 行提现号 WD-1 重复', { line: 3, reason: 'DUP', no: 'WD-1' });
  loggedIn({ [URL]: () => json(page()), [ORPHANS]: () => json(NO_ORPHANS), [`${ORPHANS}/import`]: () => reply() }, FIN);
  renderAt('/funds/restore-check');
  await screen.findByTestId('orphan-summary', {}, LONG);
  const pick = (name: string) => fireEvent.change(screen.getByTestId('orphan-file'), { target: { files: [new File(['x'], name, { type: 'text/csv' })] } });
  pick('a.csv');
  expect(await screen.findByText('第 3 行提现号 WD-1 重复', {}, LONG)).toBeInTheDocument();
  reply = () => apiError(400, 'IMPORT_FORMAT', '表头缺少列 amount（要有 withdrawal_no,amount）', { line: 1, reason: 'HEADER', column: 'amount', columns: 'withdrawal_no,amount' });
  await i18n.changeLanguage('en');
  pick('b.csv');
  expect(await screen.findByText('The header is missing the column amount (it needs withdrawal_no,amount)', {}, LONG)).toBeInTheDocument();
  reply = () => apiError(400, 'IMPORT_FORMAT', '第 2 行时间格式不对（要带时区，例如 2026-12-22T11:40:00Z）', { line: 2, reason: 'TIME' });
  pick('c.csv');
  expect(await screen.findByText('Line 2: the time format is wrong (it needs a time zone, e.g. 2026-12-22T11:40:00Z)', {}, LONG)).toBeInTheDocument();
  expect(screen.queryByText(/第 2 行/)).toBeNull();
});

test('#327 审查 crm-review#57 🟡5：恢复后孤儿差异卡片读取出错按"资金"口径翻译（funds.err.STATE_CHANGED，不是通用的）', async () => {
  loggedIn({ [ORPHANS]: () => apiError(409, 'STATE_CHANGED', 'x'), [URL]: () => json(page()) }, FIN);
  renderAt('/funds/restore-check');
  expect(await screen.findByText('这张资金单的状态刚变了（可能被别人处理过），请刷新后再看', {}, LONG)).toBeInTheDocument();
});

test('B7-5 ② 比对 MT5 成交：发 scan-deals → 显示新差异条数；没拉完的天列出来，提示今天的成交要等明天夜间链跑完后再比', async () => {
  const f = loggedIn({ [URL]: () => json(page()), [ORPHANS]: () => json(NO_ORPHANS),
    [`${ORPHANS}/scan-deals`]: () => json({ orphansNew: 2, orphansSeen: 1, nonCrmClosed: 0, incompleteDays: ['2026-12-22', '2026-12-23'], complete: false, page: NO_ORPHANS }) }, FIN);
  renderAt('/funds/restore-check');
  await screen.findByTestId('orphan-summary', {}, LONG);
  await setupUser().click(screen.getByTestId('orphan-scan-deals'));
  expect(await screen.findByTestId('orphan-note', {}, LONG)).toHaveTextContent('MT5 成交比对完成：新差异 2 条，已有 1 条');
  expect(screen.getByText(/整天补拉还没做完，没比：2026-12-22、2026-12-23。今天的成交要等明天夜间链跑完后再比/)).toBeInTheDocument();
  expect(bodyOf(f, `${ORPHANS}/scan-deals`)).toEqual([{}]);
  expect(bodyOf(f, `${ORPHANS}/scan-arrivals`)).toEqual([]);
});

