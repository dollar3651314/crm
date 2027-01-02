import { render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import userEvent from '@testing-library/user-event';
import { Providers } from '../Providers';
import i18n from '../i18n';
import { apiError, bodyOf, json, loggedIn } from '../testsupport/api';
import { LONG } from '../testsupport/user';
import { App } from '../App';
import { clearListState } from '../listState';

// 第 6 批 B6-3 资金管理 › 对账差异：统计卡、标红、每行按后端给的 actions 显示按钮、领取 / 认领 / 扣回调账发的请求。
// 并发领取、30 分钟放回、数据范围、越权审计、真金额在后端 ReconDiffPageTest。
vi.setConfig({ testTimeout: 20_000 });

const FIN = { staffId: 7, name: '财务F1', superAdmin: false, testAdmin: false, perms: ['ZJ-01', 'ZJ-09', 'ZJ-06'] };
const VIEWER = { ...FIN, perms: ['ZJ-01', 'ZJ-09'] };
/** B6-9：对账差异默认按发现时间近 30 天，前端显式发 span=30d */
const URL = '/api/admin/recon/diffs?size=20&span=30d';
const STATS = { diffs: 3, open: 1, overdue: 1, waitOver3d: 0, waiting: 0, done: 1 };
const BASE = {
  serverDay: '2026-12-08', party: 'MT5', customerName: '张三', detail: null, claimedAt: null, adjustmentFundTxId: null,
  handleMethod: null, handleReason: null, handledAt: null, waitOver3d: false,
};
const ACK = {
  ...BASE, id: 11, type: 'MT5_NON_CRM_BALANCE', refNo: '900011', customerNo: 'C8M3QZ7KD2X6', crmAmount: null, partyAmount: '50.00',
  status: 'OPEN', foundAt: '2026-12-09T07:00:00', claimedBy: null, claimedByMe: false, overdue: false, actions: ['claim'],
};
const OLD = {
  ...BASE, id: 12, type: 'UNKNOWN_LOGIN', refNo: '777001', customerNo: null, customerName: null, crmAmount: null, partyAmount: null,
  status: 'OPEN', foundAt: '2026-12-08T07:00:00', claimedBy: null, claimedByMe: false, overdue: true, actions: ['claim'],
};
const CLAW = {
  ...BASE, id: 13, type: 'DEAL_MISSING', refNo: '880013:42', customerNo: 'C8M3QZ7KD2X7', customerName: 'IB 丙', crmAmount: 6, partyAmount: null,
  status: 'PROCESSING', foundAt: '2026-12-09T06:00:00', claimedBy: '财务F1', claimedByMe: true, overdue: false, actions: ['release', 'clawback'],
  clawback: { max: 6, suggested: 6, exact: true },
};
const VOL = {
  ...CLAW, id: 14, type: 'VOLUME_MISMATCH', refNo: '880014:42', crmAmount: '3.00', crmVolumeRaw: 30000, partyVolumeRaw: 10000,
  clawback: { max: '3.00', suggested: '2.00', exact: false },
};
const page = (items: object[], stats: object = STATS) => json({ items, total: items.length, size: 20, next: null, stats });

// B6-9b：时间段记在 sessionStorage（LB-6），每条用例从默认近 30 天开始
beforeEach(async () => { await i18n.changeLanguage('zh-CN'); clearListState(); });
afterEach(() => vi.unstubAllGlobals());

const renderAt = (path: string) => render(<MemoryRouter initialEntries={[path]}><Providers><App /></Providers></MemoryRouter>);

test('AC-13-01（页面）：财务领取 MT5 后台改余额的差异 → 认领（原因 + 二次确认）→ 发领取、认领请求，列表刷新成已处理', async () => {
  const user = userEvent.setup();
  let rows: object[] = [ACK];
  const api = loggedIn({
    [URL]: () => page(rows),
    '/api/admin/recon/diffs/11/claim': () => { rows = [{ ...ACK, status: 'PROCESSING', claimedBy: '财务F1', claimedByMe: true, actions: ['release', 'acknowledge'] }]; return json({ id: 11, status: 'PROCESSING' }); },
    '/api/admin/recon/diffs/11/acknowledge': () => { rows = [{ ...ACK, status: 'DONE', claimedBy: '财务F1', claimedByMe: true, actions: [] }]; return json({ id: 11, status: 'DONE' }); },
  }, FIN);
  renderAt('/funds/recon');
  expect(await screen.findByRole('heading', { level: 1, name: '对账差异' }, LONG)).toBeInTheDocument();
  expect(await screen.findByText('900011', {}, LONG)).toBeInTheDocument();
  expect(screen.getByText('MT5 · MT5 后台改余额（备注不是 CRM#）')).toBeInTheDocument();
  expect(screen.getByText('50.00')).toBeInTheDocument();
  await user.click(screen.getByRole('button', { name: '领取' }));
  await waitFor(() => expect(api.mock.calls.filter(([u]) => u === '/api/admin/recon/diffs/11/claim')).toHaveLength(1), LONG);
  await user.click(await screen.findByRole('button', { name: '认领 MT5 后台改余额' }, LONG));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  expect(within(dialog).getByText(/确认这笔 50.00（成交 900011）是 MT5 后台改的余额/)).toBeInTheDocument();
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '运营在 MT5 后台补的赠金');
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '确认' }));
  await waitFor(() => expect(bodyOf(api, '/api/admin/recon/diffs/11/acknowledge')).toEqual([{ reason: '运营在 MT5 后台补的赠金' }]), LONG);
  expect(await screen.findByText('已处理', { selector: '.ant-tag' }, LONG)).toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '领取' })).toBeNull();
});

