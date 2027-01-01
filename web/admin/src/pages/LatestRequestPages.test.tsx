import { render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { LONG, setupUser } from '../testsupport/user';
import { Providers } from '../Providers';
import { App } from '../App';
import { json, settle } from '../testsupport/api';
import { clearListState } from '../listState';

// crm-latest-request#1：各列表页"后发先至"——先发的请求（进页面那次）压住不回，改筛选后的请求先回来；
// 等"只有新回应才会带来的变化"（新回应独有的那一行）出现，再放行旧的，核页面仍是新的、旧的那一行没出来。
// 去掉页面里 useLatestRequest 的 if (!live()) return，这些用例都会红（回退验证见 PR 正文）。
vi.setConfig({ testTimeout: 30_000 });
beforeEach(() => clearListState());
afterEach(() => vi.unstubAllGlobals());

const ALL_PERMS = ['ZJ-01', 'ZJ-03', 'ZJ-04', 'ZJ-05', 'ZJ-06', 'ZJ-07', 'ZJ-09', 'FK-01', 'FK-02', 'FY-01', 'FY-02', 'FY-03', 'FY-05', 'FY-07',
  'SP-01', 'SP-07', 'SP-08', 'IB-01', 'IB-02', 'KH-01', 'KH-02', 'KH-10', 'KH-11', 'KH-14', 'KH-15'];
const ME = { staffId: 7, name: '运营 O1', superAdmin: false, testAdmin: false, perms: ALL_PERMS, dataScope: 'ALL' };

/** 一行：能显示的字段都写成同一个标记，哪一列显示都认得出是哪次回应 */
const rowOf = (mark: string, id: number, over: object = {}) => ({
  id, txNo: mark, no: mark, customerNo: mark, customerName: null, customerId: 9, ibNo: mark, ibName: mark, name: mark, eventId: mark, login: 880001,
  deal: 5000 + id, amount: '1.00', status: 'PENDING', type: 'WITHDRAWAL', createdAt: '2026-12-19T02:00:00', timeUtc: '2026-12-19T02:00:00',
  ...over,
});
const pageOf = (items: object[], stats: object = {}) => ({ items, total: items.length, size: 20, next: null, stats: { from: '2026-11-20', to: '2026-12-19', ...stats } });

type Rule = [(url: string) => boolean, () => Response | Promise<Response>];
/** 按网址判断回什么；没写的列表网址回空页 */
function stub(rules: Rule[]) {
  const f = vi.fn((url: string) => {
    if (url === '/api/admin/me') return Promise.resolve(json(ME));
    if (url === '/api/ping') return Promise.resolve(json({ status: 'ok', serverOffsetHours: 2 }));
    for (const [m, h] of rules) if (m(url)) return Promise.resolve(h());
    return Promise.resolve(json(pageOf([])));
  });
  vi.stubGlobal('fetch', f);
  return f;
}

/**
 * 通用：list 是列表网址前缀；old(url) 认出进页面那次（压住）；改筛选用 change()；新回应的网址 fresh(url)。
 * oldRow / newRow 是两次回应的行（标记不同），页面上找标记文字。
 */
async function race(opts: {
  path: string; list: string; old: (u: string) => boolean; fresh: (u: string) => boolean; change: (user: ReturnType<typeof setupUser>) => Promise<void>;
  oldRows: object[]; newRows: object[]; oldMark: string | RegExp; newMark: string | RegExp; extra?: Rule[]; stats?: object;
}) {
  const user = setupUser();
  let release: () => void = () => {};
  const gate = new Promise<void>((r) => { release = r; });
  let oldSent = 0;
  const f = stub([
    ...(opts.extra ?? []),
    [(u) => u.startsWith(opts.list) && opts.fresh(u), () => json(pageOf(opts.newRows, opts.stats))],
    [(u) => u.startsWith(opts.list) && opts.old(u), () => { oldSent += 1; return oldSent === 1 ? gate.then(() => json(pageOf(opts.oldRows, opts.stats))) : json(pageOf(opts.oldRows, opts.stats)); }],
  ]);
  render(<MemoryRouter initialEntries={[opts.path]}><Providers><App /></Providers></MemoryRouter>);
  await waitFor(() => expect(oldSent).toBe(1), LONG);
  await opts.change(user);
  // 只有新回应才会带来的变化：新回应独有的那一行
  expect((await screen.findAllByText(opts.newMark, {}, LONG)).length).toBeGreaterThan(0);
  release();
  await settle();
  expect(screen.queryAllByText(opts.newMark).length).toBeGreaterThan(0);
  expect(screen.queryAllByText(opts.oldMark)).toHaveLength(0);
  return f;
}

const pickSpan = (title: string, nth = 0) => async (user: ReturnType<typeof setupUser>) => {
  await user.click((await screen.findAllByRole('combobox', { name: '日期范围' }, LONG))[nth]);
  await user.click(await screen.findByTitle(title, {}, LONG));
};
const has = (s: string) => (u: string) => u.includes(s);
const D30 = has('span=30d');
const D7 = has('span=7d');

test('风控限制：进页面那次（近 30 天）后回来，不盖掉近 7 天的结果', async () => {
  await race({ path: '/risk', list: '/api/admin/risk/restrictions?', old: D30, fresh: D7, change: pickSpan('近 7 天'),
    oldRows: [rowOf('C000001', 1)], newRows: [rowOf('C000077', 2)], oldMark: /C000001/, newMark: /C000077/ });
});

test('资金流水：进页面那次后回来，不盖掉近 7 天的结果', async () => {
  await race({ path: '/funds?tab=all', list: '/api/admin/funds/ledger?', old: D30, fresh: D7, change: pickSpan('近 7 天'),
    oldRows: [rowOf('LED-OLD-1', 1, { type: 'DEPOSIT' })], newRows: [rowOf('LED-NEW-2', 2, { type: 'DEPOSIT' })], oldMark: /LED-OLD-1/, newMark: /LED-NEW-2/,
    stats: { count: 1, depositSum: '0.00', depositCount: 0, withdrawSum: '0.00', withdrawCount: 0, net: '0.00', byType: [] } });
});

test('资金管理 › 互转：进页面那次后回来，不盖掉近 7 天的结果', async () => {
  await race({ path: '/funds?tab=transfer', list: '/api/admin/funds/transfers?', old: D30, fresh: D7, change: pickSpan('近 7 天'),
    oldRows: [rowOf('TRF-OLD-1', 1)], newRows: [rowOf('TRF-NEW-2', 2)], oldMark: /TRF-OLD-1/, newMark: /TRF-NEW-2/ });
});

test('资金管理 › 出金：进页面那次后回来，不盖掉近 7 天的结果', async () => {
  await race({ path: '/funds?tab=withdraw', list: '/api/admin/funds/withdrawals?', old: D30, fresh: D7, change: pickSpan('近 7 天'),
    oldRows: [rowOf('WDR-OLD-1', 1, { chain: 'TRC20', address: 'TXYZ' })], newRows: [rowOf('WDR-NEW-2', 2, { chain: 'TRC20', address: 'TXYZ' })], oldMark: /WDR-OLD-1/, newMark: /WDR-NEW-2/ });
});

test('资金管理 › 调账：进页面那次后回来，不盖掉近 7 天的结果', async () => {
  await race({ path: '/funds?tab=adjust', list: '/api/admin/funds/adjustments?', old: D30, fresh: D7, change: pickSpan('近 7 天'),
    oldRows: [rowOf('ADJ-OLD-1', 1, { direction: 'ADD', source: 'NORMAL', walletKind: 'MAIN' })], newRows: [rowOf('ADJ-NEW-2', 2, { direction: 'ADD', source: 'NORMAL', walletKind: 'MAIN' })],
    oldMark: /ADJ-OLD-1/, newMark: /ADJ-NEW-2/ });
});

test('资金管理 › 入金异常：进页面那次后回来，不盖掉近 7 天的结果', async () => {
  // 入金 tab 上面是入金流水、下面是入金异常，两个都有时间段：点第二个
  await race({ path: '/funds?tab=deposit', list: '/api/admin/funds/deposit-exceptions?', old: D30, fresh: D7, change: pickSpan('近 7 天', 1),
    oldRows: [rowOf('EVT-OLD-1', 1, { financeStatus: 'PENDING', receivedAt: '2026-12-19T02:00:00' })], newRows: [rowOf('EVT-NEW-2', 2, { financeStatus: 'PENDING', receivedAt: '2026-12-19T02:00:00' })],
    oldMark: /EVT-OLD-1/, newMark: /EVT-NEW-2/,
    // 入金 tab 下面还有一张入金流水（FundLedger deposit），给它合规的统计
    extra: [[(u) => u.startsWith('/api/admin/funds/ledger?'), () => json(pageOf([], { count: 0, depositSum: '0.00', depositCount: 0, withdrawSum: '0.00', withdrawCount: 0, net: '0.00', byType: [] }))]] });
});

test('IB 申请单：进页面那次后回来，不盖掉近 7 天的结果', async () => {
  await race({ path: '/ibapps', list: '/api/admin/ib/applications?', old: D30, fresh: D7, change: pickSpan('近 7 天'),
    oldRows: [rowOf('IBA-OLD-1', 1)], newRows: [rowOf('IBA-NEW-2', 2)], oldMark: /IBA-OLD-1/, newMark: /IBA-NEW-2/ });
});

test('IB 列表：进页面那次（全部）后回来，不盖掉近 30 天的结果', async () => {
  // IB 列表默认"全部"（不带时间参数），改选近 30 天
  await race({ path: '/ibtree', list: '/api/admin/ib/list?', old: (u) => !u.includes('span='), fresh: D30, change: pickSpan('近 30 天'),
    oldRows: [rowOf('IBL-OLD-1', 1)], newRows: [rowOf('IBL-NEW-2', 2)], oldMark: /IBL-OLD-1/, newMark: /IBL-NEW-2/ });
});

test('对账差异：进页面那次后回来，不盖掉近 7 天的结果', async () => {
  await race({ path: '/funds/recon', list: '/api/admin/recon/diffs?', old: D30, fresh: D7, change: pickSpan('近 7 天'),
    oldRows: [rowOf('RCN-OLD-1', 1, { refNo: 'RCN-OLD-1', serverDay: '2026-12-08', party: 'MT5', foundAt: '2026-12-08T02:00:00', claimedByMe: false, claimedBy: null, type: 'UNKNOWN_LOGIN', actions: [], overdue: false, waitOver3d: false, detail: null })],
    newRows: [rowOf('RCN-NEW-2', 2, { refNo: 'RCN-NEW-2', serverDay: '2026-12-08', party: 'MT5', foundAt: '2026-12-08T02:00:00', claimedByMe: false, claimedBy: null, type: 'UNKNOWN_LOGIN', actions: [], overdue: false, waitOver3d: false, detail: null })],
    oldMark: /RCN-OLD-1/, newMark: /RCN-NEW-2/, stats: { diffs: 1, open: 1, overdue: 0, waitOver3d: 0, waiting: 0, done: 0 } });
});

test('提佣单：进页面那次后回来，不盖掉近 7 天的结果', async () => {
  await race({ path: '/commission?tab=withdrawals', list: '/api/admin/commission/withdrawals?', old: D30, fresh: D7, change: pickSpan('近 7 天'),
    oldRows: [rowOf('CWD-OLD-1', 1)], newRows: [rowOf('CWD-NEW-2', 2)], oldMark: /CWD-OLD-1/, newMark: /CWD-NEW-2/ });
});

test('日结单：进页面那次后回来，不盖掉近 7 天的结果', async () => {
  await race({ path: '/commission?tab=settlements', list: '/api/admin/commission/settlements?', old: D30, fresh: D7, change: pickSpan('近 7 天'),
    oldRows: [rowOf('STL-OLD-1', 1, { fundTxNo: 'STL-OLD-1', serverDay: '2027-01-05', status: 'CREDITED', deals: 1, lots: '1.00', repaid: '0.00', lateDeals: 0, settledAtUtc: '2027-01-05T22:20:00' })],
    newRows: [rowOf('STL-NEW-2', 2, { fundTxNo: 'STL-NEW-2', serverDay: '2027-01-05', status: 'CREDITED', deals: 1, lots: '1.00', repaid: '0.00', lateDeals: 0, settledAtUtc: '2027-01-05T22:20:00' })],
    oldMark: /STL-OLD-1/, newMark: /STL-NEW-2/, stats: { settlements: 1, amount: '1.00', frozen: 0 } });
});
