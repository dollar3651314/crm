import { expect, test, type Page } from '../support/fixtures';

// 390 宽全页扫描（crm-regression-fix-b：测试经理 M 矩阵第 2 轮 🟡5、🟡13、🟡16 一批"手机宽度把页面撑宽"，以前只量了个别页）：
// 门户、后台每个页面都用 390 宽打开，整页内容宽不超过窗口（document.documentElement.scrollWidth ≤ 390），表格只许在自己的容器里横滑。
// 页面、样式是真的；接口换成固定数据（长名字、长地址、长哈希），测试经理报过的页（入金选链、出金哈希、划转方向、IB 列表、佣金明细、IB 申请、
// 模拟邮箱、离职交接）带一行数据量；其余页没接住的接口一律回空列表（页面照常显示空状态），量的是页头、筛选条、空表格这些结构。
// 另量几处细节：离职交接的两个下拉不窄于 120px；模拟邮箱的主题显示完整（不截成几个字）；佣金明细、IB 申请的金额 / 状态列在屏内。

const W = 390;
const LONG = 'Konstantinopolskaya-Wahlberg Alexandrovna';
const HASH = '0x9f3c2b7a1e4d5c6b8a9f0e1d2c3b4a5f6e7d8c9b0a1f2e3d4c5b6a7f8e9d0c1b';
const ADDR = 'TQn9Y2khEsLJW1ChVWFMSMeRDow5KcbLSE';
const EMPTY = { items: [], total: 0, size: 20, next: null, stats: {} };

const PORTAL_PAGES = ['/', '/money', '/deposit', '/withdraw', '/transfer', '/records', '/accounts', '/kyc', '/me', '/messages', '/ib', '/ib/clients', '/ib/rates', '/commission', '/invite'];
const ADMIN_PAGES = ['/home', '/customers', '/follow', '/assign', '/approvals', '/funds', '/funds?tab=withdraw', '/funds/recon', '/funds/restore-check', '/mt5', '/ibtree', '/ibapps', '/commission',
  '/plans', '/report', '/perf', '/risk', '/staff', '/staff/roles', '/audit', '/notices', '/settings', '/settings/params', '/settings/switches', '/settings/templates',
  '/settings/account-types', '/settings/alert-recipients', '/sim-mailbox', '/sim-console', '/customers/7'];