test('AC-13-52（页面）：超过 24 小时的整行标红、带"超 24 小时"标签；统计卡"超 24 小时"= 1，没超的不红', async () => {
  loggedIn({ [URL]: () => page([ACK, OLD]) }, FIN);
  renderAt('/funds/recon');
  const old = (await screen.findByText('777001', {}, LONG)).closest('tr')!;
  expect(old).toHaveClass('row-danger');
  expect(within(old).getByText('超 24 小时')).toBeInTheDocument();
  const young = screen.getByText('900011').closest('tr')!;
  expect(young).not.toHaveClass('row-danger');
  const stats = screen.getByTestId('recon-stats');
  const card = within(stats).getByText('超 24 小时').closest('.kpi')!;
  expect(card).toHaveTextContent('1');
  expect(within(stats).getByText('待处理').closest('.kpi')).toHaveTextContent('1');
  expect(within(stats).getByText('差异').closest('.kpi')).toHaveTextContent('3');
});

test('AC-38-17（页面）：领了的"成交被删"差异 → 发起扣回调账：佣金钱包、扣减、来源扣回、带差异编号，金额是差异上的 6.00（不能改）', async () => {
  const user = userEvent.setup();
  const api = loggedIn({
    [URL]: () => page([CLAW]),
    '/api/admin/funds/adjustments': () => json({ id: 1, txNo: 'ADJ-1' }),
  }, FIN);
  renderAt('/funds/recon');
  expect(await screen.findByText('880013:42', {}, LONG)).toBeInTheDocument();
  expect(screen.getByText('我')).toBeInTheDocument();
  await user.click(screen.getByRole('button', { name: '发起扣回调账' }));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  expect(within(dialog).getByText(/从客户 C8M3QZ7KD2X7 的佣金钱包扣回 6.00/)).toBeInTheDocument();
  expect(within(dialog).getByLabelText('金额')).toBeDisabled();
  await user.type(within(dialog).getByPlaceholderText('调账原因'), '成交被删，扣回佣金');
  await user.click(within(dialog).getByRole('button', { name: '确认' }));
  await waitFor(() => expect(bodyOf(api, '/api/admin/funds/adjustments')).toHaveLength(1), LONG);
  expect(bodyOf(api, '/api/admin/funds/adjustments')[0]).toEqual({
    customerNo: 'C8M3QZ7KD2X7', walletKind: 'COMMISSION', direction: 'SUBTRACT', amount: 6, source: 'CLAWBACK', reconDiffId: 13, reason: '成交被删，扣回佣金',
  });
});

test('成交量变了：预填按比例的 2.00（可改、不能超过这个 IB 拿的 3.00），提示 crmAmount 是整笔佣金不是差额', async () => {
  const user = userEvent.setup();
  const api = loggedIn({
    [URL]: () => page([VOL]),
    '/api/admin/funds/adjustments': () => json({ id: 2, txNo: 'ADJ-2' }),
  }, FIN);
  renderAt('/funds/recon');
  expect(await screen.findByText('880014:42', {}, LONG)).toBeInTheDocument();
  await user.click(screen.getByRole('button', { name: '发起扣回调账' }));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  expect(within(dialog).getByText(/成交量从 30000 变成 10000（原值）：这个 IB 按原成交量拿了 3.00（整笔佣金，不是差额）/)).toBeInTheDocument();
  const amount = within(dialog).getByLabelText('金额');
  expect(amount).not.toBeDisabled();
  expect(amount).toHaveValue('2.00');
  await user.clear(amount);
  await user.type(amount, '3.5');
  await user.type(within(dialog).getByPlaceholderText('调账原因'), '成交量变小');
  await user.click(within(dialog).getByRole('button', { name: '确认' }));
  // 超过上限的输入框收到 3.00（后端另有 DIFF_AMOUNT 把关）
  await waitFor(() => expect(bodyOf(api, '/api/admin/funds/adjustments')).toHaveLength(1), LONG);
  expect(bodyOf(api, '/api/admin/funds/adjustments')[0]).toMatchObject({ amount: 3, walletKind: 'COMMISSION', reconDiffId: 14, source: 'CLAWBACK' });
});

test('只有 ZJ-09 没有 ZJ-06：看得到列表，没有领取、放回、处理按钮；资金管理页有入口', async () => {
  loggedIn({
    [URL]: () => page([ACK, CLAW]),
    '/api/admin/funds/transfers?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
    '/api/admin/funds/withdrawals?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
  }, VIEWER);
  renderAt('/funds');
  const user = userEvent.setup();
  // crm-funds-list#1：资金管理页的入口改成 tab（原型 7 个 tab 之一，点了去本页）
  await user.click(await screen.findByRole('tab', { name: '对账差异 →' }, LONG));
  expect(await screen.findByText('900011', {}, LONG)).toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '领取' })).toBeNull();
  expect(screen.queryByRole('button', { name: '发起扣回调账' })).toBeNull();
  expect(screen.queryByRole('button', { name: '放回' })).toBeNull();
});

test('筛选：状态、对方、类型、日期、搜索都发给后端；英文界面', async () => {
  await i18n.changeLanguage('en');
  const user = userEvent.setup();
  const api = loggedIn({
    [URL]: () => page([ACK]),
    '/api/admin/recon/diffs?size=20&span=30d&q=900011': () => page([ACK]),
  }, FIN);
  renderAt('/funds/recon');
  expect(await screen.findByRole('heading', { level: 1, name: 'Reconciliation diffs' }, LONG)).toBeInTheDocument();
  expect(await screen.findByText('MT5 · MT5 back-office balance (comment not CRM#)', {}, LONG)).toBeInTheDocument();
  await user.type(screen.getByPlaceholderText('Ref / deal / customer no.'), '900011{enter}');
  await waitFor(() => expect(api.mock.calls.some(([u]) => u === '/api/admin/recon/diffs?size=20&span=30d&q=900011')).toBe(true), LONG);
});

// 第 6 批 B6-4：TopUP 缺单补单入账、TopUP 冲正从主钱包扣回
const MISSING = {
  ...BASE, id: 21, party: 'TOPUP', type: 'TOPUP_MISSING', refNo: '1766000000001', customerNo: 'C8M3QZ7KD2X8', customerName: 'Budi', crmAmount: null,
  partyAmount: '100.00', status: 'PROCESSING', foundAt: '2026-12-10T03:00:00', claimedBy: '财务F1', claimedByMe: true, overdue: false, actions: ['release', 'makeup'],
};
const REVERSED = {
  ...BASE, id: 22, party: 'TOPUP', type: 'TOPUP_REVERSED', refNo: 'DEP-261209-000001', customerNo: 'C8M3QZ7KD2X8', customerName: 'Budi', crmAmount: '100.00',
  partyAmount: null, status: 'PROCESSING', foundAt: '2026-12-11T03:00:00', claimedBy: '财务F1', claimedByMe: true, overdue: false, actions: ['release', 'clawback'],
};

test('AC-04-01（页面，W④-1）：领了的"TopUP 有、CRM 没有"差异 → 补单入账（按实付金额）二次确认写明金额、24 小时不能出金 → 发补单请求、列表刷新', async () => {
  const user = userEvent.setup();
  let done = false;
  const api = loggedIn({
    [URL]: () => page([done ? { ...MISSING, status: 'DONE', claimedByMe: false, actions: [] } : MISSING]),
    '/api/admin/recon/diffs/21/makeup': () => { done = true; return json({ id: 21, status: 'DONE', fundTxId: 9, fundTxNo: 'DEP-1', paidAmount: '100.00' }); },
  }, FIN);
  renderAt('/funds/recon');
  expect(await screen.findByText('1766000000001', {}, LONG)).toBeInTheDocument();
  await user.click(screen.getByRole('button', { name: '补单入账（按实付金额）' }));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  expect(within(dialog).getByText(/按 TopUP 实付 100.00 USDT 给客户 C8M3QZ7KD2X8 补一张入金单/)).toBeInTheDocument();
  expect(within(dialog).getByText(/24 小时内不能出金/)).toBeInTheDocument();
  await user.click(within(dialog).getByRole('button', { name: '确认' }));
  await waitFor(() => expect(bodyOf(api, '/api/admin/recon/diffs/21/makeup')).toHaveLength(1), LONG);
  expect(bodyOf(api, '/api/admin/recon/diffs/21/makeup')[0]).toEqual({});
  expect(await screen.findByText('已处理', { selector: '.ant-tag' }, LONG)).toBeInTheDocument();
});

test('AC-04-55（页面）：领了的"TopUP 冲正"差异 → 发起扣回调账从主钱包扣（不是佣金钱包），金额是差异上的 100.00', async () => {
  const user = userEvent.setup();
  const api = loggedIn({
    [URL]: () => page([REVERSED]),
    '/api/admin/funds/adjustments': () => json({ id: 1, txNo: 'ADJ-1' }),
  }, FIN);
  renderAt('/funds/recon');
  expect(await screen.findByText('DEP-261209-000001', {}, LONG)).toBeInTheDocument();
  await user.click(screen.getByRole('button', { name: '发起扣回调账' }));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  expect(within(dialog).getByText(/从客户 C8M3QZ7KD2X8 的主钱包扣回 100.00/)).toBeInTheDocument();
  await user.type(within(dialog).getByPlaceholderText('调账原因'), 'TopUP 冲正扣回');
  await user.click(within(dialog).getByRole('button', { name: '确认' }));
  await waitFor(() => expect(bodyOf(api, '/api/admin/funds/adjustments')).toHaveLength(1), LONG);
  expect(bodyOf(api, '/api/admin/funds/adjustments')[0]).toEqual({
    customerNo: 'C8M3QZ7KD2X8', walletKind: 'MAIN', direction: 'SUBTRACT', amount: 100, source: 'CLAWBACK', reconDiffId: 22, reason: 'TopUP 冲正扣回',
  });
});

// 第 6 批 B6-5：出金已退回钱包后 TopUP 又付了 → 改判已完成 → 从主钱包扣回
const PAID = {
  ...BASE, id: 31, party: 'TOPUP', type: 'PAYOUT_PAID_AFTER_REFUND', refNo: 'WD-261209-000001', customerNo: 'C8M3QZ7KD2X8', customerName: 'Budi', crmAmount: '6000.00',
  partyAmount: '6000.00', status: 'PROCESSING', foundAt: '2026-12-10T06:00:00', claimedBy: '财务F1', claimedByMe: true, overdue: false, actions: ['release', 'rejudge'],
};