/** 门户：有一行数据的接口（别的回空列表） */
const PORTAL_DATA: Record<string, unknown> = {
  '/api/portal/auth/me': { customerNo: 'C8M3QZ7KD2X6', email: 'konstantinopolskaya.wahlberg@example.invalid', country: 'SG', status: 'ACTIVE', kycLocked: false,
    mainBalance: '1234567.89', name: LONG, referrer: null, accountManager: null, lang: 'zh', isIb: true },
  '/api/ping': { serverDay: '2026-12-10', serverOffsetHours: 2 },
  '/api/portal/notices/unread': { unread: 0 },
  '/api/portal/kyc': { status: 'APPROVED', canEdit: false },
  '/api/portal/deposit/address': { chain: 'TRC20', enabled: true, address: ADDR, coin: 'USDT' },
  '/api/portal/withdrawals': { items: [{ requestId: 'r-1', status: 'COMPLETED', statusText: '已完成', chain: 'TRC20', address: ADDR, amount: '1234567.89', fee: '1.00',
    currency: 'USDT', txHash: HASH, createdAt: '2026-12-08T09:00:00', sentAt: '2026-12-08T09:10:00', cancellable: false }] },
  '/api/portal/withdrawals/quote': { chain: 'TRC20', available: '1234567.89', min: '10', max: '100000', fee: '1', currency: 'USDT' },
  '/api/portal/accounts': { accounts: [5100231, 5100232].map((login) => ({ login, type: 'STD', typeNameZh: '标准账户', typeNameEn: 'Standard', leverage: 100, balance: '1234567.89',
    credit: '0', status: 'ACTIVE', openedAt: '2026-12-01T10:00:00', equity: '1234567.89', positions: 0 })), orders: [], paused: false, serverName: 'Broker-Live', accountLimit: 5 },
  '/api/portal/accounts/types': { items: [{ code: 'STD', nameZh: '标准账户', nameEn: 'Standard', tiers: [100, 200] }] },
  '/api/portal/leverage': { orders: [] },
  // 形状照 RecordsPage.test.tsx 的 rec()（#272 审查 🟡1：原来写的 at 字段不对，行没画出来）
  '/api/portal/fund-records': { items: [
    // crm-batch-b#1（遗留 资金 B11）：人工调整不再回原因、页面只写"人工调整"，长数据改放在出金的交易哈希里
    { kind: 'WITHDRAW', type: 'WITHDRAW', status: 'PAYING', state: 'IN_PROGRESS', amount: '-1234567.89', login: null, toLogin: null, chain: 'TRC20', note: null, txHash: LONG, createdAt: '2026-12-08T09:00:00' },
    { kind: 'ADJUSTMENT', type: 'ADJUSTMENT', status: 'DONE', state: 'DONE', amount: '-1234567.89', login: null, toLogin: null, chain: null, note: null, createdAt: '2026-12-08T08:00:00' },
    { kind: 'TRANSFER', type: 'TRANSFER_PARENT', status: 'PARTIAL', state: 'PARTIAL', amount: '1234567.89', login: 5100231, toLogin: 5100232, chain: null, note: null, createdAt: '2026-12-08T07:00:00' }],
    total: 3, truncated: false, size: 20, next: null,
    stats: { count: 3, depositSum: '0.00', depositCount: 0, withdrawSum: '1234567.89', withdrawCount: 1, net: '-1234567.89', from: '2026-11-11', to: '2026-12-10' } },
  '/api/portal/ib/rates': { plan: LONG, version: { chainVersion: 1, effectiveFrom: '2026-12-01T00:00:00' }, columns: [{ kind: 'DIRECT', via: null }],
    rows: [{ typeZh: '标准账户', typeEn: 'Standard', product: 'FX', single: false, rates: ['6.00'] }] },
};