test('AC-05-60（页面）：领了的"出金已退回钱包后 TopUP 又付了"→ 改判已完成（原因 + 二次确认，写明不动钱包、之后扣回）→ 刷新后只剩"发起扣回调账"，从主钱包扣 6000.00', async () => {
  const user = userEvent.setup();
  let rows: object[] = [PAID];
  const api = loggedIn({
    [URL]: () => page(rows),
    '/api/admin/recon/diffs/31/rejudge': () => { rows = [{ ...PAID, handleMethod: 'REJUDGE', actions: ['release', 'clawback'] }]; return json({ id: 31, status: 'PROCESSING' }); },
    '/api/admin/funds/adjustments': () => json({ id: 2, txNo: 'ADJ-2' }),
  }, FIN);
  renderAt('/funds/recon');
  expect(await screen.findByText('WD-261209-000001', {}, LONG)).toBeInTheDocument();
  expect(screen.getByText('TopUP · 出金已退回钱包后 TopUP 又付了')).toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '发起扣回调账' })).toBeNull();
  await user.click(screen.getByRole('button', { name: '改判已完成' }));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  expect(within(dialog).getByText(/把出金单 WD-261209-000001（6000.00 USDT，客户 C8M3QZ7KD2X8）从"已退回钱包"改判为"已完成"/)).toBeInTheDocument();
  expect(within(dialog).getByText(/不动钱包/)).toBeInTheDocument();
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), 'TopUP 后台付款记录 #88');
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '确认' }));
  await waitFor(() => expect(bodyOf(api, '/api/admin/recon/diffs/31/rejudge')).toEqual([{ reason: 'TopUP 后台付款记录 #88' }]), LONG);
  await user.click(await screen.findByRole('button', { name: '发起扣回调账' }, LONG));
  const claw = await screen.findByRole('dialog', {}, LONG);
  expect(within(claw).getByText(/从客户 C8M3QZ7KD2X8 的主钱包扣回 6000.00/)).toBeInTheDocument();
  await user.type(within(claw).getByPlaceholderText('调账原因'), '退回后又付，扣回');
  await user.click(within(claw).getByRole('button', { name: '确认' }));
  await waitFor(() => expect(bodyOf(api, '/api/admin/funds/adjustments')).toHaveLength(1), LONG);
  expect(bodyOf(api, '/api/admin/funds/adjustments')[0]).toEqual({
    customerNo: 'C8M3QZ7KD2X8', walletKind: 'MAIN', direction: 'SUBTRACT', amount: 6000, source: 'CLAWBACK', reconDiffId: 31, reason: '退回后又付，扣回',
  });
});

// #115 审查 🔴1（W⑬-1 第 3 步）：对账批次卡 → 点"看这一批的差异"按对账日 + 对账方筛；失败的批次写失败原因；窄屏差异一条一张卡片
const BATCHES = '/api/admin/recon/batches?size=10';
const B_DONE = {
  serverDay: '2026-12-08', party: 'MT5', status: 'DONE', matchCount: 3, diffCount: 2, coverageDone: 5, coverageTotal: null, attempt: 1,
  startedAt: '2026-12-08T22:21:05', endedAt: '2026-12-08T22:21:09', error: null, unhandled: 2,
};
const B_FAIL = { ...B_DONE, serverDay: '2026-12-09', status: 'FAILED', matchCount: 0, diffCount: 0, endedAt: '2026-12-09T22:21:09', error: '整天补拉还没完成', unhandled: 0, attempt: 2 };
const batchPage = (items: object[]) => json({ items, total: items.length, size: 10, next: null, stats: {} });

test('W⑬-1 第 3 步：对账批次卡写"一致 3 条、差异 2 条"、未处理条数、对完时刻；失败的写原因；点"看这一批的差异"→ 差异按 day + party 筛，"看全部差异"回全部', async () => {
  const user = userEvent.setup();
  const DRILL = '/api/admin/recon/diffs?size=20&day=2026-12-08&party=MT5';
  const api = loggedIn({
    [URL]: () => page([ACK, OLD]),
    [BATCHES]: () => batchPage([B_FAIL, B_DONE]),
    [DRILL]: () => page([ACK]),
  }, FIN);
  renderAt('/funds/recon');
  const cards = await screen.findAllByTestId('recon-batch', {}, LONG);
  expect(cards).toHaveLength(2);
  expect(within(cards[0]).getByText('MT5 · 2026-12-09')).toBeInTheDocument();
  expect(within(cards[0]).getByText('对账失败')).toBeInTheDocument();
  expect(within(cards[0]).getByText('失败原因：整天补拉还没完成')).toBeInTheDocument();
  expect(within(cards[0]).getByText(/第 2 次/)).toBeInTheDocument();
  expect(within(cards[1]).getByText('已对完')).toBeInTheDocument();
  expect(within(cards[1]).getByText('一致 3 条、差异 2 条')).toBeInTheDocument();
  expect(within(cards[1]).getByText('还没处理完 2 条')).toBeInTheDocument();
  expect(within(cards[1]).queryByText(/失败原因/)).toBeNull();
  expect(await screen.findByText('777001', {}, LONG)).toBeInTheDocument();
  await user.click(within(cards[1]).getByRole('button', { name: '看这一批的差异' }));
  await waitFor(() => expect(api.mock.calls.some(([u]) => u === DRILL)).toBe(true), LONG);
  await waitFor(() => expect(screen.queryByText('777001')).toBeNull(), LONG);
  expect(screen.getByText('900011')).toBeInTheDocument();
  expect(screen.getByTestId('recon-batch-filter')).toHaveTextContent('对账日 2026-12-08 · MT5');
  expect(cards[1]).toHaveAttribute('aria-current', 'true');
  const before = api.mock.calls.filter(([u]) => u === URL).length;
  await user.click(within(screen.getByTestId('recon-batch-filter')).getByRole('button', { name: '看全部差异' }));
  await waitFor(() => expect(api.mock.calls.filter(([u]) => u === URL).length).toBeGreaterThan(before), LONG);
  expect(await screen.findByText('777001', {}, LONG)).toBeInTheDocument();
  expect(screen.queryByTestId('recon-batch-filter')).toBeNull();
});

test('只看自己客户的人：批次卡不写一致 / 差异条数（后端给空），只写未处理；英文界面', async () => {
  await i18n.changeLanguage('en');
  loggedIn({ [URL]: () => page([ACK]), [BATCHES]: () => batchPage([{ ...B_DONE, matchCount: null, diffCount: null, unhandled: 1 }]) }, VIEWER);
  renderAt('/funds/recon');
  const card = await screen.findByTestId('recon-batch', {}, LONG);
  expect(within(card).getByText('Done')).toBeInTheDocument();
  expect(within(card).getByText('1 not handled yet')).toBeInTheDocument();
  expect(within(card).queryByText(/matched/)).toBeNull();
});

test('批次接口出错：批次区显示错误，差异列表照常', async () => {
  loggedIn({ [URL]: () => page([ACK]), [BATCHES]: () => json({ code: 'INTERNAL', message: 'x', traceId: 't' }, 500) }, FIN);
  renderAt('/funds/recon');
  expect(await screen.findByText('900011', {}, LONG)).toBeInTheDocument();
  expect(screen.queryAllByTestId('recon-batch')).toHaveLength(0);
  expect(screen.getByRole('region', { name: '对账批次' }).querySelector('.ant-alert-error')).not.toBeNull();
});

test('窄屏（≤ 860px）：差异一条一张卡片（不是横滑表格），超 24 小时的卡片标红，按钮照后端 actions', async () => {
  const orig = window.matchMedia;
  window.matchMedia = ((q: string) => ({
    matches: q.includes('860px'), media: q, onchange: null, addListener: () => {}, removeListener: () => {},
    addEventListener: () => {}, removeEventListener: () => {}, dispatchEvent: () => false,
  })) as typeof window.matchMedia;
  try {
    loggedIn({ [URL]: () => page([ACK, OLD]), [BATCHES]: () => batchPage([B_DONE]) }, FIN);
    renderAt('/funds/recon');
    const cards = await screen.findAllByTestId('recon-diff-card', {}, LONG);
    expect(cards).toHaveLength(2);
    expect(document.querySelector('.ant-table')).toBeNull();
    expect(cards[1]).toHaveClass('row-danger');
    expect(cards[0]).not.toHaveClass('row-danger');
    expect(within(cards[0]).getByText('单号 / 成交号：900011')).toBeInTheDocument();
    expect(within(cards[0]).getByRole('button', { name: '领取' })).toBeInTheDocument();
  } finally {
    window.matchMedia = orig;
  }
});

// crm-deal-conflict#1：同一 deal 号内容不同——类型名、两边内容的说明（宽屏在类型下面一行、窄屏卡片里）、领取后"核实后标已处理"（#2：提示写可能影响佣金）
const CONFLICT = {
  ...BASE, id: 51, type: 'DEAL_CONFLICT', refNo: '880051', customerNo: null, customerName: null, crmAmount: null, partyAmount: null,
  detail: '同一 deal 号内容不同（登录号）。crm 副本（已入库、已按它算佣）：登录号 1001；MT5 这次给的（没入库、没算佣）：登录号 2002',
  status: 'PROCESSING', foundAt: '2026-12-10T06:00:00', claimedBy: '财务F1', claimedByMe: true, overdue: false, actions: ['release', 'close'],
};

test('crm-deal-conflict#1 同一 deal 号内容不同：宽屏类型下面写两边的内容、有"核实后标已处理"，没有扣回；没有说明的行不多出一行；窄屏卡片里也有说明', async () => {
  loggedIn({ [URL]: () => page([CONFLICT, ACK]), [BATCHES]: () => batchPage([B_DONE]) }, FIN);
  const user = userEvent.setup();
  const r = renderAt('/funds/recon');
  expect(await screen.findByText('MT5 · 同一 deal 号内容不同（可能影响佣金，核实后处理）', {}, LONG)).toBeInTheDocument();
  const details = screen.getAllByTestId('recon-detail');
  expect(details).toHaveLength(1);
  expect(details[0]).toHaveTextContent('crm 副本（已入库、已按它算佣）：登录号 1001');
  expect(details[0]).toHaveTextContent('MT5 这次给的（没入库、没算佣）：登录号 2002');
  const row = details[0].closest('tr') as HTMLElement;
  expect(within(row).getByRole('button', { name: '核实后标已处理' })).toBeInTheDocument();
  expect(within(row).queryByRole('button', { name: '发起扣回调账' })).toBeNull();
  // #228 审查 🟡3：标已处理的提示写"可能影响佣金"，不是一般的"不动任何钱"那句
  await user.click(within(row).getByRole('button', { name: '核实后标已处理' }));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  expect(dialog).toHaveTextContent('同一 deal 号内容不同可能影响佣金：crm 没有自动扣回或补算');
  expect(dialog).not.toHaveTextContent('核实后标已处理：不动任何钱');
  r.unmount();

  const orig = window.matchMedia;
  window.matchMedia = ((q: string) => ({
    matches: q.includes('860px'), media: q, onchange: null, addListener: () => {}, removeListener: () => {},
    addEventListener: () => {}, removeEventListener: () => {}, dispatchEvent: () => false,
  })) as typeof window.matchMedia;
  try {
    renderAt('/funds/recon');
    const cards = await screen.findAllByTestId('recon-diff-card', {}, LONG);
    expect(within(cards[0]).getByTestId('recon-detail')).toHaveTextContent('MT5 这次给的（没入库、没算佣）：登录号 2002');
    expect(within(cards[1]).queryByTestId('recon-detail')).toBeNull();
  } finally {
    window.matchMedia = orig;
  }
});