/** 超管：后端给全部权限点（页面按权限点显示按钮、卡片，如离职交接要 XS-07） */
const ALL_PERMS = 'FK-01 FK-02 FY-01 FY-02 FY-03 FY-04 FY-05 FY-06 FY-07 IB-01 IB-02 KH-01 KH-02 KH-03 KH-04 KH-05 KH-06 KH-07 KH-08 KH-09 KH-10 KH-11 KH-12 KH-13 KH-14 KH-15 KH-17 KH-18 MT-01 MT-02 MT-03 SP-01 SP-02 SP-03 SP-04 SP-07 SP-08 SP-09 XS-01 XS-02 XS-03 XS-04 XS-05 XS-06 XS-07 XT-01 XT-02 XT-03 XT-04 XT-05 XT-06 XT-07 XT-08 XT-09 ZJ-01 ZJ-02 ZJ-03 ZJ-04 ZJ-05 ZJ-06 ZJ-07 ZJ-09'.split(' ');
// 登录员工名不用 LONG：外壳一直显示它，下面“长数据那一行画出来了”的断言会被它骗过（#272 复审 🟡1）
const SA = { staffId: 1, name: 'Staff Self-Name', superAdmin: true, testAdmin: false, dataScope: 'ALL', perms: ALL_PERMS, simMailbox: true, simConsole: true, version: '441a30c9' };
/** 后台：有一行数据的接口（别的回空列表） */
const ADMIN_DATA: Record<string, unknown> = {
  '/api/admin/me': SA,
  '/api/ping': { serverDay: '2026-12-10', serverOffsetHours: 2 },
  '/api/admin/notices/badge': { unread: 0 },
  '/api/admin/restore/status': { pending: false, restoredAt: null, restorePoint: null },
  '/api/admin/home/todos': { items: [], now: '2026-12-10T10:00:00' },
  '/api/admin/approvals/badge': { n: 0, mine: 0, count: 0 },
  '/api/admin/ib/list': { items: [{ ibNo: 'C8M3QZ7KD2X1', name: LONG, level: 2, status: 'ACTIVE', promoCode: 'IB1234ABCD', parentNo: 'C8M3QZ7KD2X2', parentName: LONG,
    plan: LONG, customers: 3, subIbs: 1, sales: LONG }], total: 1, size: 20, next: null, stats: { plans: [] } },
  '/api/admin/commission/items': { items: [{ deal: 7001, login: 880001, timeUtc: '2026-12-08T09:56:00', serverDay: '2026-12-08', ibId: 11, ibNo: 'C8M3QZ7KD2X1', ibName: LONG,
    layer: 1, group: 'real\\std', symbolGroup: 'FX', symbol: 'EURUSD', lots: '1.00', rate: '6.00', amount: '1234567.89', reason: null, status: 'PENDING' }],
    total: 1, size: 20, next: null, stats: { items: 1, deals: 1, amount: '1234567.89' } },
  '/api/admin/ib/applications': { items: [{ no: 'IBA-261208-000001', status: 'PENDING', approvalStatus: 'PENDING', approvalId: 5, claimedByName: null, source: 'ADMIN',
    customerNo: 'C8M3QZ7KD2X6', customerName: LONG, initiator: LONG, parentNo: 'C8M3QZ7KD2X1', parentName: LONG, inviterNo: null, createdAt: '2026-12-08 09:00:00' }],
    total: 1, size: 20, next: null, stats: {} },
  '/api/admin/sim-mailbox': { available: true, limit: 50, mails: [{ id: 1, to: ['konstantinopolskaya.wahlberg@example.invalid'], subject: '【测试】出金已完成：WDR-261208-000002 · 1,234,567.89 USDT',
    receivedAt: '2026-12-08T09:00:00Z', text: 'x', codes: [], links: [] }] },
  // 返回数组、或有固定字段的接口（兜底的空列表对不上会让页面报错、整页空白，量了也白量）
  '/api/admin/staff': [],
  '/api/admin/roles': [],
  '/api/admin/staff/roles': [],
  '/api/admin/roles/permissions': [],
  '/api/admin/alert-recipients': { categories: [], securityEmails: [], emailMax: 10 },
  '/api/admin/perf/board': { day: '2026-12-10', today: true, asOf: null, snapshot: false, scope: 'ALL',
    totals: { deposit: '0.00', withdraw: '0.00', netDeposit: '0.00', lots: '0.00', newAccounts: 0, firstDeposits: 0 }, rows: [] },
  // #272 审查 🟡1：手机上常用、会出现长串的页都带一行长数据（审批中心、客户列表、出金、风控限制、审计日志；门户资金记录、交易账号在 PORTAL_DATA）
  '/api/admin/approvals': { rows: [{ id: 31, no: 'APR-20261210-000031', type: 'WITHDRAW', typeName: { zh: '出金审批', en: 'Withdrawal approval' },
    summary: `${LONG} 出金 1,234,567.89 USDT 到 ${ADDR}（${LONG}）`, initiatorType: 'CUSTOMER', initiatorName: LONG, createdAt: '2026-12-10 09:00:00', status: 'CLAIMED',
    claimedByName: LONG, claimedByMe: true, due: { state: 'RED', seconds: -3600, deadline: '2026-12-10 08:00:00' }, finishedAt: null, canAct: true }],
    types: [{ type: 'WITHDRAW', zh: '出金审批', en: 'Withdrawal approval' }], limit: 50, claimMinutes: 30, canCreateTest: false, now: '2026-12-10 10:00:00' },
  '/api/admin/customers': { items: [{ id: 7, customerNo: 'C8M3QZ7KD2X6', email: 'konstantinopolskaya.wahlberg@example.invalid', name: LONG, countryCode: 'MY', status: 'ACTIVE',
    salesId: 3, salesName: LONG, parentIbName: LONG, parentIbNo: 'C8M3QZ7KD2X1', tags: [{ id: 1, name: LONG }], createdAt: '2026-12-09T11:00', refSource: 'PROMO_LINK',
    kycVerifiedAt: '2026-12-09T12:00:00', lastLoginAt: '2026-12-10T08:00:00', lastFollowUp: LONG, lastFollowUpAt: '2026-12-10T09:00:00' }], total: 1, size: 10, next: null, stats: { verified: 1 } },
  '/api/admin/funds/withdrawals': { items: [{ id: 9, txNo: 'WDR-261208-000009', customerNo: 'C8M3QZ7KD2X6', customerName: LONG, status: 'PAYOUT_UNKNOWN', amount: '1234567.89',
    chain: 'TRC20', address: ADDR, payoutNo: 'PO-2612080000000009', payoutState: 'UNKNOWN', suspended: true, suspendReasons: ['RISK'], payoutMismatch: false, reason: LONG,
    unknownAt: '2026-12-08T10:00:00', txHash: HASH, createdAt: '2026-12-08T08:00:00' }], total: 1, size: 20, next: null, stats: { from: '2026-11-11', to: '2026-12-10' } },
  '/api/admin/risk/restrictions': { items: [{ id: 1, customerId: 7, customerNo: 'C8M3QZ7KD2X6', customerName: LONG, type: 'WITHDRAWAL', status: 'ACTIVE', reason: LONG,
    addedByName: LONG, addedAt: '2026-12-09T02:00:00', releasedByName: null, releasedAt: null, releaseReason: null }], total: 1, size: 20, next: null, stats: { from: '2026-11-10', to: '2026-12-09' } },
  '/api/admin/audit': { items: [{ id: 1, at: '2026-12-10 09:00:00', actorType: 'STAFF', actorId: 7, actorName: LONG, category: '资金', objectType: 'customer', objectId: '7',
    objectName: LONG, action: '驳回', before: '{"status":"CLAIMED"}', after: `{"status":"REJECTED","address":"${ADDR}"}`, extra: null, ip: '2001:db8:85a3::8a2e:370:7334', reason: LONG,
    highRisk: true }], total: 1, size: 10, next: null, stats: {} },
  '/api/admin/audit/options': { categories: ['资金'], actors: [], actions: [] },
  '/api/admin/funds/ledger': { items: [{ id: 5, txNo: 'TRF-261208-000005', type: 'WALLET_TO_MT5', status: 'DONE', reversed: false, customerNo: 'C8M3QZ7KD2X1', customerName: LONG,
    amount: '1234567.89', login: 5100231, toLogin: null, chain: null, topupNo: null, payoutNo: null, mt5Deal: '880001', reason: '钱包 → MT5 划转', paidAmount: null, creditedAmount: null,
    diffAmount: null, pendingDiff: 0, createdAt: '2026-12-08T09:00:00' }], total: 1, size: 20, next: null,
    stats: { count: 1, depositSum: '0.00', depositCount: 0, withdrawSum: '0.00', withdrawCount: 0, net: '0.00', byType: [] } },
  '/api/admin/recon/diffs': { items: [{ id: 11, serverDay: '2026-12-08', party: 'MT5', type: 'AMOUNT_MISMATCH', refNo: 'W2M-261208-1000001', customerNo: 'C8M3QZ7KD2X6',
    customerName: LONG, crmAmount: '100.00', partyAmount: '90.00', status: 'PROCESSING', foundAt: '2026-12-09T07:00:00', claimedBy: LONG, claimedByMe: true, overdue: true,
    actions: ['release', 'clawback', 'close'], clawback: { max: '6.00', suggested: '6.00', exact: true }, detail: null, claimedAt: null, adjustmentFundTxId: null, handleMethod: null,
    handleReason: null, handledAt: null, waitOver3d: false, lastSeenAt: '2026-12-09T07:00:00', seenCount: 1 }], total: 1, size: 20, next: null,
    stats: { diffs: 1, open: 0, overdue: 1, waitOver3d: 0, waiting: 0, done: 0 } },
  '/api/admin/customers/7/transfers': { items: [], total: 0, size: 20, next: null, stats: { count: 8, amount: '2386.00', running: 1, failed: 0, from: '2026-11-11', to: '2026-12-10' } },
  // 客户档案（🟡5：出金钱包地址表撑出卡片 250px）
  '/api/admin/customers/7': { id: 7, customerNo: 'C8M3QZ7KD2X6', email: 'konstantinopolskaya.wahlberg@example.invalid', name: LONG, countryCode: 'MY', status: 'ACTIVE',
    salesId: 3, salesName: LONG, parentIbName: LONG, parentIbNo: 'C8M3QZ7KD2X1', tags: [], createdAt: '2026-12-09T11:00', refSource: 'PROMO_LINK', kycVerifiedAt: '2026-12-09T12:00:00',
    lastLoginAt: null, lastFollowUp: null, lastFollowUpAt: null, promoCode: 'IB1A2B3C4D', kycLocked: false, followUps: [],
    accounts: [{ login: 5100231, group: 'real\\std', leverage: 100, status: 'ACTIVE' }], ibId: null },
  '/api/admin/customers/7/withdraw-addresses': { items: [{ ref: 1, chain: 'TRC20', address: 'TQn9Y2…MwXz', firstUsedAt: '2026-12-08 09:00:00', blocked: false },
    { ref: 2, chain: 'ERC20', address: '0x71C7…976F', firstUsedAt: '2026-12-08 09:00:00', blocked: true }] },
  '/api/admin/customers/sales-options': { items: [{ id: 3, name: LONG, status: 'ACTIVE' }, { id: 4, name: 'Sari', status: 'ACTIVE' }], dstFreeze: false },
};