// 第 6 批 B6-6：划转标失败后 MT5 又出现（"MT5 有、crm 没完成"）→ 改判完成 → 钱包 → MT5 从主钱包扣回、MT5 → 钱包补加
const W2M = {
  ...BASE, id: 41, type: 'CRM_NOT_DONE', refNo: 'W2M-261209-000001', customerNo: 'C8M3QZ7KD2X9', customerName: 'Sari', crmAmount: '30.00',
  partyAmount: '30.00', status: 'PROCESSING', foundAt: '2026-12-10T06:00:00', claimedBy: '财务F1', claimedByMe: true, overdue: false, actions: ['release', 'rejudge'],
};
const M2W = { ...W2M, id: 42, refNo: 'M2W-261209-000002' };

test('AC-06-07（页面）：钱包 → MT5 的"crm 没完成"→ 改判完成（写明日对账已退回、不动钱包、之后扣回）→ 从主钱包扣回 30.00', async () => {
  const user = userEvent.setup();
  let rows: object[] = [W2M];
  const api = loggedIn({
    [URL]: () => page(rows),
    '/api/admin/recon/diffs/41/rejudge': () => { rows = [{ ...W2M, handleMethod: 'REJUDGE', actions: ['release', 'clawback'] }]; return json({ id: 41, status: 'PROCESSING' }); },
    '/api/admin/funds/adjustments': () => json({ id: 3, txNo: 'ADJ-3' }),
  }, FIN);
  renderAt('/funds/recon');
  expect(await screen.findByText('W2M-261209-000001', {}, LONG)).toBeInTheDocument();
  await user.click(screen.getByRole('button', { name: '改判已完成' }));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  expect(within(dialog).getByText(/把钱包 → MT5 划转单 W2M-261209-000001（30.00，客户 C8M3QZ7KD2X9）从"已失败"改判为"已完成"/)).toBeInTheDocument();
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), 'MT5 成交 70000123');
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '确认' }));
  await waitFor(() => expect(bodyOf(api, '/api/admin/recon/diffs/41/rejudge')).toEqual([{ reason: 'MT5 成交 70000123' }]), LONG);
  await user.click(await screen.findByRole('button', { name: '发起扣回调账' }, LONG));
  const claw = await screen.findByRole('dialog', {}, LONG);
  expect(within(claw).getByText(/从客户 C8M3QZ7KD2X9 的主钱包扣回 30.00/)).toBeInTheDocument();
  await user.type(within(claw).getByPlaceholderText('调账原因'), 'MT5 又出现，扣回');
  await user.click(within(claw).getByRole('button', { name: '确认' }));
  await waitFor(() => expect(bodyOf(api, '/api/admin/funds/adjustments')).toHaveLength(1), LONG);
  expect(bodyOf(api, '/api/admin/funds/adjustments')[0]).toEqual({
    customerNo: 'C8M3QZ7KD2X9', walletKind: 'MAIN', direction: 'SUBTRACT', amount: 30, source: 'CLAWBACK', reconDiffId: 41, reason: 'MT5 又出现，扣回',
  });
});

test('AC-06-53（页面）：MT5 → 钱包的"crm 没完成"改判后只有"发起补加调账"→ 主钱包加 30.00、来源补加、带差异编号', async () => {
  const user = userEvent.setup();
  const api = loggedIn({
    [URL]: () => page([{ ...M2W, handleMethod: 'REJUDGE', actions: ['release', 'addBack'] }]),
    '/api/admin/funds/adjustments': () => json({ id: 4, txNo: 'ADJ-4' }),
  }, FIN);
  renderAt('/funds/recon');
  expect(await screen.findByText('M2W-261209-000002', {}, LONG)).toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '发起扣回调账' })).toBeNull();
  await user.click(screen.getByRole('button', { name: '发起补加调账' }));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  expect(within(dialog).getByText(/给客户 C8M3QZ7KD2X9 的主钱包补加 30.00（划转单 M2W-261209-000002/)).toBeInTheDocument();
  await user.click(within(dialog).getByRole('button', { name: '确认' }));
  expect(await screen.findByText('原因必填', {}, LONG)).toBeInTheDocument();
  await user.type(within(dialog).getByPlaceholderText('调账原因'), 'MT5 已扣、钱包没进');
  await user.click(within(dialog).getByRole('button', { name: '确认' }));
  await waitFor(() => expect(bodyOf(api, '/api/admin/funds/adjustments')).toHaveLength(1), LONG);
  expect(bodyOf(api, '/api/admin/funds/adjustments')[0]).toEqual({
    customerNo: 'C8M3QZ7KD2X9', walletKind: 'MAIN', direction: 'ADD', amount: 30, source: 'ADD_BACK', reconDiffId: 42, reason: 'MT5 已扣、钱包没进',
  });
});