async function stub(page: Page, data: Record<string, unknown>, prefix: string, lang: 'zh-CN' | 'en') {
  // 先挂兜底（后挂的优先）：没接住的接口回空列表
  await page.route(`**${prefix}**`, (r) => r.fulfill({ json: EMPTY }));
  for (const [p, body] of Object.entries(data)) await page.route((u) => u.pathname === p, (r) => r.fulfill({ json: body }));
  await page.route('**/api/ping', (r) => r.fulfill({ json: data['/api/ping'] }));
  await page.addInitScript(([k, l]) => localStorage.setItem(k, l), [prefix === '/api/portal/' ? 'crm-portal-lang' : 'crm-admin-lang', lang]);
}

/** 页面脚本报错（白屏）记下来：白屏的页宽当然不超，量了不算 */
function watchErrors(page: Page): string[] {
  const errors: string[] = [];
  page.on('pageerror', (e) => errors.push(`${new URL(page.url()).pathname}：${e.message}`));
  return errors;
}

async function pageWidth(page: Page, label: string) {
  // 等页面主体出来、接口都回完，再量整页宽
  await expect(page.locator('main, .pmain').first(), `${label}：页面主体没出来`).toBeVisible();
  await page.waitForLoadState('networkidle');
  const [sw, iw] = await page.evaluate(() => [document.documentElement.scrollWidth, window.innerWidth]);
  expect(sw, `${label}：整页内容宽 ${sw} 超过窗口 ${iw}（表格要在自己的容器里横滑，长串要能折行）`).toBeLessThanOrEqual(iw);
}