// 第 6 批 B6-9 LB-2（AC-35-06 L3）：发现时间默认近 30 天、前端显式发（后端不带时间参数不筛）；原来的开始 / 结束日期框换成和别的列表一样的时间下拉
test('B6-9 LB-2（AC-35-06 L3）对账差异按发现时间：首次请求就带 span=30d、下拉显示"近 30 天"、写后端回的起止；选"近 7 天"发 span=7d；不再有自己的开始 / 结束日期框', async () => {
  const user = userEvent.setup();
  const S7 = '/api/admin/recon/diffs?size=20&span=7d';
  const api = loggedIn({
    [URL]: () => page([ACK, OLD], { ...STATS, from: '2026-11-11', to: '2026-12-10' }),
    [S7]: () => page([ACK], { ...STATS, from: '2026-12-04', to: '2026-12-10' }),
  }, FIN);
  renderAt('/funds/recon');
  expect(await screen.findByText('777001', {}, LONG)).toBeInTheDocument();
  expect(api.mock.calls.map(([u]) => String(u)).filter((u) => u.startsWith('/api/admin/recon/diffs?'))[0]).toBe(URL);
  const box = screen.getByRole('combobox', { name: '日期范围' });
  expect(box.closest('.ant-select')).toHaveTextContent('近 30 天');
  expect(await screen.findByTestId('range-hint', {}, LONG)).toHaveTextContent('2026-11-11 至 2026-12-10');
  expect(screen.queryByLabelText('从（服务器日）')).toBeNull();
  await user.click(box);
  await user.click(await screen.findByTitle('近 7 天', {}, LONG));
  await waitFor(() => expect(screen.queryByText('777001')).toBeNull(), LONG);
  expect(api.mock.calls.map(([u]) => String(u))).toContain(S7);
  expect(screen.getByTestId('range-hint')).toHaveTextContent('2026-12-04 至 2026-12-10');
});

test('B6-9（#123 审查同款）对账差异选"自定义"但没填日期：仍发默认 span=30d，不发不带时间的请求（后端会不筛、返回全部历史）；点一批看对账日时不带时间段、不显示时间下拉，"看全部差异"回到 span=30d', async () => {
  const user = userEvent.setup();
  const DRILL = '/api/admin/recon/diffs?size=20&day=2026-12-08&party=MT5';
  const api = loggedIn({
    [URL]: () => page([ACK, OLD]),
    [BATCHES]: () => batchPage([B_DONE]),
    [DRILL]: () => page([ACK]),
  }, FIN);
  renderAt('/funds/recon');
  expect(await screen.findByText('777001', {}, LONG)).toBeInTheDocument();
  await user.click(screen.getByRole('combobox', { name: '日期范围' }));
  await user.click(await screen.findByTitle('自定义', {}, LONG));
  await screen.findByPlaceholderText('开始日期', {}, LONG);
  const lists = () => api.mock.calls.map(([u]) => String(u)).filter((u) => u.startsWith('/api/admin/recon/diffs?'));
  for (const u of lists()) expect(u, '每个列表请求都带时间参数或对账日').toMatch(/[?&](span|from|to|day)=/);
  await user.click(screen.getAllByRole('combobox', { name: '日期范围' })[0]);
  await user.click(await screen.findByTitle('近 30 天', {}, LONG));
  await user.click(within((await screen.findAllByTestId('recon-batch', {}, LONG))[0]).getByRole('button', { name: '看这一批的差异' }));
  await waitFor(() => expect(lists()).toContain(DRILL), LONG);
  expect(screen.queryByRole('combobox', { name: '日期范围' })).toBeNull();
  expect(screen.queryByTestId('range-hint')).toBeNull();
  const before = lists().filter((u) => u === URL).length;
  await user.click(within(screen.getByTestId('recon-batch-filter')).getByRole('button', { name: '看全部差异' }));
  await waitFor(() => expect(lists().filter((u) => u === URL).length).toBeGreaterThan(before), LONG);
  expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('近 30 天');
  for (const u of lists()) expect(u).toMatch(/[?&](span|from|to|day)=/);
});

test('B6-9b 对账差异：默认时间段下没有 → 空状态说明只显示所选时间段；选"近 7 天"+ 状态没有 →"没有符合筛选的结果"，清除筛选（时间段、状态一起）回到 span=30d', async () => {
  const user = userEvent.setup();
  const S7 = '/api/admin/recon/diffs?size=20&status=OPEN&span=7d';
  const api = loggedIn({
    [URL]: () => page([]),
    '/api/admin/recon/diffs?size=20&status=OPEN&span=30d': () => page([]),
    [S7]: () => page([]),
  }, FIN);
  renderAt('/funds/recon');
  expect(await screen.findByTestId('empty-span', {}, LONG)).toHaveTextContent('只显示所选时间段');
  expect(screen.getByTestId('empty-never')).toHaveTextContent('暂无对账差异');
  await user.click(screen.getByRole('combobox', { name: '日期范围' }));
  await user.click(await screen.findByTitle('近 7 天', {}, LONG));
  const st = screen.getAllByRole('combobox').find((b) => b.closest('.ant-select')?.textContent?.includes('状态'))!;
  await user.click(st);
  await user.click(await screen.findByTitle('待处理', {}, LONG));
  const lists = () => api.mock.calls.map(([u]) => String(u)).filter((u) => u.startsWith('/api/admin/recon/diffs?'));
  await waitFor(() => expect(lists()).toContain(S7), LONG);
  await user.click(await screen.findByTestId('clear-filters', {}, LONG));
  await waitFor(() => expect(lists().slice(-1)[0]).toBe(URL), LONG);
  expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('近 30 天');
});