for (const lang of ['zh-CN', 'en'] as const) {
  test(`门户 390 宽（${lang}）：每个页面都不把整页撑宽（入金选链、出金哈希、划转方向带数据量；🟡13）`, async ({ browser }) => {
    const ctx = await browser.newContext({ viewport: { width: W, height: 844 } });
    const page = await ctx.newPage();
    test.setTimeout(120_000); // 15 个页面逐个打开
    const errors = watchErrors(page);
    await stub(page, PORTAL_DATA, '/api/portal/', lang);
    for (const p of PORTAL_PAGES) {
      await page.goto(p);
      await pageWidth(page, `门户 ${p}（${lang}）`);
      expect(errors, `门户 ${p}：页面报错（假数据对不上就补进 PORTAL_DATA，别让页面白屏了还算量过）`).toEqual([]);
    }
    // 入金选链、划转方向（🟡13）：每个选项都在屏内（卡片会把撑出去的部分裁掉，整页宽量不出来）
    for (const p of ['/deposit', '/transfer']) {
      await page.goto(p);
      const items = page.locator('.pmain .ant-segmented').first().locator('.ant-segmented-item');
      await expect(items).toHaveCount(3);
      for (let i = 0; i < 3; i++) {
        const b = (await items.nth(i).boundingBox())!;
        expect(b.x + b.width, `门户 ${p}（${lang}）：第 ${i + 1} 个选项右边出界（${Math.round(b.x + b.width)}）`).toBeLessThanOrEqual(W - 16);
      }
    }
    // 资金记录、交易账号带长数据（#272 审查 🟡1）：那一行真的画出来了
    await page.goto('/records');
    await expect(page.locator('main').getByText(/Konstantinopolskaya-Wahlberg Alexandrovna/).first(), `门户 /records（${lang}）：长数据那一行没画出来`).toBeAttached();
    await pageWidth(page, `门户 /records 带长数据（${lang}）`);
    await page.goto('/accounts');
    await expect(page.locator('main').getByText(/5100232/).first(), `门户 /accounts（${lang}）：账号卡片没画出来`).toBeAttached();
    await pageWidth(page, `门户 /accounts 带数据（${lang}）`);
    // 出金页：哈希折行显示完整
    await page.goto('/withdraw');
    const hash = page.getByTestId('wd-txhash');
    await expect(hash).toBeVisible();
    const hb = (await hash.boundingBox())!;
    expect(hb.x + hb.width, '出金哈希右边出界').toBeLessThanOrEqual(W);
    await ctx.close();
  });

  test(`后台 390 宽（${lang}）：每个页面都不把整页撑宽；离职交接下拉够宽、模拟邮箱主题完整（🟡5、🟡16）`, async ({ browser }) => {
    const ctx = await browser.newContext({ viewport: { width: W, height: 844 } });
    const page = await ctx.newPage();
    test.setTimeout(180_000); // 29 个页面逐个打开
    const errors = watchErrors(page);
    await stub(page, ADMIN_DATA, '/api/admin/', lang);
    for (const p of ADMIN_PAGES) {
      await page.goto(`/admin${p}`);
      await pageWidth(page, `后台 ${p}（${lang}）`);
      expect(errors, `后台 ${p}：页面报错（假数据对不上就补进 ADMIN_DATA，别让页面白屏了还算量过）`).toEqual([]);
    }
    // 带了长数据的页（#272 审查 🟡1）：长名字真的显示出来了（接口形状对不上、页面没画行，整页宽量过也不算数）
    for (const p of ['/approvals', '/customers', '/funds?tab=withdraw', '/risk', '/audit']) {
      await page.goto(`/admin${p}`);
      // 只在页面主体里找（#272 复审 🟡1：外壳上的员工名不算）
      await expect(page.locator('main').getByText(/Konstantinopolskaya-Wahlberg Alexandrovna/).first(), `后台 ${p}（${lang}）：长数据那一行没画出来`).toBeAttached();
      await pageWidth(page, `后台 ${p} 带长数据（${lang}）`);
    }
    // 客户档案的出金钱包地址表（🟡5）：两行都出来了，整页不横滑（表格自己横滑）
    await page.goto('/admin/customers/7');
    await expect(page.locator('[data-testid=cust-address] .ant-table-row')).toHaveCount(2);
    await pageWidth(page, `后台客户档案钱包地址（${lang}）`);
    // 客户档案划转汇总（🟡16："Orders 8Total USD 2386Processing…"挤在一起）：4 段之间有间距（或换行）
    const parts = page.locator('[data-testid=xf-stats] > span');
    await expect(parts).toHaveCount(4);
    for (let i = 1; i < 4; i++) {
      const [a, b] = [(await parts.nth(i - 1).boundingBox())!, (await parts.nth(i).boundingBox())!];
      expect(b.y > a.y + a.height / 2 || b.x >= a.x + a.width + 8, `划转汇总第 ${i} 段和第 ${i + 1} 段挤在一起`).toBe(true);
    }
    // 离职交接：两个下拉各占一行，不是 40px
    await page.goto('/admin/assign');
    const sels = page.locator('[data-testid=ho-from], [data-testid=ho-to]');
    await expect(sels).toHaveCount(2);
    for (let i = 0; i < 2; i++) {
      const b = (await sels.nth(i).boundingBox())!;
      expect(b.width, `离职交接第 ${i + 1} 个下拉宽 ${Math.round(b.width)}`).toBeGreaterThanOrEqual(120);
    }
    // 模拟邮箱：主题整句显示（标题区域不截断：内容高度不止一行时也不藏）
    await page.goto('/admin/sim-mailbox');
    const title = page.locator('[data-testid=sim-mail] .ant-card-head-title');
    await expect(title).toHaveCount(1);
    const [sw, cw] = await title.evaluate((el) => [el.scrollWidth, el.clientWidth]);
    expect(sw, `模拟邮箱主题被截（内容宽 ${sw}，显示宽 ${cw}）`).toBeLessThanOrEqual(cw);
    expect(cw, '模拟邮箱主题显示宽').toBeGreaterThanOrEqual(200);
    // 佣金明细、IB 申请：金额 / 状态列在屏内（次要列手机上不显示）
    for (const [path, sel] of [['/admin/commission', '.ant-table-thead th'], ['/admin/ibapps', '.ant-table-thead th']] as const) {
      await page.goto(path);
      const ths = page.locator(sel);
      await expect(page.locator('.ant-table-row')).toHaveCount(1);
      const last = (await ths.last().boundingBox())!;
      expect(last.x + last.width, `${path}：最后一列（状态 / 时间）右边在屏外（${Math.round(last.x + last.width)}）`).toBeLessThanOrEqual(W + 0.5);
    }
    await ctx.close();
  });
}