test('B6-9b 对账差异：自定义超过 12 个月前端拦（不发请求、写提示、不留旧行）；时间段记 sessionStorage，重新打开还是上次选的；出错时不留旧行和范围提示', async () => {
  const user = userEvent.setup();
  const S7 = '/api/admin/recon/diffs?size=20&span=7d';
  let fail = false;
  const api = loggedIn({
    [URL]: () => (fail ? json({ code: 'BOOM', message: '', traceId: 't' }, 500) : page([ACK, OLD], { ...STATS, from: '2026-11-11', to: '2026-12-10' })),
    [S7]: () => page([ACK], { ...STATS, from: '2026-12-04', to: '2026-12-10' }),
  }, FIN);
  const { unmount } = renderAt('/funds/recon');
  expect(await screen.findByText('777001', {}, LONG)).toBeInTheDocument();
  const lists = () => api.mock.calls.map(([u]) => String(u)).filter((u) => u.startsWith('/api/admin/recon/diffs?'));
  await user.click(screen.getByRole('combobox', { name: '日期范围' }));
  await user.click(await screen.findByTitle('自定义', {}, LONG));
  const start = await screen.findByPlaceholderText('开始日期', {}, LONG);
  const before = lists().length;
  await user.click(start);
  await user.type(start, '2025-01-01');
  const end = screen.getByPlaceholderText('结束日期');
  await user.click(end);
  await user.type(end, '2026-12-10{enter}');
  expect(await screen.findByTestId('range-err', {}, LONG)).toHaveTextContent('最长 12 个月');
  expect(lists().length).toBe(before);
  expect(screen.queryByText('777001')).toBeNull();
  expect(screen.queryByTestId('range-hint')).toBeNull();
  await user.click(screen.getByRole('combobox', { name: '日期范围' }));
  await user.click(await screen.findByTitle('近 7 天', {}, LONG));
  expect(await screen.findByText('900011', {}, LONG)).toBeInTheDocument();
  unmount();
  renderAt('/funds/recon');
  expect(await screen.findByText('900011', {}, LONG)).toBeInTheDocument();
  expect(lists().filter((u) => u === S7).length).toBe(2);
  expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('近 7 天');
  expect(screen.getByTestId('range-hint')).toHaveTextContent('2026-12-04 至 2026-12-10');
  // 同一页里换回近 30 天这次出错：旧行和范围提示都不留
  fail = true;
  await user.click(screen.getByRole('combobox', { name: '日期范围' }));
  await user.click(await screen.findByTitle('近 30 天', {}, LONG));
  await waitFor(() => expect(screen.queryByText('900011')).toBeNull(), LONG);
  expect(screen.queryByTestId('range-hint')).toBeNull();
  expect(document.querySelector('.ant-alert-error')).not.toBeNull();
});

test('#327 审查 crm-review#57 🟡5：对账差异列表出错按"资金"口径翻译（funds.err.STATE_CHANGED，不是通用的）', async () => {
  loggedIn({ [URL]: () => apiError(409, 'STATE_CHANGED', 'x') }, FIN);
  renderAt('/funds/recon');
  expect(await screen.findByText('这张资金单的状态刚变了（可能被别人处理过），请刷新后再看', {}, LONG)).toBeInTheDocument();
});

// 第 7 批 B7-5：恢复后孤儿付款、孤儿成交（MT5 多加了钱）扣回都从主钱包扣、金额 = 差异上的 crm 金额
test.each([
  ['RESTORE_ORPHAN_PAYOUT', 'WD-900001', '300.00', 300],
  ['RESTORE_ORPHAN_DEAL', '9000000123', '100.00', 100],
])('B7-5 %s 发起扣回调账：主钱包（不是佣金钱包）、金额 = 差异上的 crm 金额', async (type, refNo, crmAmount, amount) => {
  const user = userEvent.setup();
  const row = { ...REVERSED, id: 51, type, refNo, crmAmount, party: type === 'RESTORE_ORPHAN_DEAL' ? 'MT5' : 'TOPUP' };
  const api = loggedIn({ [URL]: () => page([row]), '/api/admin/funds/adjustments': () => json({ id: 1, txNo: 'ADJ-1' }) }, FIN);
  renderAt('/funds/recon');
  expect(await screen.findByText(refNo, {}, LONG)).toBeInTheDocument();
  await user.click(screen.getByRole('button', { name: '发起扣回调账' }));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  expect(within(dialog).getByText(new RegExp(`从客户 C8M3QZ7KD2X8 的主钱包扣回 ${crmAmount}`))).toBeInTheDocument();
  await user.type(within(dialog).getByPlaceholderText('调账原因'), '恢复后孤儿扣回');
  await user.click(within(dialog).getByRole('button', { name: '确认' }));
  await waitFor(() => expect(bodyOf(api, '/api/admin/funds/adjustments')).toHaveLength(1), LONG);
  expect(bodyOf(api, '/api/admin/funds/adjustments')[0]).toEqual({
    customerNo: 'C8M3QZ7KD2X8', walletKind: 'MAIN', direction: 'SUBTRACT', amount, source: 'CLAWBACK', reconDiffId: 51, reason: '恢复后孤儿扣回',
  });
});