for (const lang of ['zh-CN', 'en'] as const) {
  test(`后台 1440 宽（${lang}）：对账差异、全部流水的操作列钉在右边、在卡片内（🟡16：最后一列被截在外面）`, async ({ browser }) => {
    const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const page = await ctx.newPage();
    const errors = watchErrors(page);
    await stub(page, ADMIN_DATA, '/api/admin/', lang);
    for (const path of ['/admin/funds/recon', '/admin/funds?tab=all']) {
      await page.goto(path);
      const row = page.locator('.ant-table-tbody tr.ant-table-row').first();
      await expect(row).toBeVisible();
      const cells = row.locator('td');
      const last = (await cells.last().boundingBox())!;
      const box = (await page.locator('.ant-table-container').first().boundingBox())!;
      expect(last.x + last.width, `${path}：最后一列右边 ${Math.round(last.x + last.width)} 超出表格框 ${Math.round(box.x + box.width)}`).toBeLessThanOrEqual(box.x + box.width + 0.5);
      expect(last.x, `${path}：最后一列左边在表格框外`).toBeGreaterThanOrEqual(box.x);
      expect(await cells.last().getAttribute('class'), `${path}：最后一列没钉在右边`).toContain('ant-table-cell-fix-right');
    }
    expect(errors).toEqual([]);
    await ctx.close();
  });
}
